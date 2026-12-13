// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import dev.langchain4j.service.AiServices;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.ApiTestAgent;
import org.quaia.ApiTestAgentConfig;
import org.quaia.ApiTestAgentConfig.AuthType;
import org.quaia.agents.ApiPreconditionActionAgent;
import org.quaia.agents.ApiTestStepActionAgent;
import org.quaia.context.ApiContext;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.config.BudgetSettings;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.dto.VerificationExecutionResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import io.opentelemetry.api.OpenTelemetry;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.tools.InheritanceAwareToolProvider;
import org.quaia.core.tools.TestContextDataTools;
import org.quaia.core.utils.LogCapture;
import org.quaia.core.integration.RequestCaptureExtension;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.tools.ApiAssertionTools;
import org.quaia.tools.ApiRequestTools;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.agents.AgentServiceDefaults.withAgentDefaults;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;

/**
 * Hermetic integration test for the API test execution agent. The whole agent flow runs for real
 * ({@link ApiTestAgent} -> step / precondition agents -> real {@link ApiRequestTools} / {@link ApiAssertionTools});
 * only the external boundaries are mocked: the LLM is replaced by a {@link FakeChatModel}, and the target API by a
 * local WireMock server which records the requests that actually left the agent. The auth cases stub the credentials on the
 * mocked config, which reads them from the environment in production.
 */
@Tag("integration")
@ExtendWith(RequestCaptureExtension.class)
@DisplayName("API agent - hermetic integration")
class ApiAgentIntegrationTest {

    private static final String SEND_REQUEST_TOOL = "sendRequest";
    private static final String UPLOAD_FILE_TOOL = "uploadFile";
    private static final String VALIDATE_SCHEMA_TOOL = "validateSchema";
    private static final String VALIDATE_OPENAPI_TOOL = "validateOpenApi";
    private static final String LOAD_JSON_TOOL = "loadJsonData";
    private static final String LOAD_CSV_TOOL = "loadCsvData";
    private static final String LAST_RESPONSE_TOOL = "getLastApiResponse";
    private static final String STORE_VARIABLE_TOOL = "storeVariableIntoContext";
    private static final String RESULT_TOOL = "endExecutionAndGetFinalResult";
    private static final String INTERRUPTION_TOOL = "interruptExecution";
    private static final String PLAIN_TEXT_ANSWER_FAILURE = "The model answered with plain text instead of calling a tool";
    // langchain4j keys the final-result tool's single object argument by the method parameter's reflected name, which is
    // "result" when -parameters applies and "arg0" otherwise. Reading it the same way keeps the scripted JSON in sync
    // with whatever name the runtime exposes, so the test does not silently depend on the compiler flag.
    private static final String RESULT_PARAM = resultToolParameterName();

    private static WireMockServer wireMock;
    private static WireMockServer wireMockHttps;

    private ApiTestAgentConfig config;
    private TestExecutionContext executionContext;
    private ApiContext apiContext;
    private LogCapture logCapture;
    private BudgetManager budgetManager;

    @TempDir
    private Path tempDir;

    @BeforeAll
    static void startServer() {
        wireMock = new WireMockServer(wireMockConfig().dynamicPort());
        wireMock.start();
        // A separate server whose baseUrl() is HTTPS with WireMock's self-signed certificate, for the
        // relaxed-HTTPS-validation cases. Enabling HTTPS on the main server would flip its baseUrl() to HTTPS too.
        wireMockHttps = new WireMockServer(wireMockConfig().dynamicPort().dynamicHttpsPort());
        wireMockHttps.start();
    }

    @AfterAll
    static void stopServer() {
        wireMock.stop();
        wireMockHttps.stop();
    }

    @BeforeEach
    void setUp() {
        wireMock.resetAll();
        wireMockHttps.resetAll();

        config = newSmokeConfig();

        startTaskBudget();

        executionContext = new TestExecutionContext(StreamingEventEmitter.NOOP);
        apiContext = new ApiContext(config);
        logCapture = mock(LogCapture.class);
        when(logCapture.getLogs()).thenReturn(List.of());
    }

    @Test
    @DisplayName("Single GET step executes a real HTTP request and passes")
    void singleGetStepPasses() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Ping smoke", "Send a GET request to /ping", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/ping"), result(true, "Received status 200"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/ping")));
    }

    @Test
    @DisplayName("A request batched with the final result in one response ends the step without another model turn")
    void requestBatchedWithFinalResultEndsStepInOneModelCall() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Batched result", "Send a GET request to /ping", "Status is 200");
        var modelCalls = new AtomicInteger();
        Script script = (userText, round, priorResults) -> {
            modelCalls.incrementAndGet();
            return round == 0
                    ? sendGet(wireMock.baseUrl() + "/ping").batchedWith(result(true, "Status was 200"))
                    : ScriptedToolCall.plainText("A wrap-up turn which must not be requested");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(result.stepResults()).singleElement()
                .satisfies(stepResult -> assertThat(stepResult.actualResult()).isEqualTo("Status was 200"));
        assertThat(modelCalls).hasValue(1);
        wireMock.verify(1, getRequestedFor(urlEqualTo("/ping")));
    }

    @Test
    @DisplayName("Precondition + step happy path passes and carries the full result contract")
    void preconditionAndStepHappyPathFillsContract() {
        wireMock.stubFor(get(urlEqualTo("/setup")).willReturn(aResponse().withStatus(200).withBody("ready")));
        wireMock.stubFor(get(urlEqualTo("/resource")).willReturn(aResponse().withStatus(200).withBody("ok")));
        when(logCapture.getLogs()).thenReturn(List.of("execution started", "execution finished"));

        var precondition = "The resource endpoint is reachable";
        var step = new TestStep("Send a GET request to /resource", List.of(), "Status is 200");
        var testCase = new TestCase("Full contract", List.of(new Precondition(precondition, List.of())), List.of(), List.of(step));

        var userTexts = new CopyOnWriteArrayList<String>();
        Function<String, List<ScriptedToolCall>> script = userText -> {
            userTexts.addIfAbsent(userText);
            return userText.startsWith("## Precondition\n")
                    ? List.of(sendGet(wireMock.baseUrl() + "/setup"), result(true, "setup complete"))
                    : List.of(sendGet(wireMock.baseUrl() + "/resource"), result(true, "Status was 200"));
        };

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(userTexts).containsExactly("## Precondition\nThe resource endpoint is reachable", """
                ## Test step action
                Send a GET request to /resource

                ## Expected results to verify
                Status is 200

                ## Test execution context data
                [{"step":{"number":1,"type":"precondition","description":"The resource endpoint is reachable"},\
                "belongsToCurrentStep":false,"entries":[\
                {"name":"_last_request_method","value":"GET","source":"stored during execution"},\
                {"name":"_last_request_path","value":"%s/setup","source":"stored during execution"}]}]""".formatted(wireMock.baseUrl()));
        assertThat(result.testCaseName()).isEqualTo("Full contract");
        assertThat(result.generalErrorMessage()).isNull();
        // The API agent never populates SystemInfo (that is the UI agent's responsibility).
        assertThat(result.systemInfo()).isNull();
        assertThat(result.executionStartTimestamp()).isNotNull();
        assertThat(result.executionEndTimestamp()).isNotNull();
        assertThat(result.logs()).containsExactly("execution started", "execution finished");

        assertThat(result.preconditionResults()).singleElement().satisfies(pre -> {
            assertThat(pre.precondition()).isEqualTo(precondition);
            assertThat(pre.success()).isTrue();
            assertThat(pre.errorMessage()).isNull();
        });
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.testStep()).isEqualTo(step);
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.SUCCESS);
            assertThat(stepResult.actualResult()).isEqualTo("Status was 200");
            assertThat(stepResult.errorMessage()).isNull();
        });

        wireMock.verify(getRequestedFor(urlEqualTo("/setup")));
        wireMock.verify(getRequestedFor(urlEqualTo("/resource")));
    }

    @Test
    @DisplayName("Failed verification yields FAILED with the failure details")
    void failedVerificationYieldsFailed() {
        wireMock.stubFor(get(urlEqualTo("/resource")).willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Failing verification", "Send a GET request to /resource", "Status is 201");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/resource"), result(false, "Expected status 201 but got 200"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(FAILED);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.FAILURE);
            assertThat(stepResult.errorMessage()).contains("Expected status 201 but got 200");
        });
        assertThat(result.generalErrorMessage()).contains("Expected status 201 but got 200");
    }

    @Test
    @DisplayName("A failed verification recovers on the retry attempt and the test case passes")
    void verificationRetryRecoversOnSecondAttempt() {
        wireMock.stubFor(get(urlEqualTo("/eventually-ok")).willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Retry recovery", "Send a GET request to /eventually-ok", "Status is 200");
        // Each retry is a fresh agent invocation starting at round 0, which is where the attempt counter advances. The
        // verification fails on the first attempt and passes on the second, driving the executeWithRetry recovery path.
        var attempts = new AtomicInteger();
        Script script = (userText, round, priorResults) -> {
            if (round == 0) {
                attempts.incrementAndGet();
                return sendGet(wireMock.baseUrl() + "/eventually-ok");
            }
            return attempts.get() == 1 ? result(false, "Not ready yet") : result(true, "Status was 200");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.SUCCESS);
            assertThat(stepResult.actualResult()).isEqualTo("Status was 200");
        });
        wireMock.verify(2, getRequestedFor(urlEqualTo("/eventually-ok")));
    }

    @Test
    @DisplayName("A 5xx response reaches the agent as data and the verification fails")
    void serverErrorFailsVerification() {
        wireMock.stubFor(get(urlEqualTo("/unstable")).willReturn(aResponse().withStatus(500).withBody("boom")));

        var testCase = singleStepTestCase("Server error", "Send a GET request to /unstable", "Status is 200");
        var lastResponseSeenByModel = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> switch (round) {
            case 0 -> sendGet(wireMock.baseUrl() + "/unstable");
            case 1 -> new ScriptedToolCall(LAST_RESPONSE_TOOL, "{}");
            default -> {
                lastResponseSeenByModel.set(priorResults.getLast().text());
                yield result(false, "Expected status 200 but got 500");
            }
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(FAILED);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.FAILURE);
            assertThat(stepResult.errorMessage()).contains("Expected status 200 but got 500");
        });
        // The 5xx flowed back to the model as data (via getLastApiResponse), not as an exception.
        assertThat(lastResponseSeenByModel.get()).contains("500").contains("boom");
    }

    @Test
    @DisplayName("A network fault becomes a retryable tool error and the agent recovers on the next attempt")
    void networkFaultIsRetriedAndRecovers() {
        // MALFORMED_RESPONSE_CHUNK (rather than a connection reset) is the fault of choice: the response has already
        // begun when it breaks, so Apache HttpClient cannot transparently re-send the idempotent GET and the failure
        // is guaranteed to surface as a tool exception.
        wireMock.stubFor(get(urlEqualTo("/flaky")).inScenario("fault-recovery")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK))
                .willSetStateTo("recovered"));
        wireMock.stubFor(get(urlEqualTo("/flaky")).inScenario("fault-recovery")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Fault recovery", "Send a GET request to /flaky", "Status is 200");
        // The fault surfaces as a retryable tool error whose message the error handler feeds back to the model instead
        // of aborting, so round 1 re-issues the same call against the now-recovered stub.
        var toolErrorFedBackToModel = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> switch (round) {
            case 0 -> sendGet(wireMock.baseUrl() + "/flaky");
            case 1 -> {
                toolErrorFedBackToModel.set(priorResults.getLast().text());
                yield sendGet(wireMock.baseUrl() + "/flaky");
            }
            default -> result(true, "Status was 200");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(toolErrorFedBackToModel.get()).contains("Error while sending request");
        wireMock.verify(2, getRequestedFor(urlEqualTo("/flaky")));
    }

    @Test
    @DisplayName("An agent that interrupts its run ends the step and the test case with ERROR and its reason, without a retry")
    void interruptionEndsTheTestCaseWithErrorAndItsReason() {
        wireMock.stubFor(get(urlEqualTo("/orders")).willReturn(aResponse().withStatus(404).withBody("no such endpoint")));

        var testCase = singleStepTestCase("Interrupted step", "Send a GET request to /orders", "The order list is returned");
        var modelCalls = new AtomicInteger();
        Script script = (userText, round, priorResults) -> {
            modelCalls.incrementAndGet();
            return round == 0
                    ? sendGet(wireMock.baseUrl() + "/orders")
                    : new ScriptedToolCall(INTERRUPTION_TOOL, """
                    {"reason":"The orders endpoint does not exist on the target system"}""");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("The orders endpoint does not exist on the target system");
        });
        assertThat(modelCalls).hasValue(2);
        wireMock.verify(1, getRequestedFor(urlEqualTo("/orders")));
    }

    @Test
    @DisplayName("A plain-text answer is asked again, and the step passes with the result of the answer after it")
    void plainTextAnswerIsRepromptedAndTheStepPasses() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Reprompted answer", "Send a GET request to /ping", "Status is 200");
        var modelCalls = new AtomicInteger();
        Script script = (userText, round, priorResults) -> switch (modelCalls.incrementAndGet()) {
            case 1 -> sendGet(wireMock.baseUrl() + "/ping");
            case 2 -> ScriptedToolCall.plainText("The request returned 200, so the step passed.");
            default -> result(true, "Status was 200");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(result.stepResults()).singleElement()
                .satisfies(stepResult -> assertThat(stepResult.actualResult()).isEqualTo("Status was 200"));
        assertThat(modelCalls).hasValue(3);
        wireMock.verify(1, getRequestedFor(urlEqualTo("/ping")));
    }

    @Test
    @DisplayName("Malformed final-result arguments are handed back to the model, which corrects them and the step passes")
    void malformedResultArgumentsAreFedBackAndCorrected() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Malformed arguments", "Send a GET request to /ping", "Status is 200");
        // Round 1 passes the result object as an unbalanced JSON string, the way a self-hosted model did through a vLLM tool parser.
        var parseErrorFedBackToModel = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> switch (round) {
            case 0 -> sendGet(wireMock.baseUrl() + "/ping");
            case 1 -> new ScriptedToolCall(RESULT_TOOL, """
                    {"%s":"{\\"success\\":true,\\"message\\":\\"Status was 200\\""}""".formatted(RESULT_PARAM));
            default -> {
                parseErrorFedBackToModel.set(priorResults.getLast().text());
                yield result(true, "Status was 200");
            }
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(parseErrorFedBackToModel.get()).startsWith("The arguments of this tool call could not be parsed:");
        wireMock.verify(1, getRequestedFor(urlEqualTo("/ping")));
    }

    @Test
    @DisplayName("BASIC auth attaches the credentials to the outgoing request")
    void basicAuthReachesStub() {
        when(config.getBasicAuthUsername()).thenReturn(Optional.of("alice"));
        when(config.getBasicAuthPassword()).thenReturn(Optional.of("s3cret"));
        wireMock.stubFor(get(urlEqualTo("/secure")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("Basic auth", "Send an authenticated GET request to /secure", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGetWithAuth(wireMock.baseUrl() + "/secure", "BASIC"), result(true, "authenticated"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        var expected = "Basic " + Base64.getEncoder().encodeToString("alice:s3cret".getBytes(StandardCharsets.UTF_8));
        wireMock.verify(getRequestedFor(urlEqualTo("/secure")).withHeader("Authorization", equalTo(expected)));
    }

    @Test
    @DisplayName("BEARER auth attaches the token to the outgoing request")
    void bearerAuthReachesStub() {
        when(config.getBearerToken()).thenReturn(Optional.of("tok-123"));
        wireMock.stubFor(get(urlEqualTo("/secure")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("Bearer auth", "Send an authenticated GET request to /secure", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGetWithAuth(wireMock.baseUrl() + "/secure", "BEARER"), result(true, "authenticated"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/secure")).withHeader("Authorization", equalTo("Bearer tok-123")));
    }

    @Test
    @DisplayName("API-Key auth attaches the configured header to the outgoing request")
    void apiKeyAuthReachesStub() {
        when(config.getApiKeyName()).thenReturn(Optional.of("X-Api-Key"));
        when(config.getApiKeyValue()).thenReturn(Optional.of("key-xyz"));
        wireMock.stubFor(get(urlEqualTo("/secure")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("API key auth", "Send an authenticated GET request to /secure", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGetWithAuth(wireMock.baseUrl() + "/secure", "API_TOKEN"), result(true, "authenticated"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/secure")).withHeader("X-Api-Key", equalTo("key-xyz")));
    }

    @Test
    @DisplayName("${var} placeholders in the URL resolve against the shared data")
    void variableSubstitutionResolvesAgainstSharedData() {
        wireMock.stubFor(get(urlEqualTo("/items/42")).willReturn(aResponse().withStatus(200).withBody("found")));
        executionContext.addSharedData("resourceId", "42");

        var testCase = singleStepTestCase("Variable substitution", "Fetch the stored item", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/items/${resourceId}"),
                result(true, "Fetched item 42"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/items/42")));
    }

    @Test
    @DisplayName("Step data holding a {{…}} placeholder reaches the model verbatim in its own section instead of failing the step")
    void templatePlaceholderInStepDataReachesTheModelVerbatim() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));
        var step = new TestStep("Send a GET request to /ping", List.of("comment=use {{orderId}} of the previous step"), "Status is 200");
        var testCase = new TestCase("Placeholder in data", List.of(), List.of(), List.of(step));
        var userTexts = new CopyOnWriteArrayList<String>();
        Function<String, List<ScriptedToolCall>> script = userText -> {
            userTexts.addIfAbsent(userText);
            return List.of(sendGet(wireMock.baseUrl() + "/ping"), result(true, "Received status 200"));
        };

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(userTexts).singleElement().isEqualTo("""
                ## Test step action
                Send a GET request to /ping

                ## Expected results to verify
                Status is 200

                ## Data related to the test step
                - comment=use {{orderId}} of the previous step

                ## Test execution context data
                [{"step":{"number":1,"type":"test step","description":"Send a GET request to /ping"},"belongsToCurrentStep":true,\
                "entries":[{"name":"comment","value":"use {{orderId}} of the previous step","source":"test step data"}]}]""");
    }

    @Test
    @DisplayName("A data-table secret reaches the target through the URL and a header, while the model and the logs see only its placeholder")
    void secretInUrlAndHeaderReachesTheTargetButOnlyItsPlaceholderReachesTheModel() {
        wireMock.stubFor(get(urlPathEqualTo("/orders")).willReturn(aResponse().withStatus(200).withBody("ok")));
        var testCase = new TestCase("Secret in URL and header", List.of(), List.of(new DataEntry("apiToken", "s3cr3t-4711")),
                List.of(new TestStep("Fetch the orders with the API token", List.of(), "Status is 200")));
        var userTexts = new CopyOnWriteArrayList<String>();
        Function<String, List<ScriptedToolCall>> script = userText -> {
            userTexts.addIfAbsent(userText);
            return List.of(new ScriptedToolCall(SEND_REQUEST_TOOL, """
                            {"method":"GET","url":"%s","headers":[{"name":"Authorization","value":"Bearer {{secret:apiToken}}"}]}"""
                            .formatted(wireMock.baseUrl() + "/orders?token={{secret:apiToken}}")),
                    result(true, "Received status 200"));
        };

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlPathEqualTo("/orders"))
                .withQueryParam("token", equalTo("s3cr3t-4711"))
                .withHeader("Authorization", equalTo("Bearer s3cr3t-4711")));
        assertThat(userTexts).noneMatch(text -> text.contains("s3cr3t-4711")).anyMatch(text -> text.contains("{{secret:apiToken}}"));
        assertThat(result.logs()).noneMatch(line -> line.contains("s3cr3t-4711"));
    }

    @Test
    @DisplayName("The data of an earlier step reaches a later step attributed to the earlier step and marked as not belonging to the current one")
    void earlierStepDataReachesALaterStepAttributedToTheEarlierStep() {
        wireMock.stubFor(get(urlEqualTo("/ping")).willReturn(aResponse().withStatus(200).withBody("pong")));
        var firstStep = new TestStep("Open the panel", List.of("Panel = 'Bar gauge'"), null);
        var secondStep = new TestStep("Send a GET request to /ping", List.of("Dashboard name is 'State timeline'"), "Status is 200");
        var testCase = new TestCase("Step attribution", List.of(), List.of(), List.of(firstStep, secondStep));
        var userTexts = new CopyOnWriteArrayList<String>();
        Function<String, List<ScriptedToolCall>> script = userText -> {
            userTexts.addIfAbsent(userText);
            return userText.startsWith("## Test step action\nOpen the panel")
                    ? List.of(result(true, "Panel opened"))
                    : List.of(sendGet(wireMock.baseUrl() + "/ping"), result(true, "Received status 200"));
        };

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(userTexts).hasSize(2);
        assertThat(userTexts.getLast()).endsWith("""
                ## Test execution context data
                [{"step":{"number":1,"type":"test step","description":"Open the panel"},"belongsToCurrentStep":false,\
                "entries":[{"name":"Panel","value":"'Bar gauge'","source":"test step data"}]},\
                {"step":{"number":2,"type":"test step","description":"Send a GET request to /ping"},"belongsToCurrentStep":true,\
                "entries":[{"value":"Dashboard name is 'State timeline'","source":"test step data"}]}]""");
    }

    @Test
    @DisplayName("POST with a JSON body resolves body variables, merges headers and injects the default Content-Type")
    void postWithBodyAndCustomHeaderReachesStub() {
        wireMock.stubFor(post(urlEqualTo("/orders")).willReturn(aResponse().withStatus(201).withBody("created")));
        executionContext.addSharedData("itemId", "42");

        var testCase = singleStepTestCase("Post order", "Create an order for the stored item", "Status is 201");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                new ScriptedToolCall(SEND_REQUEST_TOOL, """
                        {"method":"POST","url":"%s","headers":[{"name":"X-Request-Source","value":"smoke"}],\
                        "body":"{\\"itemId\\":\\"${itemId}\\",\\"quantity\\":2}"}"""
                        .formatted(wireMock.baseUrl() + "/orders")),
                result(true, "Order created"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(postRequestedFor(urlEqualTo("/orders"))
                .withHeader("X-Request-Source", equalTo("smoke"))
                .withHeader("Content-Type", containing("application/json"))
                .withRequestBody(equalToJson("""
                        {"itemId":"42","quantity":2}""")));
    }

    @Test
    @DisplayName("A variable stored via the context tool in one step resolves in the next step's URL")
    void storedVariableFlowsAcrossSteps() {
        wireMock.stubFor(get(urlEqualTo("/items/42")).willReturn(aResponse().withStatus(200).withBody("found")));

        var storeStep = new TestStep("Store the resource id", List.of(), "The id is stored");
        var fetchStep = new TestStep("Fetch the stored item", List.of(), "Status is 200");
        var testCase = new TestCase("Cross-step data flow", List.of(), List.of(), List.of(storeStep, fetchStep));

        var storeToolResponse = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> {
            // The later step's message names this step too, as the step its stored value belongs to.
            if (userText.startsWith("## Test step action\n" + storeStep.stepDescription())) {
                if (round == 0) {
                    return storeVariable("resourceId", "42");
                }
                storeToolResponse.set(priorResults.getLast().text());
                return result(true, "Stored");
            }
            return round == 0 ? sendGet(wireMock.baseUrl() + "/items/${resourceId}") : result(true, "Fetched item 42");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(storeToolResponse.get()).contains("Added variable 'resourceId' with value '42'");
        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/items/42")));
    }

    @Test
    @DisplayName("Cookies set by an earlier response are propagated to later requests")
    void cookiesPropagateAcrossRequests() {
        wireMock.stubFor(get(urlEqualTo("/login"))
                .willReturn(aResponse().withStatus(200).withHeader("Set-Cookie", "SMOKE_SESSION=abc123")));
        wireMock.stubFor(get(urlEqualTo("/profile")).willReturn(aResponse().withStatus(200).withBody("profile")));

        var testCase = singleStepTestCase("Cookie propagation", "Log in and then fetch the profile", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/login"),
                sendGet(wireMock.baseUrl() + "/profile"),
                result(true, "Profile fetched"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/profile")).withCookie("SMOKE_SESSION", equalTo("abc123")));
    }

    @Test
    @DisplayName("JSON-schema validation of the last response passes for a matching body")
    void jsonSchemaValidationPasses() throws Exception {
        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"id":1,"name":"Alice"}""")));
        Path schema = Files.writeString(tempDir.resolve("user-schema.json"), """
                {
                  "$schema": "http://json-schema.org/draft-04/schema#",
                  "type": "object",
                  "required": ["id", "name"],
                  "properties": {
                    "id": {"type": "integer"},
                    "name": {"type": "string"}
                  }
                }""");

        var testCase = singleStepTestCase("Schema validation", "Fetch the user and validate the response schema",
                "Body matches the user schema");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/user"),
                new ScriptedToolCall(VALIDATE_SCHEMA_TOOL,
                        """
                        {"schemaPath":"%s"}""".formatted(jsonPath(schema))),
                result(true, "Schema matched"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/user")));
    }

    @Test
    @DisplayName("JSON-schema validation of the last response fails for a mismatching body")
    void jsonSchemaValidationFailsForMismatchingBody() throws Exception {
        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"id":"not-a-number"}""")));
        Path schema = Files.writeString(tempDir.resolve("user-schema.json"), """
                {
                  "$schema": "http://json-schema.org/draft-04/schema#",
                  "type": "object",
                  "required": ["id", "name"],
                  "properties": {
                    "id": {"type": "integer"},
                    "name": {"type": "string"}
                  }
                }""");

        var testCase = singleStepTestCase("Schema mismatch", "Fetch the user and validate the response schema",
                "Body matches the user schema");
        var validationOutcome = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> switch (round) {
            case 0 -> sendGet(wireMock.baseUrl() + "/user");
            case 1 -> new ScriptedToolCall(VALIDATE_SCHEMA_TOOL, """
                    {"schemaPath":"%s"}""".formatted(jsonPath(schema)));
            default -> {
                validationOutcome.set(priorResults.getLast().text());
                yield result(false, "Response body does not match the user schema");
            }
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(FAILED);
        assertThat(result.generalErrorMessage()).contains("Response body does not match the user schema");
        // The mismatch was reported to the model as the tool's result rather than as an exception.
        assertThat(validationOutcome.get()).contains("Schema validation failed");
    }

    @Test
    @DisplayName("SSRF guard blocks a link-local/metadata host and nothing leaves the agent")
    void ssrfGuardBlocksMetadataHost() {
        // With no allow-list configured, the guard falls back to SSRF range-blocking.
        when(config.getOutboundHostAllowlist()).thenReturn(Set.of());

        var testCase = singleStepTestCase("SSRF guard", "Read the cloud metadata endpoint", "Metadata is returned");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet("http://169.254.169.254/latest/meta-data/"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("blocked address");
        });
        assertThat(wireMock.getAllServeEvents()).isEmpty();
    }

    @Test
    @DisplayName("SSRF guard refuses to follow a redirect from an allowed host to a host outside the allow-list")
    void ssrfGuardBlocksARedirectToAHostOutsideTheAllowList() {
        wireMock.stubFor(get(urlEqualTo("/redirect"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", "http://169.254.169.254/latest/meta-data/")));
        var testCase = singleStepTestCase("SSRF redirect", "Send a GET request to /redirect", "Metadata is returned");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(sendGet(wireMock.baseUrl() + "/redirect"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("Host '169.254.169.254' is not in the configured outbound allow-list");
        });
        wireMock.verify(1, getRequestedFor(urlEqualTo("/redirect")));
    }

    @Test
    @DisplayName("uploadFile is refused when no upload base directory is configured")
    void uploadFileRefusedWhenBaseDirUnset() throws Exception {
        Path file = Files.writeString(tempDir.resolve("payload.txt"), "data");
        wireMock.stubFor(post(urlEqualTo("/upload")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("Upload refused", "Upload the payload file", "File is uploaded");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                uploadFile(wireMock.baseUrl() + "/upload", file));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult ->
                assertThat(stepResult.errorMessage()).contains("upload base directory"));
        wireMock.verify(0, postRequestedFor(urlEqualTo("/upload")));
    }

    @Test
    @DisplayName("uploadFile succeeds for a file inside the configured base directory")
    void uploadFileSucceedsWithinBaseDir() throws Exception {
        Path baseDir = Files.createDirectories(tempDir.resolve("uploads"));
        Path file = Files.writeString(baseDir.resolve("payload.txt"), "data");
        when(config.getUploadBaseDir()).thenReturn(Optional.of(baseDir.toString()));
        wireMock.stubFor(post(urlEqualTo("/upload")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("Upload allowed", "Upload the payload file", "File is uploaded");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                uploadFile(wireMock.baseUrl() + "/upload", file), result(true, "File uploaded"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(postRequestedFor(urlEqualTo("/upload")));
    }

    @Test
    @DisplayName("uploadFile is refused for a file outside the configured base directory")
    void uploadFileRefusedOutsideBaseDir() throws Exception {
        Path baseDir = Files.createDirectories(tempDir.resolve("uploads"));
        Path outsideFile = Files.writeString(Files.createDirectories(tempDir.resolve("outside")).resolve("payload.txt"), "data");
        when(config.getUploadBaseDir()).thenReturn(Optional.of(baseDir.toString()));
        wireMock.stubFor(post(urlEqualTo("/upload")).willReturn(aResponse().withStatus(200)));

        var testCase = singleStepTestCase("Upload escape", "Upload a file outside the upload directory", "File is uploaded");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                uploadFile(wireMock.baseUrl() + "/upload", outsideFile));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult ->
                assertThat(stepResult.errorMessage()).contains("outside the allowed upload directory"));
        wireMock.verify(0, postRequestedFor(urlEqualTo("/upload")));
    }

    @Test
    @DisplayName("An over-budget run terminates with ERROR instead of running away")
    void budgetExhaustionTerminatesRun() {
        // A 1-second time budget plus a retry whose delay exceeds it (1.2s leaves a deterministic margin) makes the
        // budget check fail on the second attempt.
        when(config.budgets().executionTimeBudgetSeconds()).thenReturn(1);
        when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(3, 1200, 10000));
        startTaskBudget();
        wireMock.stubFor(get(urlEqualTo("/slow")).willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Budget exhaustion", "Send a GET request to /slow", "Status is 201");
        // The verification keeps failing, forcing the agent into the retry path where the time budget is re-checked.
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/slow"), result(false, "Status was not 201 yet"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("budget exceeded");
        });
    }

    @Test
    @DisplayName("An exhausted token budget terminates the run with ERROR, with zero sleep")
    void tokenBudgetExhaustionTerminatesRun() {
        // Two scripted responses consume 20 tokens through the real ChatModelEventListener; a 15-token budget trips
        // the budget check on the retry invocation.
        when(config.budgets().tokenBudget()).thenReturn(15);
        startTaskBudget();
        wireMock.stubFor(get(urlEqualTo("/tokens")).willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Token budget", "Send a GET request to /tokens", "Status is 201");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/tokens"), result(false, "Status was not 201 yet"));
        var model = new FakeChatModel(FakeChatModel.ofSequence(script),
                List.of(new ChatModelEventListener(budgetManager, new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"),
                        "execute_test_step", "openai", "scripted-model", null)));

        TestExecutionResult result = execute(testCase, model);

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("Token budget exceeded");
        });
    }

    @Test
    @DisplayName("An exhausted tool-call limit of the task terminates the run with ERROR before the tool beyond the limit runs")
    void toolCallLimitExhaustionTerminatesRun() {
        when(config.budgets().toolCallsLimitPerTask()).thenReturn(OptionalInt.of(1));
        startTaskBudget();
        wireMock.stubFor(get(urlEqualTo("/tools")).willReturn(aResponse().withStatus(200).withBody("ok")));

        var testCase = singleStepTestCase("Tool call budget", "Send two GET requests to /tools", "Status is 201");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(sendGet(wireMock.baseUrl() + "/tools"),
                sendGet(wireMock.baseUrl() + "/tools"), result(false, "Status was not 201 yet"));

        var model = new FakeChatModel(FakeChatModel.ofSequence(script), List.of(new ChatModelEventListener(budgetManager,
                new GenAiMetrics(OpenTelemetry.noop(), "org.quaia"), "execute_test_step", "openai", "scripted-model", null)));

        TestExecutionResult result = execute(testCase, model);

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("Tool call limit exceeded: 2 > 1");
        });
        wireMock.verify(1, getRequestedFor(urlEqualTo("/tools")));
    }

    @Test
    @DisplayName("OpenAPI validation of the last response passes for a spec-conformant body")
    void openApiValidationPasses() throws Exception {
        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"id":1,"name":"Alice"}""")));
        Path spec = Files.writeString(tempDir.resolve("user-api.json"), openApiSpecForGetUser());

        var testCase = singleStepTestCase("OpenAPI validation", "Fetch the user and validate the response against the spec",
                "Response matches the OpenAPI spec");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/user"),
                validateOpenApi(spec),
                result(true, "Spec matched"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/user")));
    }

    @Test
    @DisplayName("OpenAPI validation reports a spec violation to the model as data and the verification fails")
    void openApiValidationFailsForMismatchingBody() throws Exception {
        // The body violates the spec: the required "name" property is missing.
        wireMock.stubFor(get(urlEqualTo("/user")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("""
                        {"id":1}""")));
        Path spec = Files.writeString(tempDir.resolve("user-api.json"), openApiSpecForGetUser());

        var testCase = singleStepTestCase("OpenAPI mismatch", "Fetch the user and validate the response against the spec",
                "Response matches the OpenAPI spec");
        var validationOutcome = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> switch (round) {
            case 0 -> sendGet(wireMock.baseUrl() + "/user");
            case 1 -> validateOpenApi(spec);
            default -> {
                validationOutcome.set(priorResults.getLast().text());
                yield result(false, "Response does not match the OpenAPI spec");
            }
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(FAILED);
        assertThat(result.generalErrorMessage()).contains("Response does not match the OpenAPI spec");
        // The violation was reported to the model as the tool's result rather than as an exception.
        assertThat(validationOutcome.get()).contains("OpenAPI Validation Failed");
    }

    @Test
    @DisplayName("A relative URL resolves against the configured base URI")
    void relativeUrlResolvesAgainstBaseUri() {
        when(config.getTargetBaseUri()).thenReturn(Optional.of(wireMock.baseUrl()));
        // setUp built the ApiContext before the stubbing above, so it must be re-created to pick up the base URI.
        apiContext = new ApiContext(config);
        wireMock.stubFor(get(urlEqualTo("/relative-ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Base URI resolution", "Send a GET request to /relative-ping", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet("/relative-ping"), result(true, "Received status 200"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(getRequestedFor(urlEqualTo("/relative-ping")));
    }

    @Test
    @DisplayName("loadJsonData loads a file whose content resolves as the request body of a later call")
    void loadJsonDataFlowsIntoRequestBody() throws Exception {
        String payload = """
                {"itemId":"42","quantity":2}""";
        Path file = Files.writeString(tempDir.resolve("payload.json"), payload);
        wireMock.stubFor(post(urlEqualTo("/orders")).willReturn(aResponse().withStatus(201).withBody("created")));

        var testCase = singleStepTestCase("JSON data load", "Create an order from the payload file", "Status is 201");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                new ScriptedToolCall(LOAD_JSON_TOOL, """
                        {"filePath":"%s","variableName":"payload"}""".formatted(jsonPath(file))),
                new ScriptedToolCall(SEND_REQUEST_TOOL, """
                        {"method":"POST","url":"%s","body":"${payload}"}""".formatted(wireMock.baseUrl() + "/orders")),
                result(true, "Order created"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMock.verify(postRequestedFor(urlEqualTo("/orders")).withRequestBody(equalToJson(payload)));
    }

    @Test
    @DisplayName("loadCsvData loads the rows and reports the count to the model")
    void loadCsvDataReportsLoadedRows() throws Exception {
        Path file = Files.writeString(tempDir.resolve("data.csv"), """
                id,name
                42,Alice""");

        var testCase = singleStepTestCase("CSV data load", "Load the test data file", "Data is loaded");
        var toolResponse = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> {
            if (round == 0) {
                return new ScriptedToolCall(LOAD_CSV_TOOL, """
                        {"filePath":"%s","variableName":"rows"}""".formatted(jsonPath(file)));
            }
            toolResponse.set(priorResults.getLast().text());
            return result(true, "Data loaded");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        assertThat(toolResponse.get()).contains("Loaded 1 items");
    }

    @Test
    @DisplayName("A precondition action error yields ERROR without executing any step")
    void preconditionActionFailureYieldsError() {
        // With no allow-list configured, the SSRF guard aborts the request with a non-retryable tool error, which is
        // the action-error (as opposed to verification-failure) precondition path.
        when(config.getOutboundHostAllowlist()).thenReturn(Set.of());

        var precondition = "The metadata endpoint is reachable";
        var step = new TestStep("Send a GET request to /resource", List.of(), "Status is 200");
        var testCase = new TestCase("Precondition action error", List.of(new Precondition(precondition, List.of())), List.of(),
                List.of(step));
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet("http://169.254.169.254/latest/meta-data/"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).isEmpty();
        assertThat(result.preconditionResults()).singleElement().satisfies(preconditionResult -> {
            assertThat(preconditionResult.success()).isFalse();
            assertThat(preconditionResult.errorMessage()).contains("Failure while executing precondition").contains("blocked address");
        });
        assertThat(result.generalErrorMessage()).contains("Failure while executing precondition");
    }

    @Test
    @DisplayName("A precondition answered with plain text again after it was asked to call a tool yields ERROR")
    void preconditionNoModelResultYieldsError() {
        var precondition = "The resource endpoint is reachable";
        var step = new TestStep("Send a GET request to /resource", List.of(), "Status is 200");
        var testCase = new TestCase("Precondition without tool call", List.of(new Precondition(precondition, List.of())), List.of(),
                List.of(step));
        var modelCalls = new AtomicInteger();
        Script script = (userText, round, priorResults) -> {
            modelCalls.incrementAndGet();
            return ScriptedToolCall.plainText("The precondition is met.");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).isEmpty();
        assertThat(result.preconditionResults()).singleElement().satisfies(preconditionResult -> {
            assertThat(preconditionResult.success()).isFalse();
            assertThat(preconditionResult.errorMessage()).contains("Failure while executing precondition")
                    .contains(PLAIN_TEXT_ANSWER_FAILURE);
        });
        assertThat(result.generalErrorMessage()).contains(PLAIN_TEXT_ANSWER_FAILURE);
        assertThat(modelCalls).as("the first answer and three reprompts").hasValue(4);
    }

    @Test
    @DisplayName("A failed precondition verification yields ERROR, matching the UI agent's status contract")
    void preconditionVerificationFailureYieldsError() {
        wireMock.stubFor(get(urlEqualTo("/setup")).willReturn(aResponse().withStatus(500).withBody("not ready")));

        var precondition = "The resource endpoint is reachable";
        var step = new TestStep("Send a GET request to /resource", List.of(), "Status is 200");
        var testCase = new TestCase("Precondition verification failure", List.of(new Precondition(precondition, List.of())), List.of(),
                List.of(step));
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMock.baseUrl() + "/setup"), result(false, "Setup endpoint returned 500"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).isEmpty();
        assertThat(result.preconditionResults()).singleElement().satisfies(preconditionResult -> {
            assertThat(preconditionResult.success()).isFalse();
            assertThat(preconditionResult.errorMessage()).contains("Precondition verification failed")
                    .contains("Setup endpoint returned 500");
        });
        assertThat(result.generalErrorMessage()).contains("Setup endpoint returned 500");
    }

    @Test
    @DisplayName("A step answered with plain text again after it was asked to call a tool yields ERROR")
    void stepWithNoToolCallYieldsError() {
        var testCase = singleStepTestCase("Step without tool call", "Send a GET request to /ping", "Status is 200");
        var modelCalls = new AtomicInteger();
        Script script = (userText, round, priorResults) -> {
            modelCalls.incrementAndGet();
            return ScriptedToolCall.plainText("I have sent the request and the status was 200.");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("Error while executing test step").contains(PLAIN_TEXT_ANSWER_FAILURE);
        });
        assertThat(result.generalErrorMessage()).contains(PLAIN_TEXT_ANSWER_FAILURE);
        assertThat(modelCalls).as("the first answer and three reprompts").hasValue(4);
    }

    @Test
    @DisplayName("A self-signed HTTPS endpoint is rejected when relaxed HTTPS validation is off")
    void selfSignedHttpsFailsWithoutRelaxedValidation() {
        wireMockHttps.stubFor(get(urlEqualTo("/secure-ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Strict HTTPS", "Send a GET request to the HTTPS endpoint", "Status is 200");
        // The certificate rejection surfaces as a tool error fed back to the model, which keeps re-sending the request
        // until the repeating error exhausts the retry policy of this invocation, so the step ends as an action error
        // rather than a failed verification.
        var toolErrorFedBackToModel = new AtomicReference<String>();
        Script script = (userText, round, priorResults) -> {
            if (round > 0) {
                toolErrorFedBackToModel.set(priorResults.getLast().text());
            }
            return sendGet(wireMockHttps.baseUrl() + "/secure-ping");
        };

        TestExecutionResult result = execute(testCase, new FakeChatModel(script));

        assertThat(result.testExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.stepResults()).singleElement().satisfies(stepResult -> {
            assertThat(stepResult.executionStatus()).isEqualTo(TestStepResultStatus.ERROR);
            assertThat(stepResult.errorMessage()).contains("Error while sending request");
        });
        assertThat(toolErrorFedBackToModel.get()).contains("PKIX path building failed");
        wireMockHttps.verify(0, getRequestedFor(urlEqualTo("/secure-ping")));
    }

    @Test
    @DisplayName("Relaxed HTTPS validation accepts the self-signed certificate")
    void selfSignedHttpsPassesWithRelaxedValidation() {
        when(config.getRelaxedHttpsValidation()).thenReturn(true);
        // setUp built the ApiContext before the stubbing above, so it must be re-created to pick up the relaxed flag.
        apiContext = new ApiContext(config);
        wireMockHttps.stubFor(get(urlEqualTo("/secure-ping")).willReturn(aResponse().withStatus(200).withBody("pong")));

        var testCase = singleStepTestCase("Relaxed HTTPS", "Send a GET request to the HTTPS endpoint", "Status is 200");
        Function<String, List<ScriptedToolCall>> script = userText -> List.of(
                sendGet(wireMockHttps.baseUrl() + "/secure-ping"), result(true, "Received status 200"));

        TestExecutionResult result = execute(testCase, model(script));

        assertThat(result.testExecutionStatus()).isEqualTo(PASSED);
        wireMockHttps.verify(getRequestedFor(urlEqualTo("/secure-ping")));
    }

    private TestExecutionResult execute(@NotNull TestCase testCase, @NotNull FakeChatModel model) {
        return buildAgent(model).executeTestCase(testCase);
    }

    private static TestCase singleStepTestCase(@NotNull String name, @NotNull String stepDescription, @NotNull String expectedResults) {
        return new TestCase(name, List.of(), List.of(), List.of(new TestStep(stepDescription, List.of(), expectedResults)));
    }

    private static FakeChatModel model(@NotNull Function<String, List<ScriptedToolCall>> sequenceByUserMessage) {
        return new FakeChatModel(FakeChatModel.ofSequence(sequenceByUserMessage));
    }

    static ScriptedToolCall sendGet(@NotNull String url) {
        return new ScriptedToolCall(SEND_REQUEST_TOOL, """
                {"method":"GET","url":"%s"}""".formatted(url));
    }

    private static ScriptedToolCall sendGetWithAuth(@NotNull String url, @NotNull String authType) {
        return new ScriptedToolCall(SEND_REQUEST_TOOL, """
                {"method":"GET","url":"%s","authType":"%s"}""".formatted(url, authType));
    }

    private static ScriptedToolCall uploadFile(@NotNull String url, @NotNull Path file) {
        return new ScriptedToolCall(UPLOAD_FILE_TOOL, """
                {"url":"%s","filePath":"%s","multipartName":"file"}""".formatted(url, jsonPath(file)));
    }

    private static ScriptedToolCall validateOpenApi(@NotNull Path spec) {
        return new ScriptedToolCall(VALIDATE_OPENAPI_TOOL, """
                {"specPath":"%s","method":"GET","path":"/user"}""".formatted(jsonPath(spec)));
    }

    /** A minimal OpenAPI spec describing GET /user with a JSON response that requires "id" and "name". */
    private static String openApiSpecForGetUser() {
        return """
                {
                  "openapi": "3.0.0",
                  "info": {"title": "User API", "version": "1.0"},
                  "paths": {
                    "/user": {
                      "get": {
                        "responses": {
                          "200": {
                            "description": "The user",
                            "content": {
                              "application/json": {
                                "schema": {
                                  "type": "object",
                                  "required": ["id", "name"],
                                  "properties": {
                                    "id": {"type": "integer"},
                                    "name": {"type": "string"}
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }""";
    }

    private static ScriptedToolCall storeVariable(@NotNull String name, @NotNull String value) {
        return new ScriptedToolCall(STORE_VARIABLE_TOOL, """
                {"variableName":"%s","variableValue":"%s"}""".formatted(name, value));
    }

    static ScriptedToolCall result(boolean success, @NotNull String message) {
        return new ScriptedToolCall(RESULT_TOOL, """
                {"%s":{"success":%b,"message":"%s"}}""".formatted(RESULT_PARAM, success, message));
    }

    private static String resultToolParameterName() {
        try {
            return VerificationExecutionResult.class
                    .getMethod(RESULT_TOOL, VerificationExecutionResult.class)
                    .getParameters()[0].getName();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Final-result tool method not found", e);
        }
    }

    /** Escapes a filesystem path so it is a valid JSON string value (Windows paths contain backslashes). */
    private static String jsonPath(@NotNull Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    /** Creates the mocked config with the defaults every hand-wired agent of this test needs. */
    static ApiTestAgentConfig newSmokeConfig() {
        ApiTestAgentConfig config = mock(ApiTestAgentConfig.class);
        lenient().when(config.getTargetBaseUri()).thenReturn(Optional.empty());
        lenient().when(config.getProxyHost()).thenReturn(Optional.empty());
        lenient().when(config.getProxyPort()).thenReturn(8080);
        lenient().when(config.getRelaxedHttpsValidation()).thenReturn(false);
        lenient().when(config.getDefaultContentType()).thenReturn("application/json");
        lenient().when(config.getDefaultAuthType()).thenReturn(AuthType.NONE);
        // WireMock binds to loopback, so it must be allow-listed to pass the SSRF guard.
        lenient().when(config.getOutboundHostAllowlist()).thenReturn(Set.of("localhost", "127.0.0.1"));
        lenient().when(config.getUploadBaseDir()).thenReturn(Optional.empty());
        lenient().when(config.getActionRetryPolicy()).thenReturn(new RetryPolicy(2, 10, 5000));
        var budgets = mock(BudgetSettings.class);
        lenient().when(config.budgets()).thenReturn(budgets);
        lenient().when(budgets.executionTimeBudgetSeconds()).thenReturn(3000);
        lenient().when(budgets.tokenBudget()).thenReturn(1_000_000);
        lenient().when(budgets.toolCallsBudget()).thenReturn(10);
        // The context data tools confine every file they load to this folder, so it must be a real path.
        lenient().when(config.getTestDataFolder()).thenReturn(System.getProperty("java.io.tmpdir"));
        lenient().when(config.getApiSchemaFolder()).thenReturn(System.getProperty("java.io.tmpdir"));
        // The production key convention, which the agent applies to the secret registry at the start of every run.
        lenient().when(config.getSensitiveDataKeyPattern())
                .thenReturn(Pattern.compile("(?i).*(password|passwd|pwd|pin|token|secret|api[_-]?key|credential).*"));
        return config;
    }

    private void startTaskBudget() {
        budgetManager = new BudgetManager(config);
        budgetManager.beginTask("smoke-task");
    }

    private ApiTestAgent buildAgent(FakeChatModel model) {
        return buildAgent(model, config, budgetManager, apiContext, executionContext, logCapture);
    }

    /** Hand-wires the whole real API agent graph around a scripted model; shared with {@link ApiAgentA2aIntegrationTest}. */
    static ApiTestAgent buildAgent(FakeChatModel model, ApiTestAgentConfig config, BudgetManager budgetManager,
                                   ApiContext apiContext, TestExecutionContext executionContext,
                                   LogCapture logCapture) {
        var requestTools = new ApiRequestTools(apiContext, executionContext, config);
        var assertionTools = new ApiAssertionTools(apiContext, executionContext, config);
        var dataTools = new TestContextDataTools(executionContext, config);
        var toolProvider = new InheritanceAwareToolProvider<>(budgetManager, List.of(requestTools, assertionTools, dataTools),
                VerificationExecutionResult.class);

        var retryPolicy = config.getActionRetryPolicy();
        var tools = List.of(requestTools, assertionTools, dataTools);
        ApiTestStepActionAgent stepAgent = withAgentDefaults(AiServices.builder(ApiTestStepActionAgent.class),
                AgentDescription.of("execute_test_step", FakeChatModel.MODEL_NAME, VerificationExecutionResult.class, null, tools),
                new DefaultToolErrorHandler(retryPolicy))
                .chatModel(model)
                .systemMessageProvider(request -> "You are an API test execution agent.")
                .toolProvider(toolProvider)
                .maxToolCallingRoundTrips(10)
                .build();
        ApiPreconditionActionAgent preconditionAgent = withAgentDefaults(AiServices.builder(ApiPreconditionActionAgent.class),
                AgentDescription.of("execute_precondition", FakeChatModel.MODEL_NAME, VerificationExecutionResult.class, null, tools),
                new DefaultToolErrorHandler(retryPolicy))
                .chatModel(model)
                .systemMessageProvider(request -> "You are an API test execution agent.")
                .toolProvider(toolProvider)
                .maxToolCallingRoundTrips(10)
                .build();

        return new ApiTestAgent(config, executionContext, logCapture, () -> preconditionAgent, () -> stepAgent);
    }
}
