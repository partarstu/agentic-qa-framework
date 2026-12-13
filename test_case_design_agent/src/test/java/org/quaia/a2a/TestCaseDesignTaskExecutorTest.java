// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.mcp.AtlassianMcpTools;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.tools.ActivityTools;
import org.quaia.design.DesignPublisher;
import org.quaia.design.DesignSession;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingCategory;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.dto.ReviewFinding.FindingSeverity;
import org.quaia.generation.StoryContext.StoryReadException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.AC_EXTRACTOR_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.CLASSIFICATION_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DUPLICATE_JUDGE_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.ACCEPTANCE_CRITERIA_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.DUPLICATE_JUDGE_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.GENERATION_PROMPT_PATH;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.REVIEW_PROMPT_PATH;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.TEST_CASE_CREATION_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.TEST_CASE_FIXER_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.TEST_CASE_REVIEW_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.TEST_STEPS_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.DesignPrompts.TEST_SUITE_REVIEW_PROMPT_FILE;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.MAIN_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.STEPS_GENERATOR_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.TEST_CASE_CREATOR_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.TEST_CASE_FIXER_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.TEST_CASE_REVIEW_OPERATION;
import static org.quaia.a2a.TestCaseDesignTaskExecutor.TEST_SUITE_REVIEW_OPERATION;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.plainText;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.LOW;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.MEDIUM;
import static org.quaia.core.utils.PromptUtils.PART_SEPARATOR;

@ExtendWith(MockitoExtension.class)
class TestCaseDesignTaskExecutorTest {
    private static final String MODEL_NAME = "anthropic:claude-haiku-5-5";
    private static final ModelSettings SETTINGS = new ModelSettings(MEDIUM, 4096);
    private static final ModelSettings GENERATION_SETTINGS = new ModelSettings(MEDIUM, 2048);
    private static final ModelSettings REVIEW_SETTINGS = new ModelSettings(MEDIUM, 1024);
    private static final ModelSettings CLASSIFICATION_SETTINGS = new ModelSettings(LOW, 512);
    private static final List<String> REVIEW_OPERATIONS = List.of(TEST_CASE_REVIEW_OPERATION, TEST_SUITE_REVIEW_OPERATION,
            DUPLICATE_JUDGE_OPERATION);
    private static final List<String> GENERATION_OPERATIONS = List.of(AC_EXTRACTOR_OPERATION, STEPS_GENERATOR_OPERATION,
            TEST_CASE_CREATOR_OPERATION, TEST_CASE_FIXER_OPERATION);
    private static final String STORY_KEY = "QA_2-15";
    private static final String TASK_TEXT = "Design test cases for Jira user story QA_2-15";
    private static final String ATTACHMENTS_PATH = "/rest/api/2/issue/QA_2-15?fields=attachment";
    private static final String STORY_PATH = "/rest/api/2/issue/QA_2-15";
    private static final String STORY_DESCRIPTION = "Users log in with their email address.";
    private static final String COMMENT_PATH = "/rest/api/3/issue/QA_2-15/comment";

    @Mock
    private TestCaseDesignAgentConfig config;
    @Mock
    private AgentCard agentCard;
    @Mock
    private BudgetManager budgetManager;
    @Mock
    private GenAiMetrics metrics;
    @Mock
    private ModelFactory modelFactory;
    @Mock
    private ChatModel chatModel;
    @Mock
    private VectorSearch vectorSearch;
    @Mock
    private ZephyrClient testManagement;

    private WireMockServer services;
    private Function<String, ChatModel> generationModels = _ -> chatModel;
    private Function<String, ChatModel> reviewModels = _ -> chatModel;
    private ChatModel mainModel;
    private ChatModel classificationModel;
    private final Map<String, List<ChatRequest>> requests = new ConcurrentHashMap<>();
    private final List<String> activityReports = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        services = new WireMockServer(wireMockConfig().dynamicPort());
        services.start();
        services.stubFor(get(urlEqualTo(ATTACHMENTS_PATH)).willReturn(okJson("{\"fields\":{\"attachment\":[]}}")));
        services.stubFor(get(urlPathEqualTo(STORY_PATH)).withQueryParam("fields", equalTo("summary,description")).willReturn(okJson("""
                {"id": "10015", "key": "QA_2-15", "fields": {"summary": "Login", "description": "%s"}}""".formatted(STORY_DESCRIPTION))));
        services.stubFor(post(urlEqualTo(COMMENT_PATH)).willReturn(okJson("{\"id\": \"10001\"}").withStatus(201)));
        mainModel = chatModel;
        classificationModel = chatModel;
    }

    @AfterEach
    void stopServices() {
        services.stop();
    }

    @Test
    void constructor_shouldBuildEverySubAgentOnItsOwnOperation_withTheSettingsOfItsKind() {
        executor();

        GENERATION_OPERATIONS.forEach(operation -> verify(modelFactory).getModel(operation, MODEL_NAME, GENERATION_SETTINGS));
        REVIEW_OPERATIONS.forEach(operation -> verify(modelFactory).getModel(operation, MODEL_NAME, REVIEW_SETTINGS));
        verify(modelFactory).getModel(CLASSIFICATION_OPERATION, MODEL_NAME, CLASSIFICATION_SETTINGS);
    }

    @Test
    void generatorFor_shouldRunTheGenerationSubAgentsUnderTheirPrompts_andSendBackAResultThatTheSessionRejects() {
        generationModels = operation -> scriptedModel(operation, (_, round, _) -> scriptedCall(operation, round));
        when(config.getFixMinSeverity()).thenReturn(FindingSeverity.MEDIUM);
        var session = new DesignSession(STORY_KEY);
        session.setStoryContent("Story");
        session.setAttachments(new LinkedHashMap<>());
        var generator = executor(new BudgetManager(new AgentConfig())).generatorFor(session);

        assertThat(generator.generate(session)).isEqualTo("""
                Extracted 1 acceptance criteria; generated test cases: DRAFT-1 (AC-1); \
                acceptance criteria without a test case: none.""");
        session.setFindings("DRAFT-1", List.of(new ReviewFinding("DRAFT-1", FindingAction.MODIFY, FindingSeverity.HIGH,
                FindingCategory.EXPECTED_RESULT.name(), "vague", "be precise", null, List.of())));
        assertThat(generator.fix(session)).isEqualTo("Modified test cases: DRAFT-1; added: none; deleted: none; restored: none.");

        assertThat(session.testCases().get("DRAFT-1")).extracting(DesignedTestCase::name, testCase -> testCase.steps().getFirst()
                .stepDescription()).containsExactly("Login fixed", "Log in");
        assertThat(requests.get(TEST_CASE_CREATOR_OPERATION)).hasSize(2);
        assertThat(requests.get(TEST_CASE_FIXER_OPERATION)).hasSize(2);
        assertThat(requests.get(TEST_CASE_CREATOR_OPERATION).getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("returnGeneratedTestCases", "interruptExecution");
        assertThat(requests.get(TEST_CASE_FIXER_OPERATION).getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("returnFixedTestCase", "interruptExecution");
        assertThat(systemPromptOf(requests.get(AC_EXTRACTOR_OPERATION))).isEqualTo(DesignPrompts.acceptanceCriteriaPrompt(config));
        assertThat(systemPromptOf(requests.get(STEPS_GENERATOR_OPERATION))).isEqualTo(DesignPrompts.testStepsPrompt(config));
        assertThat(systemPromptOf(requests.get(TEST_CASE_CREATOR_OPERATION))).isEqualTo(DesignPrompts.testCaseCreationPrompt(config));
        assertThat(systemPromptOf(requests.get(TEST_CASE_FIXER_OPERATION))).isEqualTo(DesignPrompts.testCaseFixerPrompt(config));
    }

    @Test
    void reviewerFor_shouldRunTheReviewSubAgentsUnderTheirPrompts_andSendBackFindingsThatTheSessionRejects() {
        reviewModels = operation -> scriptedModel(operation, (_, round, _) -> scriptedCall(operation, round));
        when(vectorSearch.search(any())).thenReturn(List.of(new ScoredPoint("p-1", 0.9,
                JsonNodeFactory.instance.objectNode().put("testCaseKey", "QA_2-T7").put("text", "Login"))));
        var session = new DesignSession(STORY_KEY);
        session.setStoryContent("Story");
        session.setAttachments(new LinkedHashMap<>());
        session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-1", "Login works", "")));
        session.addDraft(new DesignedTestCase(null, List.of(), "Login", "Logs in", "", null, List.of(), STORY_KEY, List.of("AC-1")));

        var reviewer = executor(new BudgetManager(new AgentConfig())).reviewerFor(session);
        reviewer.reviewChanged(session);
        reviewer.reviewSet(session);
        reviewer.checkDuplicates(session);

        assertThat(session.findings().get("DRAFT-1")).extracting(ReviewFinding::acceptanceCriterionId).containsExactly("AC-1");
        assertThat(session.suiteFindings()).extracting(ReviewFinding::action).containsExactly(FindingAction.ADD_TEST_CASE);
        assertThat(session.duplicateChecks().get("DRAFT-1").overlappingTestCases()).extracting(OverlappingTestCase::testCaseKey)
                .containsExactly("QA_2-T7");
        assertThat(requests.get(TEST_CASE_REVIEW_OPERATION)).hasSize(2);
        assertThat(requests.get(TEST_SUITE_REVIEW_OPERATION)).hasSize(2);
        assertThat(requests.get(DUPLICATE_JUDGE_OPERATION)).hasSize(1);
        assertThat(requests.get(TEST_CASE_REVIEW_OPERATION).getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("returnTestCaseReview", "interruptExecution");
        assertThat(requests.get(TEST_SUITE_REVIEW_OPERATION).getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("returnTestSuiteReview", "interruptExecution");
        assertThat(systemPromptOf(requests.get(TEST_CASE_REVIEW_OPERATION))).isEqualTo(DesignPrompts.testCaseReviewPrompt(config, Map.of()));
        assertThat(systemPromptOf(requests.get(TEST_SUITE_REVIEW_OPERATION))).isEqualTo(DesignPrompts.testSuiteReviewPrompt(config, Map.of()));
        assertThat(systemPromptOf(requests.get(DUPLICATE_JUDGE_OPERATION))).isEqualTo(DesignPrompts.duplicateJudgePrompt(config));
    }

    @Test
    void reviewerFor_shouldAskTheIndividualReviewAgain_whenAFindingHasACategoryOutsideTheList() {
        reviewModels = operation -> scriptedModel(operation, (_, round, _) -> toolCall("returnTestCaseReview", Map.of("review",
                Map.of("findings", List.of(findingOfCategory(round == 0 ? "imprecise wording" : "TEST_DATA"))))));
        var session = new DesignSession(STORY_KEY);
        session.setStoryContent("Story");
        session.setAttachments(new LinkedHashMap<>());
        session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-1", "Login works", "")));
        session.addDraft(new DesignedTestCase(null, List.of(), "Login", "Logs in", "", null, List.of(), STORY_KEY, List.of("AC-1")));

        executor(new BudgetManager(new AgentConfig())).reviewerFor(session).reviewChanged(session);

        assertThat(requests.get(TEST_CASE_REVIEW_OPERATION)).as("the refused answer and the accepted one").hasSize(2);
        assertThat(session.findings().get("DRAFT-1")).extracting(ReviewFinding::category).containsExactly("TEST_DATA");
    }

    @Test
    void run_shouldDesignTheStoryEndToEnd_andCountEveryModelCallAgainstTheDesignUnderItsOperation() {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("reviewTestCases"), step("fixTestCases"),
                step("reviewTestCases"), step("publishTestCases"), step("returnDesignResult")));
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        var result = runWithoutAnMcpServer(executor, designRequest());
        var usage = taskBudget.releaseTask("task-1");

        assertThat(result).isEqualTo(new TestCaseDesignResult(null, List.of("QA_2-T1"), 2, DesignStopReason.CONVERGED, List.of()));
        services.verify(1, getRequestedFor(urlPathEqualTo(STORY_PATH)).withQueryParam("fields", equalTo("summary,description")));
        assertThat(userTextOf(requests.get(AC_EXTRACTOR_OPERATION).getFirst())).contains("Login", STORY_DESCRIPTION);
        var mainRequests = requests.get(MAIN_OPERATION);
        assertThat(systemPromptOf(mainRequests)).startsWith(DesignPrompts.designPrompt(config, STORY_KEY));
        assertThat(mainRequests.getFirst().toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder(
                "generateTestCases", "reviewTestCases", "fixTestCases", "publishTestCases", "returnDesignResult", "reportActivity");
        assertThat(userTextOf(mainRequests.getFirst())).contains("Test case design request", TASK_TEXT);
        assertThat(toolResultsOf(mainRequests.getLast())).containsExactly(
                "Extracted 1 acceptance criteria; generated test cases: DRAFT-1 (AC-1); acceptance criteria without a test case: none.",
                "Review iteration 1: 1 blocking finding(s); fix next.",
                "Modified test cases: DRAFT-1; added: none; deleted: none; restored: none.",
                "Finished (converged); publish next.", "Published 1 test case(s).");
        verify(testManagement).createTestCase(any(NewTestCase.class), eq("QA_2"));
        verify(testManagement).linkStory("QA_2-T1", 10015L);
        verify(testManagement).addLabels("QA_2-T1", List.of("ui", "automated"));
        verify(testManagement).addReviewComment(eq("QA_2-T1"), anyString());
        verify(testManagement).changeStatus("QA_2", "QA_2-T1", "Review Complete");
        services.verify(0, postRequestedFor(urlEqualTo(COMMENT_PATH)));
        var classificationRequests = requests.get(CLASSIFICATION_OPERATION);
        assertThat(systemPromptOf(classificationRequests)).startsWith(DesignPrompts.classificationPrompt(config))
                .contains(ActivityTools.SYSTEM_PROMPT_INSTRUCTION);
        assertThat(userTextOf(classificationRequests.getFirst())).startsWith("## Test cases\n[{").contains("\"key\":\"QA_2-T1\"");
        assertThat(classificationRequests.getFirst().toolSpecifications()).extracting(ToolSpecification::name)
                .contains("addLabels", "reportActivity", "endExecutionAndGetFinalResult");
        assertThat(activityReports).containsExactly("Labelling QA_2-T1");
        assertThat(usage.stream().collect(toMap(TokenUsageRecord::operationName, TokenUsageRecord::requests))).isEqualTo(Map.of(
                MAIN_OPERATION, 6, CLASSIFICATION_OPERATION, 3, AC_EXTRACTOR_OPERATION, 1, STEPS_GENERATOR_OPERATION, 1,
                TEST_CASE_CREATOR_OPERATION, 1, TEST_CASE_FIXER_OPERATION, 1, TEST_CASE_REVIEW_OPERATION, 2,
                TEST_SUITE_REVIEW_OPERATION, 2));
    }

    @Test
    void run_shouldFinish_whenTheResultsOfTheDesignAndItsSubAgentsTakeItsRequestedToolCallsBeyondTheLimit() {
        var limitedConfig = withEnvironment(Map.of("AGENT_TOOL_CALLS_LIMIT_PER_TASK", "8"));
        var taskBudget = new BudgetManager(limitedConfig);
        try {
            scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("reviewTestCases"), step("fixTestCases"),
                    step("reviewTestCases"), step("publishTestCases"), step("returnDesignResult")));
            var executor = executor(taskBudget);
            taskBudget.beginTask("task-1");

            var result = runWithoutAnMcpServer(executor, designRequest());
            var usage = taskBudget.releaseTask("task-1");

            assertThat(result).isEqualTo(new TestCaseDesignResult(null, List.of("QA_2-T1"), 2, DesignStopReason.CONVERGED, List.of()));
            assertThat(usage.stream().mapToInt(TokenUsageRecord::toolCalls).sum()).isEqualTo(17);
        } finally {
            new BudgetManager(new AgentConfig());
        }
    }

    @Test
    void run_shouldRunTheToolCallsOfOneResponseOneAtATime_soThatTheSecondFindsItsStepDone() {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("reviewTestCases").batchedWith(step("reviewTestCases")),
                step("reviewTestCases"), step("fixTestCases"), step("reviewTestCases"),
                step("publishTestCases").batchedWith(step("publishTestCases")), step("publishTestCases"), step("returnDesignResult")));
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        var result = runWithoutAnMcpServer(executor, designRequest());

        assertThat(result.iterations()).isEqualTo(2);
        assertThat(toolResultsOf(requests.get(MAIN_OPERATION).getLast())).contains("The test cases are already reviewed; fix them next.",
                "The test cases are already published; return the final result next.");
        assertThat(requests.get(TEST_CASE_REVIEW_OPERATION)).hasSize(2);
        verify(testManagement).createTestCase(any(NewTestCase.class), anyString());
    }

    @Test
    void run_shouldSendACallOfTheInterruptionToolBackToTheModel_andGoOnToPublish() {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), toolCall("interruptExecution", Map.of("reason", "Good enough.")),
                step("reviewTestCases"), step("fixTestCases"), step("reviewTestCases"), step("publishTestCases"),
                step("returnDesignResult")));
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        var result = runWithoutAnMcpServer(executor, designRequest());

        assertThat(result.testCaseKeys()).containsExactly("QA_2-T1");
        assertThat(toolResultsOf(requests.get(MAIN_OPERATION).getLast()))
                .contains("There is no tool named 'interruptExecution'; call one of the tools you have.");
        services.verify(0, postRequestedFor(urlEqualTo(COMMENT_PATH)));
    }

    @Test
    void run_shouldFailWithTheReadsReason_beforeAnyModelRequest_withoutAComment_whenJiraDoesNotShowTheStory() {
        services.stubFor(get(urlPathEqualTo(STORY_PATH)).atPriority(1).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json").withBody("{\"errorMessages\": [\"Issue does not exist.\"]}")));
        var executor = executor(new BudgetManager(new AgentConfig()));

        assertThatThrownBy(() -> runWithoutAnMcpServer(executor, designRequest()))
                .isInstanceOf(StoryReadException.class)
                .hasMessage("the user story could not be read: 404 {\"errorMessages\": [\"Issue does not exist.\"]}");
        assertThat(requests).isEmpty();
        services.verify(0, postRequestedFor(urlEqualTo(COMMENT_PATH)));
        verify(testManagement, never()).hasProject(anyString());
    }

    @Test
    void run_shouldFailBeforeAnyModelRequest_andCommentOnce_whenTheTestManagementSystemHasNoProjectOfTheStory() {
        when(testManagement.hasProject("QA_2")).thenReturn(false);
        var executor = executor(new BudgetManager(new AgentConfig()));

        assertThatThrownBy(() -> runWithoutAnMcpServer(executor, designRequest()))
                .hasMessage("The test management system has no project QA_2.");
        assertThat(requests).isEmpty();
        assertThat(postedComments()).singleElement().asString().contains("QuAIA test case design failed (",
                "Reason: The test management system has no project QA_2.", "Saved: none",
                "Next step: Needs a fix before sending the story again.");
        verify(testManagement, never()).createTestCase(any(), anyString());
    }

    @Test
    void run_shouldNameTheSavedTestCasesInTheReason_whenTheDesignFailsAfterTheFirstSave() {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("reviewTestCases"), step("fixTestCases"),
                step("reviewTestCases"), step("publishTestCases"), step("returnDesignResult")));
        classificationModel = recordedModel(CLASSIFICATION_OPERATION, taskBudget, (_, _, _) -> {
            throw new IllegalStateException("classification model unavailable");
        });
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        assertThatThrownBy(() -> runWithoutAnMcpServer(executor, designRequest()))
                .hasMessageContaining("classification model unavailable")
                .hasMessageEndingWith(" Test cases saved so far: QA_2-T1 (incomplete).");
        assertThat(postedComments()).singleElement().asString().contains("Saved: QA_2-T1 (incomplete)",
                "QA_2-T1: labels, review comment, status");
    }

    @Test
    void run_shouldEndTheReasonWithTheCommentsError_afterThreeAttempts_whenJiraIsUnavailableForTheComment() {
        services.stubFor(post(urlEqualTo(COMMENT_PATH)).atPriority(1).willReturn(aResponse().withStatus(503)));
        when(testManagement.hasProject("QA_2")).thenReturn(false);
        var executor = executor(new BudgetManager(new AgentConfig()));

        assertThatThrownBy(() -> runWithoutAnMcpServer(executor, designRequest())).hasMessage(
                "The test management system has no project QA_2.; the failure comment could not be posted: Jira API answered with "
                        + "status 503");
        services.verify(3, postRequestedFor(urlEqualTo(COMMENT_PATH)));
    }

    static Stream<ScriptedToolCall> classificationAnswersWithoutAResult() {
        return Stream.of(plainText("Classified."), toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("testCases",
                List.of(Map.of("issueKey", "QA_2-T1", "testType", "UNKNOWN_TYPE"))))));
    }

    @ParameterizedTest
    @MethodSource("classificationAnswersWithoutAResult")
    void run_shouldPublishTheReviewsOnce_whenTheClassificationModelNeverReturnsClassifiedTestCases(ScriptedToolCall answer) {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("reviewTestCases"), step("fixTestCases"),
                step("reviewTestCases"), step("publishTestCases"), step("returnDesignResult")));
        classificationModel = recordedModel(CLASSIFICATION_OPERATION, taskBudget, (_, _, _) -> answer);
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        var result = runWithoutAnMcpServer(executor, designRequest());

        assertThat(result).isEqualTo(new TestCaseDesignResult(null, List.of("QA_2-T1"), 2, DesignStopReason.CONVERGED, List.of()));
        assertThat(requests.get(CLASSIFICATION_OPERATION)).hasSizeGreaterThan(1);
        verify(testManagement, never()).addLabels(anyString(), anyList());
        verify(testManagement).addReviewComment(eq("QA_2-T1"), anyString());
        verify(testManagement).changeStatus("QA_2", "QA_2-T1", "Review Complete");
    }

    @Test
    void run_shouldFailAndWriteNothing_whenAStepFailsBeforeThePublish() {
        var taskBudget = new BudgetManager(new AgentConfig());
        scriptTheDesign(taskBudget, List.of(step("generateTestCases"), step("returnDesignResult")));
        generationModels = operation -> scriptedModel(operation, (_, _, _) -> {
            throw new IllegalStateException("model unavailable");
        });
        var executor = executor(taskBudget);
        taskBudget.beginTask("task-1");

        assertThatThrownBy(() -> runWithoutAnMcpServer(executor, designRequest())).hasMessageContaining("model unavailable");

        verify(testManagement, never()).createTestCase(any(), anyString());
        verify(testManagement, never()).addLabels(anyString(), anyList());
        assertThat(postedComments()).singleElement().asString().contains("Reason: ", "model unavailable", "Saved: none",
                "Next step: Needs a fix before sending the story again.").doesNotContain("Not done:");
    }

    private List<String> postedComments() {
        return services.findAll(postRequestedFor(urlEqualTo(COMMENT_PATH))).stream().map(request -> request.getBodyAsString()).toList();
    }

    static Stream<Arguments> requestsWithoutTheStoryKeyAlone() {
        return Stream.of(
                Arguments.of(List.of(), "The message must carry exactly one data part with the story key of the design, but carries 0"),
                Arguments.of(List.of(Map.of("storyKey", STORY_KEY, "stopReason", "converged")),
                        "The data part does not hold a story key of the design"));
    }

    @ParameterizedTest
    @MethodSource("requestsWithoutTheStoryKeyAlone")
    void run_shouldFailBeforeAnyStep_whenTheRequestCarriesNoStoryKeyOrDesignState(List<Object> data, String message) {
        var executor = executor();

        try (var mcpTools = mockConstruction(AtlassianMcpTools.class)) {
            assertThatThrownBy(() -> executor.run(new TaskRequest("task-1", TASK_TEXT, List.of(), List.of(), data)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message);
            assertThat(mcpTools.constructed()).isEmpty();
        }
        verify(testManagement, never()).createTestCase(any(), anyString());
    }

    private static ScriptedToolCall step(String toolName) {
        return toolCall(toolName, Map.of());
    }

    private static TaskRequest designRequest() {
        return new TaskRequest("task-1", TASK_TEXT, List.of(), List.of(), List.of(Map.of("storyKey", STORY_KEY)));
    }

    /**
     * Scripts a design whose story has one acceptance criterion and one test case, whose first review finds one blocking finding and
     * whose second finds none, and whose saved test case is classified as a UI test that can be automated.
     */
    private void scriptTheDesign(BudgetManager taskBudget, List<ScriptedToolCall> mainCalls) {
        mainModel = recordedModel(MAIN_OPERATION, taskBudget, (_, round, _) -> mainCalls.get(Math.min(round, mainCalls.size() - 1)));
        var testCaseReviews = new AtomicInteger();
        generationModels = operation -> recordedModel(operation, taskBudget, (_, _, _) -> designCall(operation, testCaseReviews));
        reviewModels = operation -> recordedModel(operation, taskBudget, (_, _, _) -> designCall(operation, testCaseReviews));
        classificationModel = recordedModel(CLASSIFICATION_OPERATION, taskBudget, (_, round, _) -> switch (round) {
            case 0 -> toolCall("reportActivity", Map.of("description", "Labelling QA_2-T1"));
            case 1 -> toolCall("addLabels", Map.of("testCaseKey", "QA_2-T1", "labels", List.of("ui", "automated")));
            default -> toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("testCases", List.of(classifiedTestCase()))));
        });
        lenient().when(config.getMaxIterations()).thenReturn(4);
        lenient().when(config.getFixMinSeverity()).thenReturn(FindingSeverity.MEDIUM);
        when(config.getAgentPromptVersion()).thenReturn("v1.0.0");
        lenient().when(testManagement.hasProject("QA_2")).thenReturn(true);
        lenient().when(testManagement.createTestCase(any(), anyString())).thenReturn(Optional.of("QA_2-T1"));
        lenient().when(testManagement.reviewCommentParts(anyString()))
                .thenAnswer(invocation -> List.of(invocation.getArgument(0, String.class)));
    }

    private static Map<String, Object> classifiedTestCase() {
        return Map.of("issueKey", "QA_2-T1", "name", "Login", "testType", "UI", "automationCapability", "AUTOMATED", "labels",
                List.of("ui", "automated"), "toolUseComment", "Labelled once");
    }

    private static ScriptedToolCall designCall(String operation, AtomicInteger testCaseReviews) {
        return switch (operation) {
            case AC_EXTRACTOR_OPERATION -> toolCall("endExecutionAndGetFinalResult", Map.of("result",
                    Map.of("items", List.of(Map.of("id", "AC-1", "text", "Login works", "additionalInfo", "")))));
            case STEPS_GENERATOR_OPERATION -> toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("sequences",
                    List.of(Map.of("acceptanceCriterionId", "AC-1", "steps", List.of(step()))))));
            case TEST_CASE_CREATOR_OPERATION -> toolCall("returnGeneratedTestCases",
                    Map.of("result", Map.of("testCases", List.of(testCase("Login", "AC-1")))));
            case TEST_CASE_FIXER_OPERATION -> toolCall("returnFixedTestCase", Map.of("testCase", testCase("Login fixed", "AC-1")));
            case TEST_CASE_REVIEW_OPERATION -> toolCall("returnTestCaseReview", Map.of("review", Map.of("findings",
                    testCaseReviews.getAndIncrement() == 0 ? List.of(finding("DRAFT-1", "MODIFY", "AC-1")) : List.of())));
            case TEST_SUITE_REVIEW_OPERATION -> toolCall("returnTestSuiteReview", Map.of("review", Map.of("findings", List.of())));
            default -> throw new IllegalArgumentException(operation);
        };
    }

    // The design reads its story over Jira REST, so no task may open a session with the MCP server.
    private TestCaseDesignResult runWithoutAnMcpServer(TestCaseDesignTaskExecutor executor, TaskRequest request) {
        try (var mcpTools = mockConstruction(AtlassianMcpTools.class)) {
            var result = ActivityTools.callReportingTo(activityReports::add, () -> executor.run(request));
            assertThat(mcpTools.constructed()).isEmpty();
            return result;
        }
    }

    private FakeChatModel scriptedModel(String operation, Script script) {
        return new FakeChatModel(script, List.of(recorder(operation)));
    }

    private FakeChatModel recordedModel(String operation, BudgetManager taskBudget, Script script) {
        return new FakeChatModel(script, List.of(recorder(operation),
                new ChatModelEventListener(taskBudget, mock(GenAiMetrics.class), operation, "scripted", MODEL_NAME, null)));
    }

    private ChatModelListener recorder(String name) {
        return new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.computeIfAbsent(name, _ -> new CopyOnWriteArrayList<>()).add(context.chatRequest());
            }
        };
    }

    // Every result that a result tool checks against the session is wrong in the first round and right in the second.
    private static ScriptedToolCall scriptedCall(String operation, int round) {
        var criterion = round == 0 ? "AC-9" : "AC-1";
        return switch (operation) {
            case AC_EXTRACTOR_OPERATION -> toolCall("endExecutionAndGetFinalResult", Map.of("result",
                    Map.of("items", List.of(Map.of("id", "AC-1", "text", "Login works", "additionalInfo", "")))));
            case STEPS_GENERATOR_OPERATION -> toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("sequences",
                    List.of(Map.of("acceptanceCriterionId", "AC-1", "steps", List.of(step()))))));
            case TEST_CASE_CREATOR_OPERATION -> toolCall("returnGeneratedTestCases",
                    Map.of("result", Map.of("testCases", List.of(testCase("Login", criterion)))));
            case TEST_CASE_FIXER_OPERATION -> toolCall("returnFixedTestCase", Map.of("testCase", testCase("Login fixed", criterion)));
            case TEST_CASE_REVIEW_OPERATION -> toolCall("returnTestCaseReview",
                    Map.of("review", Map.of("findings", List.of(finding("DRAFT-1", "MODIFY", criterion)))));
            case TEST_SUITE_REVIEW_OPERATION -> toolCall("returnTestSuiteReview", Map.of("review", Map.of("findings",
                    List.of(round == 0 ? finding("DRAFT-1", "ADD_TEST_CASE", "AC-1") : finding(null, "ADD_TEST_CASE", "AC-1")))));
            case DUPLICATE_JUDGE_OPERATION -> toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("overlappingTestCases",
                    List.of(Map.of("testCaseKey", "QA_2-T7", "overlapExplanation", "Both log in", "fullyCovers", true)))));
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static Map<String, Object> testCase(String name, String criterion) {
        return Map.of("labels", List.of(), "name", name, "summary", "Logs in", "comment", "", "steps", List.of(step()),
                "acceptanceCriteriaIds", List.of(criterion));
    }

    private static Map<String, Object> finding(String owner, String action, String criterion) {
        var finding = new HashMap<String, Object>(Map.of("action", action, "severity", "HIGH", "category", "COVERAGE_GAP", "description",
                "A problem", "suggestedFix", "A fix", "acceptanceCriterionId", criterion, "relatedTestCaseIds", List.of()));
        if (owner != null) {
            finding.put("ownerTestCaseId", owner);
        }
        return finding;
    }

    private static Map<String, Object> findingOfCategory(String category) {
        var finding = new HashMap<>(finding("DRAFT-1", "MODIFY", "AC-1"));
        finding.put("category", category);
        return finding;
    }

    private static Map<String, Object> step() {
        return Map.of("stepDescription", "Log in", "testData", List.of(), "expectedResults", "Logged in");
    }

    private static String systemPromptOf(List<ChatRequest> requests) {
        return ((SystemMessage) requests.getFirst().messages().getFirst()).text();
    }

    private static String userTextOf(ChatRequest request) {
        return request.messages().stream().filter(UserMessage.class::isInstance).map(UserMessage.class::cast).findFirst().orElseThrow()
                .contents().stream().filter(TextContent.class::isInstance).map(content -> ((TextContent) content).text())
                .collect(joining("\n"));
    }

    private static List<String> toolResultsOf(ChatRequest request) {
        return request.messages().stream().filter(ToolExecutionResultMessage.class::isInstance).map(ToolExecutionResultMessage.class::cast)
                .map(ToolExecutionResultMessage::text).toList();
    }

    private TestCaseDesignTaskExecutor executor() {
        return executor(budgetManager);
    }

    private TestCaseDesignTaskExecutor executor(BudgetManager taskBudgetManager) {
        when(agentCard.name()).thenReturn("Test Case Design Agent");
        when(config.getAgentVersion()).thenReturn("1.6.1");
        when(config.getModelName()).thenReturn(MODEL_NAME);
        when(config.getAgentModelSettings()).thenReturn(SETTINGS);
        when(config.getMaxConcurrentTasks()).thenReturn(1);
        when(config.atlassianMcp()).thenReturn(new AtlassianMcpSettings("http://jira-mcp:9000/mcp", null, null));
        when(config.telemetry()).thenReturn(new TelemetrySettings(null, null, new ModelPricing(Map.of())));
        when(config.getToolRetryPolicy()).thenReturn(new RetryPolicy(3, 0, 0));
        lenient().when(config.qdrant()).thenReturn(new QdrantSettings(null, Optional.empty(), null, null, null, null, null, "test_cases",
                0));
        lenient().when(config.getTestCaseDuplicateMaxCandidates()).thenReturn(5);
        lenient().when(config.getTestCaseDuplicateMinScore()).thenReturn(0.85);
        lenient().when(config.documentConversion())
                .thenReturn(new DocumentConversionSettings(Optional.empty(), Duration.ofSeconds(5), 0, 50));
        lenient().when(config.jira()).thenReturn(new JiraSettings(Optional.of(services.baseUrl()),
                Optional.of("user"),
                Optional.of("token"),
                "_SKIP",
                0,
                null,
                List.of()));
        when(modelFactory.getModel(MAIN_OPERATION, MODEL_NAME, SETTINGS)).thenAnswer(_ -> new GenAiModel(mainModel));
        when(config.getGenerationModelSettings()).thenReturn(GENERATION_SETTINGS);
        when(config.getGenerationPromptVersion()).thenReturn("v1.0.0");
        when(modelFactory.getModel(any(), eq(MODEL_NAME), eq(GENERATION_SETTINGS)))
                .thenAnswer(invocation -> new GenAiModel(generationModels.apply(invocation.getArgument(0))));
        when(config.getReviewModelSettings()).thenReturn(REVIEW_SETTINGS);
        when(config.getReviewPromptVersion()).thenReturn("v1.0.0");
        when(modelFactory.getModel(any(), eq(MODEL_NAME), eq(REVIEW_SETTINGS)))
                .thenAnswer(invocation -> new GenAiModel(reviewModels.apply(invocation.getArgument(0))));
        when(config.getClassificationModelSettings()).thenReturn(CLASSIFICATION_SETTINGS);
        when(config.getClassificationPromptVersion()).thenReturn("v1.0.0");
        when(modelFactory.getModel(CLASSIFICATION_OPERATION, MODEL_NAME, CLASSIFICATION_SETTINGS))
                .thenAnswer(_ -> new GenAiModel(classificationModel));
        return new TestCaseDesignTaskExecutor(config, agentCard, taskBudgetManager, metrics, modelFactory, () -> vectorSearch,
                () -> testManagement, new DesignPublisher(() -> testManagement),
                new JiraRestClient(config.jira(), new DocumentConversionClient(config)), List.of());
    }

    @Nested
    class DesignPromptsTests {
        private static final String VERSION = "v1.0.0";
        private static final String QUALITY_CRITERIA = "# Test Step Quality Criteria";
        private static final String SEVERITY_CLASSIFIER = "# Findings and Severity";
        private static final String SEVERITY_CLASSIFIER_FILE = "severity_classifier.md";
        private static final String FORCED_HIGH_FINDING =
                "- In every review, report at least one finding of high severity which modifies the test case";
        // The prompt overrides that the stack mounts for the agent, relative to the module directory the tests run in.
        private static final Path STACK_PROMPT_OVERRIDES = Path.of("src", "test", "resources", "prompt_overrides");
        // The review version the agent's configuration selects, which the overrides of the integration stack replace.
        private static final String STACK_REVIEW_VERSION = "v1.0.0";

        @Mock
        private TestCaseDesignAgentConfig config;
        @TempDir
        private Path overridesDir;

        @BeforeEach
        void setUp() {
            lenient().when(config.getGenerationPromptVersion()).thenReturn(VERSION);
            lenient().when(config.getReviewPromptVersion()).thenReturn(VERSION);
            lenient().when(config.getPromptOverridesDir()).thenReturn(Optional.empty());
        }

        static Stream<Arguments> generationPrompts() {
            return Stream.of(
                    Arguments.of(ACCEPTANCE_CRITERIA_PROMPT_FILE, prompt(DesignPrompts::acceptanceCriteriaPrompt),
                            "return the acceptance criteria of this Jira issue", false),
                    Arguments.of(TEST_STEPS_PROMPT_FILE, prompt(DesignPrompts::testStepsPrompt), "exactly one sequence of test steps",
                            true),
                    Arguments.of(TEST_CASE_CREATION_PROMPT_FILE, prompt(DesignPrompts::testCaseCreationPrompt),
                            "generate exactly one test case for each", false),
                    Arguments.of(TEST_CASE_FIXER_PROMPT_FILE, prompt(DesignPrompts::testCaseFixerPrompt), "Resolve every provided finding",
                            true));
        }

        @Test
        void generationPrompts_shouldTestOnlyWhatTheCriterionStates_inTheCurrentVersion() {
            when(config.getGenerationPromptVersion()).thenReturn(VERSION);

            assertThat(DesignPrompts.testStepsPrompt(config)).contains("and one test step with the nearest value outside the limit only "
                            + "when the Jira issue, the additional information of the item or an attachment states what happens beyond the "
                            + "limit",
                    "A message quoted from the Jira issue or an attachment states no behaviour of its own",
                    "unless the scenario of this sequence can't be executed without that step and the step can't be a precondition",
                    "a value outside a limit is tested only when");
            assertThat(DesignPrompts.testCaseCreationPrompt(config)).contains("Keep it in both only when the scenario of the other test "
                    + "case can't be executed without that step and the step can't be a precondition.");
        }

        @Test
        void reviewPrompts_shouldFindStepsBeyondTheCriterionAndRepeatedSteps() {
            when(config.getReviewPromptVersion()).thenReturn(VERSION);

            assertThat(DesignPrompts.testCaseReviewPrompt(config, Map.of())).contains("Check that the test case verifies nothing else",
                    "a quoted message states no behaviour of its own", "as a finding whose action modifies the test case by removing the step, "
                            + "never as a finding whose action removes duplicate steps",
                    "a value outside a limit is tested only when");
            assertThat(DesignPrompts.testSuiteReviewPrompt(config, Map.of())).contains("A test step which repeats a step of another test case is a "
                    + "duplication too, unless the scenario of its own test case can't be executed without it and it can't be a "
                    + "precondition");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("generationPrompts")
        void generationPrompt_shouldHoldItsInstructions_withTheQualityCriteriaIncludedWhereTheyApply(
                String fileName, Function<TestCaseDesignAgentConfig, String> prompt, String instruction, boolean withQualityCriteria) {
            var text = prompt.apply(config);

            assertThat(text).contains(instruction, "as the final result").doesNotContain("{{", "specified format")
                    .doesNotContainPattern("\\binterrupt\\b");
            if (withQualityCriteria) {
                assertThat(text).contains(QUALITY_CRITERIA, "Test data is based on boundary value analysis");
            } else {
                assertThat(text).doesNotContain(QUALITY_CRITERIA);
            }
        }

        static Stream<Arguments> reviewPrompts() {
            return Stream.of(
                    Arguments.of(TEST_CASE_REVIEW_PROMPT_FILE, prompt(config -> DesignPrompts.testCaseReviewPrompt(config, Map.of())),
                            List.of("Return the findings of the test case under review as the final result", "verify the fix instead",
                                    QUALITY_CRITERIA, SEVERITY_CLASSIFIER,
                                    "return the final result with a comment about the missing information.")),
                    Arguments.of(TEST_SUITE_REVIEW_PROMPT_FILE, prompt(config -> DesignPrompts.testSuiteReviewPrompt(config, Map.of())),
                            List.of("Return all findings as the final result", "never delete every test case", SEVERITY_CLASSIFIER)),
                    Arguments.of(DUPLICATE_JUDGE_PROMPT_FILE, prompt(DesignPrompts::duplicateJudgePrompt),
                            List.of("whether it fully covers the test case under review", "Never invent a key",
                                    "describe the missing information in the final result.")));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("reviewPrompts")
        void reviewPrompt_shouldHoldItsInstructions_withItsFragmentsIncluded(String fileName,
                                                                             Function<TestCaseDesignAgentConfig, String> prompt,
                                                                             List<String> instructions) {
            var text = prompt.apply(config);

            assertThat(text).contains(instructions).doesNotContain("{{", "{severity", "suggested_fix", "your comments")
                    .doesNotContainPattern("\\binterrupt\\b");
        }

        @Test
        void reviewPrompts_shouldGiveTheSeverityRulesOnlyToTheReviews() {
            assertThat(DesignPrompts.testSuiteReviewPrompt(config, Map.of())).doesNotContain(QUALITY_CRITERIA);
            assertThat(DesignPrompts.duplicateJudgePrompt(config)).doesNotContain(SEVERITY_CLASSIFIER, QUALITY_CRITERIA);
        }

        @Test
        void reviewPrompt_shouldBeTakenFromTheOverridesDirectory_withTheConfiguredVersion() throws IOException {
            when(config.getReviewPromptVersion()).thenReturn("v9.9.9");
            when(config.getPromptOverridesDir()).thenReturn(Optional.of(overridesDir));
            var file = overridesDir.resolve(REVIEW_PROMPT_PATH).resolve("v9.9.9").resolve(TEST_SUITE_REVIEW_PROMPT_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "Review the set.\n{{> test_case_review/v1.0.0/severity_classifier.md}}", UTF_8);

            var prompt = DesignPrompts.testSuiteReviewPrompt(config, Map.of());

            assertThat(prompt).startsWith("Review the set.").contains(SEVERITY_CLASSIFIER);
        }

        @Test
        void stackOverride_shouldDifferFromTheBundledSeverityRulesOnlyInTheForcedHighFinding() throws IOException {
            var bundled = bundledPrompt("%s/%s/%s".formatted(REVIEW_PROMPT_PATH, STACK_REVIEW_VERSION, SEVERITY_CLASSIFIER_FILE)).lines()
                    .toList();
            var override = Files.readAllLines(STACK_PROMPT_OVERRIDES.resolve(REVIEW_PROMPT_PATH).resolve(STACK_REVIEW_VERSION)
                    .resolve(SEVERITY_CLASSIFIER_FILE), UTF_8);

            assertThat(override).hasSameSizeAs(bundled);
            var changed = IntStream.range(0, bundled.size()).filter(index -> !bundled.get(index).equals(override.get(index))).boxed()
                    .toList();
            assertThat(changed).singleElement().satisfies(index -> {
                assertThat(bundled.get(index)).startsWith("- Report only findings with a concrete consequence");
                assertThat(override.get(index)).startsWith(FORCED_HIGH_FINDING);
            });
        }

        @Test
        void reviewPrompts_shouldForceAHighFindingPerTestCase_withTheStackOverrides() {
            when(config.getReviewPromptVersion()).thenReturn(STACK_REVIEW_VERSION);
            when(config.getPromptOverridesDir()).thenReturn(Optional.of(STACK_PROMPT_OVERRIDES));

            assertThat(List.of(DesignPrompts.testCaseReviewPrompt(config, Map.of()), DesignPrompts.testSuiteReviewPrompt(config, Map.of())))
                    .allSatisfy(prompt -> assertThat(prompt).contains(FORCED_HIGH_FINDING).doesNotContain("Never manufacture findings"));
        }

        @Test
        void generationPrompt_shouldBeTakenFromTheOverridesDirectory_withTheConfiguredVersion() throws IOException {
            when(config.getGenerationPromptVersion()).thenReturn("v9.9.9");
            when(config.getPromptOverridesDir()).thenReturn(Optional.of(overridesDir));
            var file = overridesDir.resolve(GENERATION_PROMPT_PATH).resolve("v9.9.9").resolve(TEST_CASE_FIXER_PROMPT_FILE);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "Fix it.\n{{> test_case_review/v1.0.0/test_step_quality_criteria.md}}", UTF_8);

            var prompt = DesignPrompts.testCaseFixerPrompt(config);

            assertThat(prompt).startsWith("Fix it.").contains(QUALITY_CRITERIA);
        }

        @Test
        void designPrompt_shouldHoldTheWorkflowThenNameTheStory_withoutFetchingIt() {
            when(config.getAgentPromptVersion()).thenReturn("v1.0.0");

            var prompt = DesignPrompts.designPrompt(config, "PROJ-1");

            assertThat(prompt).contains("one tool call at a time", "1. Generate the test cases", "Publish the test cases",
                            "Never return the final result before all steps are done.",
                            "Leave its comments empty unless something went wrong in a step that still completed.")
                    .doesNotContain("Fetch", "aborts the design", "prevented you from completing a step")
                    .doesNotContainPattern("\\binterrupt\\b")
                    .endsWith("%sThe key of the Jira user story of this design is PROJ-1.".formatted(PART_SEPARATOR));
        }

        @Test
        void classificationPrompt_shouldListEveryTestTypeWithItsLabel_andTheAutomationLabels() {
            when(config.getClassificationPromptVersion()).thenReturn(VERSION);

            var prompt = DesignPrompts.classificationPrompt(config);

            var testTypes = String.join(System.lineSeparator(), "- `ui`", "- `api`", "- `security`", "- `performance`", "- `load`",
                    "- `stress`");
            assertThat(prompt).contains(testTypes, "\"semi-automated\"", "Using the corresponding tool", "as the final result",
                    "with a comment about the problem.").doesNotContain("{{").doesNotContainPattern("\\binterrupt\\b");
        }

        private static Function<TestCaseDesignAgentConfig, String> prompt(Function<TestCaseDesignAgentConfig, String> loader) {
            return loader;
        }

        private static String bundledPrompt(String promptPath) throws IOException {
            var resource = "prompt_templates/system/agents/%s".formatted(promptPath);
            try (var prompt = DesignPromptsTests.class.getClassLoader().getResourceAsStream(resource)) {
                assertThat(prompt).as("the bundled prompt %s", promptPath).isNotNull();
                return new String(prompt.readAllBytes(), UTF_8);
            }
        }
    }
}
