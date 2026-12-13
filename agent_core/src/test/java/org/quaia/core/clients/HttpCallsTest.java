// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.headRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.temporaryRedirect;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.clients.HttpCalls.basicAuthorization;
import static org.quaia.core.clients.HttpCalls.download;
import static org.quaia.core.clients.HttpCalls.downloadToFile;
import static org.quaia.core.clients.HttpCalls.formEncoded;
import static org.quaia.core.clients.HttpCalls.isSameOrigin;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.putJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.HttpCalls.sendReturningAnyStatus;

class HttpCallsTest {
    private static final Duration TIMEOUT = ofSeconds(5);
    private static final Set<Integer> RETRYABLE = Set.of(429, 503);
    private static final HttpCallPolicy QUICK_RETRIES = new HttpCallPolicy("Test API", new RetryPolicy(2, 1, 0, 2), RETRYABLE, false);
    private static final String FLAKY = "flaky";

    private WireMockServer service;

    @BeforeEach
    void startService() {
        service = new WireMockServer(wireMockConfig().dynamicPort());
        service.start();
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @Test
    void send_shouldReturnTheResponse_whenTheServiceAnswersSuccessfully() {
        service.stubFor(get("/items").willReturn(ok("[1, 2]")));

        var response = send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("[1, 2]");
    }

    @Test
    void send_shouldRepeatTheCallAndLogEachRetry_whenTheServiceAnswersWithARetryableStatus() {
        stubFailuresThenSuccess(2, serviceUnavailable());

        var messages = loggedMessagesOf(HttpCalls.class, () ->
                assertThat(send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES).body()).isEqualTo("done"));

        service.verify(3, getRequestedFor(urlEqualTo("/items")));
        assertThat(messages).containsExactly(
                "Test API answered with HTTP 503 (attempt 1/3), retrying in 1 ms",
                "Test API answered with HTTP 503 (attempt 2/3), retrying in 2 ms");
    }

    @Test
    void send_shouldFailWithTheStatus_whenTheLastAttemptGetsARetryableStatus() {
        service.stubFor(get("/items").willReturn(serviceUnavailable()));

        assertThatThrownBy(() -> send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(503))
                .hasMessage("Test API answered with status 503");
        service.verify(3, getRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void send_shouldFailAtOnce_whenTheStatusIsNotRetryable() {
        service.stubFor(get("/items").willReturn(badRequest()));

        assertThatThrownBy(() -> send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        service.verify(1, getRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void send_shouldKeepTheAnswerOfAFailedCall_cutToItsLimit() {
        service.stubFor(get("/short").willReturn(badRequest().withBody("{\"message\": \"No permission\"}")));
        service.stubFor(get("/long").willReturn(badRequest().withBody("x".repeat(HttpCallException.MAX_ANSWER_LENGTH + 1))));
        service.stubFor(get("/empty").willReturn(badRequest()));

        assertThatThrownBy(() -> send(request(url("/short"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.answer()).hasValue("{\"message\": \"No permission\"}"));
        assertThatThrownBy(() -> send(request(url("/long"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class,
                        e -> assertThat(e.answer()).hasValue("x".repeat(HttpCallException.MAX_ANSWER_LENGTH)));
        assertThatThrownBy(() -> send(request(url("/empty"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.answer()).isEmpty());
    }

    @Test
    @Timeout(10)
    void send_shouldWaitAsTheServiceAsks_whenThePolicyHonoursRetryAfter() {
        stubFailuresThenSuccess(1, aResponse().withStatus(429).withHeader("Retry-After", "0"));
        var slowPolicy = new HttpCallPolicy("Test API", new RetryPolicy(1, 60_000, 0), RETRYABLE, true);

        var messages = loggedMessagesOf(HttpCalls.class, () -> send(request(url("/items"), TIMEOUT).GET().build(), slowPolicy));

        assertThat(messages).containsExactly("Test API answered with HTTP 429 (attempt 1/2), retrying in 0 ms");
    }

    @Test
    @Timeout(10)
    void send_shouldWaitNoLongerThanThePolicysMaximumDelay_whenTheServiceAsksForMore() {
        stubFailuresThenSuccess(1, aResponse().withStatus(429).withHeader("Retry-After", "120"));
        var cappedPolicy = new HttpCallPolicy("Test API", new RetryPolicy(1, 60_000, 0, 1, 5, 0), RETRYABLE, true);

        var messages = loggedMessagesOf(HttpCalls.class, () -> send(request(url("/items"), TIMEOUT).GET().build(), cappedPolicy));

        assertThat(messages).containsExactly("Test API answered with HTTP 429 (attempt 1/2), retrying in 5 ms");
    }

    @Test
    void send_shouldKeepItsOwnDelay_whenThePolicyDoesNotHonourRetryAfter() {
        stubFailuresThenSuccess(1, aResponse().withStatus(429).withHeader("Retry-After", "120"));

        var messages = loggedMessagesOf(HttpCalls.class,
                () -> send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES));

        assertThat(messages).containsExactly("Test API answered with HTTP 429 (attempt 1/3), retrying in 1 ms");
    }

    @Test
    void send_shouldRepeatTheCall_whenTheServiceDoesNotAnswerInTime() {
        service.stubFor(get("/items").inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(ok("late").withFixedDelay(2_000)).willSetStateTo("answered"));
        service.stubFor(get("/items").inScenario(FLAKY).whenScenarioStateIs("answered").willReturn(ok("in time")));

        var response = send(request(url("/items"), Duration.ofMillis(300)).GET().build(), QUICK_RETRIES);

        assertThat(response.body()).isEqualTo("in time");
        service.verify(2, getRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void send_shouldNotRepeatACallThatGotNoAnswerInTime_underAPolicyThatRetriesOnlyAfterItsStatuses() {
        service.stubFor(post("/items").willReturn(ok("late").withFixedDelay(2_000)));
        var statusesOnly = HttpCallPolicy.onlyAfterStatuses("Test API", new RetryPolicy(2, 1, 0, 2), RETRYABLE);

        assertThatThrownBy(() -> send(postJson(request(url("/items"), Duration.ofMillis(300)), Map.of()).build(), statusesOnly))
                .isInstanceOf(HttpCallException.class).hasCauseInstanceOf(HttpTimeoutException.class);
        service.verify(1, postRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void send_shouldRepeatTheCallAfterItsStatus_underAPolicyThatRetriesOnlyAfterItsStatuses() {
        stubFailuresThenSuccess(1, aResponse().withStatus(503).withHeader("Retry-After", "0"));
        var statusesOnly = HttpCallPolicy.onlyAfterStatuses("Test API", new RetryPolicy(2, 60_000, 0, 2), RETRYABLE);

        assertThat(send(request(url("/items"), TIMEOUT).GET().build(), statusesOnly).statusCode()).isEqualTo(200);
        assertThat(statusesOnly.honoursRetryAfter()).isTrue();
    }

    // A POST, because the JDK client repeats a GET after a reset connection on its own.
    @Test
    void send_shouldFailAtOnce_whenTheConnectionIsReset_andThePolicyRetriesOnlyTimeoutsAndRefusedConnections() {
        stubResetThenSuccess();

        assertThatThrownBy(() -> send(postJson(request(url("/items"), TIMEOUT), Map.of()).build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).isEmpty())
                .hasMessageStartingWith("Test API could not be reached");
        service.verify(1, postRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void send_shouldRepeatTheCall_whenTheConnectionIsReset_andThePolicyRetriesEveryTransportFailure() {
        stubResetThenSuccess();
        var idempotentPolicy = new HttpCallPolicy("Test API", new RetryPolicy(2, 1, 0, 2), RETRYABLE, false, true);

        assertThat(send(postJson(request(url("/items"), TIMEOUT), Map.of()).build(), idempotentPolicy).body()).isEqualTo("done");
        service.verify(2, postRequestedFor(urlEqualTo("/items")));
    }

    private void stubResetThenSuccess() {
        service.stubFor(post("/items").inScenario(FLAKY).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("reset"));
        service.stubFor(post("/items").inScenario(FLAKY).whenScenarioStateIs("reset").willReturn(ok("done")));
    }

    @Test
    void send_shouldFailWithTheConnectionError_whenTheServiceStaysUnreachable() throws IOException {
        var unreachableUrl = "http://localhost:%d/items".formatted(freePort());

        assertThatThrownBy(() -> send(request(unreachableUrl, TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).isEmpty())
                .hasMessageStartingWith("Test API could not be reached")
                .hasCauseInstanceOf(ConnectException.class);
    }

    @Test
    void send_shouldFailAndKeepTheInterruption_whenTheCallingThreadIsInterrupted() {
        service.stubFor(get("/items").willReturn(ok("[]").withFixedDelay(2_000)));
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES))
                    .isInstanceOf(HttpCallException.class)
                    .hasMessage("The call to Test API was interrupted")
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void postJson_shouldSendTheBodyAsJson() {
        service.stubFor(post("/items").willReturn(ok()));

        send(postJson(request(url("/items"), TIMEOUT), Map.of("issueId", 10001)).build(), QUICK_RETRIES);

        service.verify(postRequestedFor(urlEqualTo("/items"))
                .withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(equalToJson("{\"issueId\": 10001}")));
    }

    @Test
    void putJson_shouldSendTheBodyAsJson() {
        service.stubFor(put("/items").willReturn(ok()));

        send(putJson(request(url("/items"), TIMEOUT), Map.of("points", 1)).build(), QUICK_RETRIES);

        service.verify(putRequestedFor(urlEqualTo("/items"))
                .withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(equalToJson("{\"points\": 1}")));
    }

    @Test
    void request_shouldUseHttp11_whenTheEndpointIsCleartext() {
        HttpRequest cleartext = request("http://guard:8000/check", TIMEOUT).GET().build();
        HttpRequest encrypted = request("https://guard.example.com/check", TIMEOUT).GET().build();

        assertThat(cleartext.version()).hasValue(Version.HTTP_1_1);
        assertThat(encrypted.version()).hasValue(Version.HTTP_2);
        assertThat(cleartext.timeout()).hasValue(TIMEOUT);
    }

    @Test
    void readJson_shouldFail_whenTheTextIsNoJsonOfTheType() {
        assertThatThrownBy(() -> readJson("not json", Map.class)).isInstanceOf(UncheckedIOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"KAN-T12", "PROJ_1", "v1.2", "a~b"})
    void pathSegment_shouldAcceptASingleSegment(String value) {
        assertThat(pathSegment(value)).isEqualTo(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "KAN-1/links", "KAN-1?x=1", "KAN-1#frag", "..", ".", "a b", "KAN%2F1", "..\\etc"})
    void pathSegment_shouldReject_whenTheValueCouldChangeTheResource(String value) {
        assertThatThrownBy(() -> pathSegment(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'%s' is not a valid URL path segment".formatted(value));
    }

    @Test
    void pathSegment_shouldRejectASubDelimiter_unlessTheCallerAllowsIt() {
        assertThatThrownBy(() -> pathSegment("b!drive-1")).isInstanceOf(IllegalArgumentException.class);
        assertThat(pathSegment("b!drive-1", "!")).isEqualTo("b!drive-1");
        assertThat(pathSegment("!", "!")).isEqualTo("!");
    }

    @ParameterizedTest
    @ValueSource(strings = {"b!drive/1", "b!drive?x=1", "b!drive#x", "b!drive%2F1", "b!drive$1", "..", "", "b!\u00e9"})
    void pathSegment_shouldStillReject_whatTheAllowedSubDelimitersDoNotCover(String value) {
        assertThatThrownBy(() -> pathSegment(value, "!"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'%s' is not a valid URL path segment".formatted(value));
    }

    @Test
    void pathSegment_shouldIgnoreAnAllowedCharacterThatIsNoSubDelimiter() {
        assertThatThrownBy(() -> pathSegment("a/b", "/")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pathSegment("a%2Fb", "%")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void formEncoded_shouldEncodeNamesAndValuesAsAFormInTheirOrder() {
        var fields = List.of(Map.entry("scope", "https://graph.microsoft.com/.default"), Map.entry("a name", "s3cr+t/ ~*&="),
                Map.entry("empty", ""));

        assertThat(formEncoded(fields))
                .isEqualTo("scope=https%3A%2F%2Fgraph.microsoft.com%2F.default&a+name=s3cr%2Bt%2F+%7E*%26%3D&empty=");
        assertThat(formEncoded(List.of())).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "https://jira-mock:8443/a, https://jira-mock:8443, true",
            "https://jira.example.com:443/a, https://jira.example.com, true",
            "https://jira.example.com/a, https://jira.example.com:443, true",
            "http://jira.example.com:80/a, http://jira.example.com, true",
            "HTTPS://JIRA.Example.com/a, https://jira.example.com, true",
            "https://user@jira.example.com/a, https://jira.example.com, true",
            "http://jira.example.com/a, https://jira.example.com, false",
            "https://jira.example.com:8443/a, https://jira.example.com, false",
            "https://attacker.example.net/a, https://jira.example.com, false",
            "https://jira.example.com.attacker.example.net/a, https://jira.example.com, false",
            "https://jira_mock:8443/a, https://jira_mock:8443, false",
            "/a, https://jira.example.com, false"})
    void isSameOrigin_shouldCompareSchemeHostAndEffectivePort(String url, String baseUrl, boolean expected) {
        assertThat(isSameOrigin(URI.create(url), URI.create(baseUrl))).isEqualTo(expected);
    }

    @Test
    void download_shouldReturnTheBytesOfTheBody_sentWithTheHeaders() {
        service.stubFor(get("/file").willReturn(ok().withBody(new byte[]{1, 2, 3})));

        var content = download(url("/file"), Map.of("Authorization", "Basic secret"), TIMEOUT, 100, QUICK_RETRIES);

        assertThat(content).containsExactly(1, 2, 3);
        service.verify(getRequestedFor(urlEqualTo("/file")).withHeader("Authorization", equalTo("Basic secret")));
    }

    @Test
    void downloadToFile_shouldReplaceTheFileWithTheBody_sentWithTheHeaders_leavingNoPartialFile(@TempDir Path folder)
            throws IOException {
        service.stubFor(get("/file").willReturn(ok().withBody(new byte[]{1, 2, 3})));
        var target = folder.resolve("model.onnx");
        Files.write(target, new byte[]{9});

        downloadToFile(url("/file"), Map.of("Authorization", "Basic secret"), TIMEOUT, 3, target, QUICK_RETRIES);

        assertThat(target).hasBinaryContent(new byte[]{1, 2, 3});
        try (var files = Files.list(folder)) {
            assertThat(files).containsExactly(target);
        }
        service.verify(getRequestedFor(urlEqualTo("/file")).withHeader("Authorization", equalTo("Basic secret")));
    }

    @Test
    void downloadToFile_shouldFailLeavingNoFile_whenTheBodyIsLargerThanTheLimit(@TempDir Path folder) {
        service.stubFor(get("/file").willReturn(ok().withBody(new byte[]{1, 2, 3, 4})));
        var target = folder.resolve("model.onnx");

        assertThatThrownBy(() -> downloadToFile(url("/file"), Map.of(), TIMEOUT, 3, target, QUICK_RETRIES))
                .isInstanceOf(HttpCallException.class)
                .hasMessage("Test API sent more than 3 bytes for model.onnx");
        assertThat(folder).isEmptyDirectory();
    }

    @Test
    void downloadToFile_shouldFailLeavingNoFile_whenTheServiceRefusesTheDownload(@TempDir Path folder) {
        service.stubFor(get("/file").willReturn(aResponse().withStatus(404)));
        var target = folder.resolve("model.onnx");

        assertThatThrownBy(() -> downloadToFile(url("/file"), Map.of(), TIMEOUT, 3, target, QUICK_RETRIES))
                .isInstanceOf(HttpCallException.class)
                .hasMessage("Test API answered with status 404");
        assertThat(folder).isEmptyDirectory();
    }

    @ParameterizedTest
    @CsvSource({"0.25, 250", "1.5, 1500", "0.0004, 1", "2, 2000"})
    @Timeout(10)
    void send_shouldWaitTheFractionalSecondsTheServiceAsksFor_toTheMillisecond(String retryAfter, long expectedMillis) {
        stubFailuresThenSuccess(1, aResponse().withStatus(429).withHeader("Retry-After", retryAfter));
        var slowPolicy = new HttpCallPolicy("Test API", new RetryPolicy(1, 60_000, 0), RETRYABLE, true);

        var messages = loggedMessagesOf(HttpCalls.class, () -> send(request(url("/items"), TIMEOUT).GET().build(), slowPolicy));

        assertThat(messages).containsExactly("Test API answered with HTTP 429 (attempt 1/2), retrying in %d ms".formatted(expectedMillis));
    }

    @ParameterizedTest
    @CsvSource({"1E+2147483647, 5", "1E+100000000, 5", "1E-100000000, 1", "0E-100000000, 0", "0.000000000000000000000000000000001, 2",
            "-1, 2", "inf, 2", "1_000, 2"})
    @Timeout(10)
    void send_shouldBoundAnExtremeRetryAfterQuickly_andFallBackToThePolicysDelayForAnUnreadableOne(String retryAfter,
                                                                                                  long expectedMillis) {
        stubFailuresThenSuccess(1, aResponse().withStatus(429).withHeader("Retry-After", retryAfter));
        var policy = new HttpCallPolicy("Test API", new RetryPolicy(1, 2, 0, 1, 5, 0), RETRYABLE, true);

        var messages = loggedMessagesOf(HttpCalls.class, () -> send(request(url("/items"), TIMEOUT).GET().build(), policy));

        assertThat(messages).containsExactly("Test API answered with HTTP 429 (attempt 1/2), retrying in %d ms".formatted(expectedMillis));
    }

    @Test
    void send_shouldFailWithTheRedirectStatus_whenThePolicyDoesNotFollowRedirects() {
        service.stubFor(get("/items").willReturn(temporaryRedirect("/moved")));

        assertThatThrownBy(() -> send(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(302))
                .hasMessage("Test API answered with status 302");
        service.verify(0, getRequestedFor(urlEqualTo("/moved")));
    }

    @Test
    void send_shouldFollowARedirectWithTheCredentials_whenThePolicyFollowsRedirectsAndTheTargetStaysOnTheOrigin() {
        service.stubFor(get("/items").willReturn(temporaryRedirect("/moved")));
        service.stubFor(get("/moved").willReturn(ok("[1]")));

        var response = send(request(url("/items"), TIMEOUT).header("Authorization", "Basic secret").GET().build(),
                QUICK_RETRIES.followingRedirects());

        assertThat(response.body()).isEqualTo("[1]");
        service.verify(getRequestedFor(urlEqualTo("/moved")).withHeader("Authorization", equalTo("Basic secret")));
    }

    @Test
    void send_shouldDropOnlyTheCredentials_whenAFollowedRedirectLeavesTheOrigin() {
        var otherOrigin = "http://127.0.0.1:%d/moved".formatted(service.port());
        service.stubFor(get("/items").willReturn(aResponse().withStatus(301).withHeader("Location", otherOrigin)));
        service.stubFor(get("/moved").willReturn(ok("[1]")));

        var response = send(request(url("/items"), TIMEOUT).header("Authorization", "Bearer token").header("Accept", "application/json")
                .GET().build(), QUICK_RETRIES.followingRedirects());

        assertThat(response.body()).isEqualTo("[1]");
        service.verify(getRequestedFor(urlEqualTo("/moved")).withoutHeader("Authorization")
                .withHeader("Accept", equalTo("application/json")));
    }

    @Test
    void send_shouldTurnAPostIntoAGetWithoutItsBody_whenAFollowedRedirectIsSeeOther() {
        service.stubFor(post("/items").willReturn(aResponse().withStatus(303).withHeader("Location", "/result")));
        service.stubFor(get("/result").willReturn(ok("done")));

        var response = send(postJson(request(url("/items"), TIMEOUT), Map.of("name", "x")).build(), QUICK_RETRIES.followingRedirects());

        assertThat(response.body()).isEqualTo("done");
        service.verify(getRequestedFor(urlEqualTo("/result")).withoutHeader("Content-Type"));
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302})
    void send_shouldTurnAPostIntoAGetWithoutItsBody_whenAFollowedRedirectIsMovedOrFound(int status) {
        service.stubFor(post("/items").willReturn(aResponse().withStatus(status).withHeader("Location", "/result")));
        service.stubFor(get("/result").willReturn(ok("done")));

        var response = send(postJson(request(url("/items"), TIMEOUT), Map.of("name", "x")).build(), QUICK_RETRIES.followingRedirects());

        assertThat(response.body()).isEqualTo("done");
        service.verify(getRequestedFor(urlEqualTo("/result")).withoutHeader("Content-Type"));
        service.verify(0, postRequestedFor(urlEqualTo("/result")));
    }

    @Test
    void send_shouldKeepAHeadRequest_whenAFollowedRedirectIsSeeOther() {
        service.stubFor(head(urlEqualTo("/items")).willReturn(aResponse().withStatus(303).withHeader("Location", "/result")));
        service.stubFor(head(urlEqualTo("/result")).willReturn(ok()));

        var request = request(url("/items"), TIMEOUT).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
        send(request, QUICK_RETRIES.followingRedirects());

        service.verify(headRequestedFor(urlEqualTo("/result")));
        service.verify(0, getRequestedFor(urlEqualTo("/result")));
    }

    @Test
    void send_shouldRepeatThePostWithItsBody_whenAFollowedRedirectIsTemporary() {
        service.stubFor(post("/items").willReturn(aResponse().withStatus(307).withHeader("Location", "/other")));
        service.stubFor(post("/other").willReturn(ok("done")));

        var response = send(postJson(request(url("/items"), TIMEOUT), Map.of("name", "x")).build(), QUICK_RETRIES.followingRedirects());

        assertThat(response.body()).isEqualTo("done");
        service.verify(postRequestedFor(urlEqualTo("/other")).withRequestBody(equalToJson("{\"name\": \"x\"}")));
    }

    @Test
    void download_shouldKeepTheCredentials_whenARedirectStaysOnTheOrigin() {
        service.stubFor(get("/file").willReturn(temporaryRedirect("/stored/file")));
        service.stubFor(get("/stored/file").willReturn(ok("content")));

        var content = download(url("/file"), Map.of("Authorization", "Basic secret"), TIMEOUT, 100, QUICK_RETRIES);

        assertThat(content).asString().isEqualTo("content");
        service.verify(getRequestedFor(urlEqualTo("/stored/file")).withHeader("Authorization", equalTo("Basic secret")));
    }

    @Test
    void download_shouldDropOnlyTheCredentials_whenARedirectLeavesTheOrigin() {
        var otherOrigin = "http://127.0.0.1:%d/media/file".formatted(service.port());
        service.stubFor(get("/file").willReturn(aResponse().withStatus(302).withHeader("Location", otherOrigin)));
        service.stubFor(get("/media/file").willReturn(ok("content")));

        var content = download(url("/file"), Map.of("Authorization", "Basic secret", "Accept", "*/*"), TIMEOUT, 100, QUICK_RETRIES);

        assertThat(url("/file")).startsWith("http://localhost:");
        assertThat(content).asString().isEqualTo("content");
        service.verify(getRequestedFor(urlEqualTo("/media/file")).withoutHeader("Authorization").withHeader("Accept", equalTo("*/*")));
    }

    @Test
    void download_shouldFail_whenTheServiceRedirectsMoreThanTwentyTimes() {
        service.stubFor(get("/loop").willReturn(temporaryRedirect("/loop")));

        assertThatThrownBy(() -> download(url("/loop"), Map.of(), TIMEOUT, 100, QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(302))
                .hasMessage("Test API redirected the request more than 20 times");
        service.verify(21, getRequestedFor(urlEqualTo("/loop")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://localhost/file", "http://jira_mock:8080/file"})
    void download_shouldFail_whenTheServiceRedirectsToALocationTheClientCannotReach(String location) {
        service.stubFor(get("/file").willReturn(aResponse().withStatus(302).withHeader("Location", location)));

        assertThatThrownBy(() -> download(url("/file"), Map.of(), TIMEOUT, 100, QUICK_RETRIES))
                .isInstanceOf(HttpCallException.class)
                .hasMessage("Test API redirected the request to an invalid location");
    }

    @Test
    void download_shouldFailWithTheStatus_whenTheRedirectTargetAnswersWithAnError() {
        service.stubFor(get("/file").willReturn(temporaryRedirect("/gone")));
        service.stubFor(get("/gone").willReturn(aResponse().withStatus(404)));

        assertThatThrownBy(() -> download(url("/file"), Map.of(), TIMEOUT, 100, QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
    }

    @Test
    @Timeout(10)
    void download_shouldReadASlowButSteadyBodyWhole_evenWhenItTakesLongerThanTheTimeout() {
        service.stubFor(get("/file").willReturn(ok("0123456789").withChunkedDribbleDelay(5, 1_500)));

        assertThat(download(url("/file"), Map.of(), Duration.ofMillis(1_000), 100, QUICK_RETRIES)).asString().isEqualTo("0123456789");
    }

    @Test
    @Timeout(10)
    void download_shouldFailWithoutWaitingForTheRest_whenTheBodyStopsArrivingForLongerThanTheTimeout() throws Exception {
        var released = new CountDownLatch(1);
        try (var stallingServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var serving = Executors.newVirtualThreadPerTaskExecutor()) {
            serving.submit(() -> sendHalfABodyThenStall(stallingServer, released));
            var url = "http://localhost:%d/file".formatted(stallingServer.getLocalPort());
            long start = System.nanoTime();

            assertThatThrownBy(() -> download(url, Map.of(), Duration.ofMillis(500), 100, QUICK_RETRIES))
                    .isInstanceOf(HttpCallException.class)
                    .hasCauseInstanceOf(HttpTimeoutException.class)
                    .hasMessageContaining("Test API sent no data for PT0.5S");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            released.countDown();
        }
    }

    private static Void sendHalfABodyThenStall(ServerSocket server, CountDownLatch released) throws Exception {
        try (var connection = server.accept()) {
            var request = new BufferedReader(new InputStreamReader(connection.getInputStream(), UTF_8));
            while (!request.readLine().isEmpty()) {
                // The request head is read to its end before the answer starts.
            }
            var answer = connection.getOutputStream();
            answer.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n01234".getBytes(UTF_8));
            answer.flush();
            released.await(10, TimeUnit.SECONDS);
        }
        return null;
    }

    @Test
    @Timeout(10)
    void download_shouldFail_whenTheServiceDoesNotAnswerWithinTheTimeout() {
        service.stubFor(get("/file").willReturn(ok("content").withFixedDelay(3_000)));

        assertThatThrownBy(() -> download(url("/file"), Map.of(), Duration.ofMillis(500), 100, QUICK_RETRIES))
                .isInstanceOf(HttpCallException.class)
                .hasCauseInstanceOf(HttpTimeoutException.class)
                .hasMessageContaining("Test API did not answer for PT0.5S");
    }

    @Test
    void download_shouldStopAtTheMaximum_whenTheBodyIsLonger() {
        service.stubFor(get("/file").willReturn(ok("0123456789")));

        assertThat(download(url("/file"), Map.of(), TIMEOUT, 4, QUICK_RETRIES)).asString().isEqualTo("0123");
    }

    @Test
    void send_shouldFailWithTheStatus_whenTheServiceRedirects() {
        service.stubFor(get("/file").willReturn(temporaryRedirect("/stored/file")));

        assertThatThrownBy(() -> send(request(url("/file"), TIMEOUT).GET().build(), QUICK_RETRIES))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(302));
    }

    @Test
    void sendReturningAnyStatus_shouldReturnTheRefusalWithItsBody_whenTheStatusIsNotRetryable() {
        service.stubFor(post("/token").willReturn(aResponse().withStatus(401).withBody("{\"error_description\": \"consent missing\"}")));

        var response = sendReturningAnyStatus(request(url("/token"), TIMEOUT).POST(HttpRequest.BodyPublishers.noBody()).build(),
                QUICK_RETRIES);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("{\"error_description\": \"consent missing\"}");
        service.verify(1, postRequestedFor(urlEqualTo("/token")));
    }

    @Test
    void sendReturningAnyStatus_shouldRepeatARetryableStatus_andReturnTheLastAnswer() {
        service.stubFor(get("/items").willReturn(serviceUnavailable().withBody("busy")));

        var response = sendReturningAnyStatus(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES);

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("busy");
        service.verify(3, getRequestedFor(urlEqualTo("/items")));
    }

    @Test
    void sendReturningAnyStatus_shouldReturnTheSuccessfulAnswer_afterARetryableStatus() {
        stubFailuresThenSuccess(1, serviceUnavailable());

        assertThat(sendReturningAnyStatus(request(url("/items"), TIMEOUT).GET().build(), QUICK_RETRIES).body()).isEqualTo("done");
    }

    @Test
    void sendReturningAnyStatus_shouldReturnARedirectWithoutFollowingIt_evenWhenThePolicyFollowsRedirects() {
        service.stubFor(get("/file").willReturn(temporaryRedirect("/stored/file")));

        var response = sendReturningAnyStatus(request(url("/file"), TIMEOUT).GET().build(), QUICK_RETRIES.followingRedirects());

        assertThat(response.statusCode()).isEqualTo(302);
        service.verify(0, getRequestedFor(urlEqualTo("/stored/file")));
    }

    @Test
    void sendReturningAnyStatus_shouldFail_whenNoAnswerArrives() throws IOException {
        var unreachableUrl = "http://localhost:%d/items".formatted(freePort());

        var noRetries = HttpCallPolicy.noRetries("Test API");

        assertThatThrownBy(() -> sendReturningAnyStatus(request(unreachableUrl, TIMEOUT).GET().build(), noRetries))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).isEmpty())
                .hasMessageStartingWith("Test API could not be reached");
    }

    @Test
    void basicAuthorization_shouldEncodeTheUserNameAndSecretWithTheBasicScheme() {
        assertThat(basicAuthorization("user@example.com", "t\u00f6k:en")).isEqualTo("Basic dXNlckBleGFtcGxlLmNvbTp0w7ZrOmVu");
    }

    private void stubFailuresThenSuccess(int failures, ResponseDefinitionBuilder failure) {
        for (int index = 0; index < failures; index++) {
            var state = index == 0 ? STARTED : "failed " + index;
            service.stubFor(get("/items").inScenario(FLAKY).whenScenarioStateIs(state).willReturn(failure)
                    .willSetStateTo("failed " + (index + 1)));
        }
        service.stubFor(get("/items").inScenario(FLAKY).whenScenarioStateIs("failed " + failures).willReturn(ok("done")));
    }

    private String url(String path) {
        return service.baseUrl() + path;
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
