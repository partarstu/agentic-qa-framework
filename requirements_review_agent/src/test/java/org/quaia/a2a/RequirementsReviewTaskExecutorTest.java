// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.RequirementsReviewAgentConfig;
import org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts;
import org.quaia.agents.RequirementsReviewAgent.RequirementsReviewFeedback;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.mcp.AtlassianMcpTools;
import org.quaia.core.clients.vector.DocumentRetrieval;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.integration.JiraRestDouble;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.tools.ActivityTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.EMPTY_REQUEST_MESSAGE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.FOCUSED_REVIEW_OPERATION;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.MAIN_OPERATION;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.MERGE_OPERATION;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.FOCUSED_REVIEW_PROMPT_FILE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.FOCUSED_REVIEW_PROMPT_PATH;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.GROUNDING_SUFFIX_FILE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.MERGE_PROMPT_FILE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.MERGE_PROMPT_PATH;
import static org.quaia.core.utils.PromptUtils.PART_SEPARATOR;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.RETRIEVAL_INSTRUCTION_FILE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.REVIEW_PROMPT_FILE;
import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.REVIEW_PROMPT_PATH;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.MEDIUM;

@ExtendWith(MockitoExtension.class)
class RequirementsReviewTaskExecutorTest {
    private static final String AGENT_NAME = "Jira Requirements Reviewer";
    private static final String MODEL_NAME = "anthropic:claude-haiku-5-5";
    private static final ModelSettings SETTINGS = new ModelSettings(MEDIUM, 4096);
    private static final String TASK_TEXT = "Review the Jira user story PROJ-7";
    private static final String ISSUE_CONTENT = "As a user I can log in and log out";
    private static final String RESULT_TOOL = "endExecutionAndGetFinalResult";
    private static final String COMMENT_TITLE = "**Review Feedback from Testing Team**\n";
    private static final String FAILING_FOCUS_AREA = "broken";
    private static final String UNMERGEABLE_FOCUS_AREA = "unmergeable";

    @Mock
    private RequirementsReviewAgentConfig config;
    @Mock
    private AgentCard agentCard;
    // A real budget account, since the focused reviews run in the task's context it binds.
    @Spy
    private BudgetManager budgetManager = new BudgetManager(new AgentConfig());
    @Mock
    private GenAiMetrics metrics;
    @Mock
    private ModelFactory modelFactory;
    @Mock
    private DocumentRetrieval documentRetrieval;

    private final List<ChatRequest> mainModelRequests = new CopyOnWriteArrayList<>();
    private final List<ChatRequest> focusedReviewRequests = new CopyOnWriteArrayList<>();
    private final List<String> mergeInputs = new CopyOnWriteArrayList<>();
    private JiraRestDouble jira;
    private Script mainScript;

    @BeforeEach
    void setUp() {
        jira = new JiraRestDouble();
        jira.describe("PROJ-7", "10007", "Login", ISSUE_CONTENT);
        lenient().when(agentCard.name()).thenReturn(AGENT_NAME);
        lenient().when(config.getModelName()).thenReturn(MODEL_NAME);
        lenient().when(config.getAgentModelSettings()).thenReturn(SETTINGS);
        lenient().when(config.getMaxConcurrentTasks()).thenReturn(1);
        lenient().when(config.getAgentVersion()).thenReturn("1.8.1");
        lenient().when(config.atlassianMcp()).thenReturn(new AtlassianMcpSettings("http://jira-mcp:9000/mcp", null, null));
        lenient().when(config.telemetry()).thenReturn(new TelemetrySettings(null, null, new ModelPricing(Map.of())));
        lenient().when(config.getAgentPromptVersion()).thenReturn("v1.0.0");
        lenient().when(config.getFocusedReviewPromptVersion()).thenReturn("v1.0.0");
        lenient().when(config.getMergePromptVersion()).thenReturn("v1.0.0");
        lenient().when(config.getPromptOverridesDir()).thenReturn(Optional.empty());
        lenient().when(config.getFocusAreaCount()).thenReturn(5);
        lenient().when(config.getToolRetryPolicy()).thenReturn(new RetryPolicy(3, 0, 0));
        lenient().when(config.documentConversion())
                .thenReturn(new DocumentConversionSettings(Optional.empty(), Duration.ofSeconds(5), 0, 50));
        lenient().when(config.jira()).thenReturn(new JiraSettings(Optional.of(jira.baseUrl()),
                Optional.of("reviewer@example.com"),
                Optional.of("token"),
                "_SKIP",
                1_000_000,
                Duration.ofSeconds(5),
                List.of()));
        lenient().when(modelFactory.getModel(MAIN_OPERATION, MODEL_NAME, SETTINGS)).thenReturn(new GenAiModel(
                new FakeChatModel((text, round, results) -> mainScript.nextCall(text, round, results), recorder(mainModelRequests))));
        lenient().when(modelFactory.getModel(FOCUSED_REVIEW_OPERATION, MODEL_NAME, SETTINGS)).thenReturn(new GenAiModel(
                new FakeChatModel(RequirementsReviewTaskExecutorTest::focusedReview, recorder(focusedReviewRequests))));
        lenient().when(modelFactory.getModel(MERGE_OPERATION, MODEL_NAME, SETTINGS)).thenReturn(new GenAiModel(
                new FakeChatModel((text, _, _) -> {
                    mergeInputs.add(text);
                    return text.contains(UNMERGEABLE_FOCUS_AREA) ? null : findings("""
                            {"severity": "MAJOR", "storyPart": "Logout", "problem": "merged finding", "suggestedChange": "Fix it.",
                             "focusAreas": ["login", "logout"]}""");
                })));
    }

    @AfterEach
    void tearDown() {
        jira.close();
    }

    @Test
    void run_shouldReviewEveryFocusAreaMergeCommentTheReviewAndReturnIt() {
        jira.attach("PROJ-7", "mockup.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        mainScript = review(List.of("login", "logout"));

        RequirementsReviewFeedback result;
        try (var mcpTools = mockingTheJiraTools()) {
            result = executor().run(new TaskRequest("task-1", TASK_TEXT, List.of(), List.of()));
            verify(mcpTools.constructed().getFirst()).close();
        }

        assertThat(result.suggestedImprovements()).isEqualTo(COMMENT_TITLE + "\nReviewed focus areas: login, logout\n\n"
                + "**Major** - Logout\nProblem: merged finding\nSuggested change: Fix it.\nFocus areas: login, logout");
        assertThat(jira.comments()).containsExactly(new JiraRestDouble.Comment("PROJ-7", result.suggestedImprovements()));
        assertThat(mergeInputs).singleElement().asString().contains("## Review focused on 'login'", "findings on login",
                "## Review focused on 'logout'", "findings on logout");
        assertThat(focusedReviewRequests).hasSize(2).allSatisfy(request -> {
            var contents = ((UserMessage) request.messages().get(1)).contents();
            assertThat(contents).hasSize(5);
            assertThat(contents.get(3)).isInstanceOf(ImageContent.class);
            assertThat(contents.get(4)).isEqualTo(TextContent.from("=== Attachment 1 of 1: \"mockup.png\" - end ==="));
        });
        assertThat(mergeInputs).hasSize(1);
        verify(budgetManager).allowActivityReports("task-1");
    }

    @Test
    void run_shouldCommentAndReturnTheSurvivingReviewWithTheNote_whenTheModelOfOneFocusedReviewFails() {
        mainScript = review(List.of("login", FAILING_FOCUS_AREA));

        RequirementsReviewFeedback result;
        List<String> agentMessages;
        try (var _ = mockingTheJiraTools()) {
            var executor = executor();
            var request = new TaskRequest("task-1", TASK_TEXT, List.of(), List.of());
            var results = new ArrayList<RequirementsReviewFeedback>();
            agentMessages = loggedMessagesOf(GenericAiAgent.class, () -> results.add(executor.run(request)));
            result = results.getFirst();
        }

        assertThat(result.suggestedImprovements()).contains("Reviewed focus areas: login", "Problem: findings on login")
                .endsWith("\n\nNote: the following focus areas were not reviewed because of an error: broken.");
        assertThat(jira.comments()).containsExactly(new JiraRestDouble.Comment("PROJ-7", result.suggestedImprovements()));
        assertThat(mergeInputs).isEmpty();
        assertThat(agentMessages).contains("Error while reviewing the requirements of a Jira issue within one focus area");
    }

    @Test
    void run_shouldFailTheTaskWithoutAComment_whenTheMergeFails() {
        mainScript = review(List.of("login", UNMERGEABLE_FOCUS_AREA));

        List<String> agentMessages;
        try (var _ = mockingTheJiraTools()) {
            var executor = executor();
            var request = new TaskRequest("task-1", TASK_TEXT, List.of(), List.of());

            agentMessages = loggedMessagesOf(GenericAiAgent.class, () -> assertThatThrownBy(() -> executor.run(request))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("merging the focused reviews of issue PROJ-7"));
        }

        assertThat(agentMessages).contains("Error while merging the focused reviews of a Jira issue");
        assertThat(jira.comments()).isEmpty();
    }

    @Test
    void run_shouldOfferTheAllowListedJiraToolsAndTheReviewToolWithoutRetrieval_whenNoSourceIsEnabled() {
        mainScript = FakeChatModel.ofSequence(_ -> List.of(result("nothing to review")));

        List<String> messages;
        try (var _ = mockingTheJiraTools()) {
            messages = loggedMessagesOf(RequirementsReviewTaskExecutor.class,
                    () -> executor().run(new TaskRequest("task-1", TASK_TEXT, List.of(), List.of())));
        }

        var request = mainModelRequests.getFirst();
        assertThat(request.toolSpecifications()).extracting(ToolSpecification::name).containsExactlyInAnyOrder("reviewIssue",
                "reportActivity", RESULT_TOOL, "interruptExecution", "jira_get_issue");
        assertThat(parametersOf(request, "reviewIssue")).containsOnlyKeys("issueKey", "focusAreas");
        var systemPrompt = ((SystemMessage) request.messages().getFirst()).text();
        assertThat(systemPrompt).contains("identify up to 5 of the most important review focus areas")
                .doesNotContain("Reference Documentation Retrieval")
                .endsWith("\n" + ActivityTools.SYSTEM_PROMPT_INSTRUCTION);
        assertThat(((UserMessage) request.messages().get(1)).singleText()).isEqualTo("## Requirements review request\n" + TASK_TEXT);
        assertThat(messages).contains("Document retrieval is disabled: no source has retrieval enabled. The review proceeds on the issue "
                + "and its attachments only.");
    }

    @Test
    void run_shouldOfferTheReviewToolWithTheRetrievalQueriesAndScope_andTheRetrievalInstruction_whenASourceIsEnabled() {
        when(config.isDocumentRetrievalEnabled()).thenReturn(true);
        mainScript = FakeChatModel.ofSequence(_ -> List.of(result("nothing to review")));

        try (var _ = mockingTheJiraTools()) {
            executor().run(new TaskRequest("task-1", TASK_TEXT, List.of(), List.of()));
        }

        var request = mainModelRequests.getFirst();
        assertThat(parametersOf(request, "reviewIssue")).containsOnlyKeys("issueKey", "focusAreas", "retrievalQueries",
                "spaceKey", "pageId", "documentName", "driveId", "folderPath");
        assertThat(((JsonObjectSchema) request.toolSpecifications().stream().filter(tool -> tool.name().equals("reviewIssue"))
                .findFirst().orElseThrow().parameters()).required())
                .containsExactlyInAnyOrder("issueKey", "focusAreas", "retrievalQueries");
        var parameters = parametersOf(request, "reviewIssue");
        assertThat(parameters.get("retrievalQueries").toString()).contains("written from the context of the issue (its acceptance "
                + "criteria, its description and its additional information)", "never an issue key or a query built around one")
                .doesNotContain("identifier");
        assertThat(parameters.get("documentName").toString()).contains("only for a document the issue explicitly references",
                "whose file name or page title contains this text, ignoring case");
        assertThat(parameters.get("spaceKey").toString()).contains("only for a space the issue explicitly references");
        assertThat(((SystemMessage) request.messages().getFirst()).text()).contains("## Reference Documentation Retrieval");
    }

    @Test
    void constructor_shouldGiveTheMainAgentAndBothSubAgentsTheirOwnUsageOperation_withTheAgentsModelSettings() {
        executor();

        verify(modelFactory).getModel(MAIN_OPERATION, MODEL_NAME, SETTINGS);
        verify(modelFactory).getModel("review_with_attachments", MODEL_NAME, SETTINGS);
        verify(modelFactory).getModel("merge_reviews", MODEL_NAME, SETTINGS);
    }

    @Test
    void run_shouldGiveTheFocusedReviewsTheGroundingInTheDocumentation_whenASourceIsEnabled() {
        when(config.isDocumentRetrievalEnabled()).thenReturn(true);
        when(documentRetrieval.retrieve(any(), any())).thenReturn(List.of());
        mainScript = FakeChatModel.ofSequence(_ -> List.of(new ScriptedToolCall("reviewIssue", """
                {"issueKey": "PROJ-7", "focusAreas": ["login"], "retrievalQueries": ["login flow"]}""")));

        try (var _ = mockingTheJiraTools()) {
            executor().run(new TaskRequest("task-1", TASK_TEXT, List.of(), List.of()));
        }

        assertThat(((SystemMessage) focusedReviewRequests.getFirst().messages().getFirst()).text()).contains("# Review criteria",
                "## Reference Documentation");
    }

    @Test
    void run_shouldFailTheTask_whenTheCommentCannotBePosted() {
        jira.failComments(500);
        mainScript = review(List.of("login"));

        try (var _ = mockingTheJiraTools()) {
            var executor = executor();
            var request = new TaskRequest("task-1", TASK_TEXT, List.of(), List.of());

            assertThatThrownBy(() -> executor.run(request)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("adding the review comment to issue PROJ-7");
        }
    }

    @Test
    void run_shouldFailWithTheReason_whenTheAgentInterruptsItsRun() {
        mainScript = FakeChatModel.ofSequence(_ -> List.of(new ScriptedToolCall("interruptExecution",
                "{\"reason\": \"the task names no issue\"}")));

        try (var _ = mockingTheJiraTools()) {
            var executor = executor();
            var request = new TaskRequest("task-1", TASK_TEXT, List.of(), List.of());

            assertThatThrownBy(() -> executor.run(request)).isInstanceOf(AgentInterruptedException.class)
                    .hasMessageContaining("the task names no issue");
        }
    }

    @Test
    void run_shouldFailBeforeAnyModelCall_whenTheRequestHasNeitherTextNorFiles() {
        var executor = executor();
        var request = new TaskRequest("task-1", " ", List.of(), List.of());

        assertThatThrownBy(() -> executor.run(request)).isInstanceOf(IllegalArgumentException.class).hasMessage(EMPTY_REQUEST_MESSAGE);
        assertThat(mainModelRequests).isEmpty();
    }

    private RequirementsReviewTaskExecutor executor() {
        return new RequirementsReviewTaskExecutor(config, agentCard, budgetManager, metrics, modelFactory, () -> documentRetrieval,
                new JiraRestClient(config.jira(), new DocumentConversionClient(config)));
    }

    @Nested
    class ReviewPromptsTests {
        private static final String VERSION = "v1.0.0";

        @TempDir
        private Path overridesDir;

        @BeforeEach
        void setUp() {
            lenient().when(config.getAgentPromptVersion()).thenReturn(VERSION);
            lenient().when(config.getFocusedReviewPromptVersion()).thenReturn(VERSION);
            lenient().when(config.getMergePromptVersion()).thenReturn(VERSION);
            lenient().when(config.getFocusAreaCount()).thenReturn(3);
            lenient().when(config.getPromptOverridesDir()).thenReturn(Optional.empty());
        }

        @Test
        void reviewPrompt_shouldHoldTheWorkflowWithTheFocusAreaCount_withoutTheRetrievalInstruction_whenRetrievalIsOff() {
            var prompt = ReviewPrompts.reviewPrompt(config);

            assertThat(prompt).contains("identify up to 3 of the most important review focus areas",
                            "using the tool that fetches a Jira issue", "using the tool that reviews a Jira issue",
                            "the tool reads the issue itself, reviews it and posts the review as a comment on the issue",
                            "Call it also when the issue has an empty description, then with one focus area named after its summary",
                            "return immediately the final result with a comment about the error.")
                    .doesNotContain("{{", "Reference Documentation Retrieval", "addJiraComment");
        }

        @Test
        void reviewPrompt_shouldAppendTheRetrievalInstruction_whenRetrievalIsOn() {
            when(config.isDocumentRetrievalEnabled()).thenReturn(true);

            var prompt = ReviewPrompts.reviewPrompt(config);

            assertThat(prompt).contains("identify up to 3 of the most important review focus areas")
                    .contains(PART_SEPARATOR + "## Reference Documentation Retrieval")
                    .contains("Write one to five concise retrieval queries", "leave every other scope field unset")
                    .endsWith("ground your review in it.");
        }

        @Test
        void focusedReviewPrompt_shouldHoldTheCriteriaTheSeverityAndTheOrder_withoutTheGrounding_whenRetrievalIsOff() {
            var prompt = ReviewPrompts.focusedReviewPrompt(config);

            assertThat(prompt).contains("You are provided with a review focus area", "# Review criteria",
                    "4. The requirements do not contradict each other", "major when the finding, left unfixed, leads to wrong, missing "
                            + "or untestable behaviour", "the part of the Jira issue the finding concerns", "the suggested change",
                    "with every major finding before every minor one", "Return an empty list of findings when the focus area meets every "
                            + "criterion.", "return immediately the final result with your findings so far and a comment about the missing "
                            + "information.").doesNotContain("interrupt", "## Reference Documentation", "5. Every provided attachment", "`");
        }

        @Test
        void focusedReviewPrompt_shouldAppendTheGroundingInTheDocumentation_whenRetrievalIsOn() {
            when(config.isDocumentRetrievalEnabled()).thenReturn(true);

            assertThat(ReviewPrompts.focusedReviewPrompt(config)).contains("# Review criteria")
                    .contains(PART_SEPARATOR + "## Reference Documentation", "lists as its reference documentation each retrieved document part");
        }

        @Test
        void reviewPrompt_shouldEndTheWorkWithTheAnswerOfTheReviewTool_inTheCurrentVersion() {
            when(config.getAgentPromptVersion()).thenReturn(VERSION);

            assertThat(ReviewPrompts.reviewPrompt(config))
                    .contains("The answer of the review tool is the final result and ends your work: make it the last tool call")
                    .doesNotContain("Return the feedback");
        }

        @Test
        void reviewPrompt_shouldWriteThePhrasingsFromTheIssuesContextWithoutIssueKeys_andSetAScopeOnlyForWhatTheIssueReferences() {
            when(config.isDocumentRetrievalEnabled()).thenReturn(true);
            when(config.getAgentPromptVersion()).thenReturn(VERSION);

            assertThat(ReviewPrompts.reviewPrompt(config)).doesNotContain("identifier").contains(
                    "Write one to five concise retrieval queries from the context of the issue: its acceptance criteria, its description "
                            + "and its additional information",
                    "so that the documentation is found by its meaning",
                    "Never make a query an issue key or build it around one",
                    "Set a scope only for what the issue explicitly references",
                    "the name of a referenced document as the document name",
                    "An issue that references none of them is reviewed against all documents.");
        }

        @Test
        void focusedReviewPrompt_shouldAskForContradictionsAndMissingRules_citedByTheirExactLabels_whenRetrievalIsOn() {
            when(config.isDocumentRetrievalEnabled()).thenReturn(true);
            when(config.getFocusedReviewPromptVersion()).thenReturn(VERSION);

            assertThat(ReviewPrompts.focusedReviewPrompt(config)).contains(
                    "When the Jira issue states a rule that contradicts a document part, report a finding that names the contradicting "
                            + "statement of the issue and the document part that contradicts it.",
                    "When a document part states a rule for the issue's feature that the issue does not cover, report a finding that "
                            + "names the missing rule and the document part that states it.",
                    "each retrieved document part relevant to that finding, at least one",
                    "List each part by its label exactly as the header gives it after `Reference documentation: `",
                    "never list a part that was not provided or that the finding does not rely on");
        }

        @Test
        void focusedReviewPrompt_shouldRaiseAMajorFindingForEachAttachmentTheIssueDoesNotReferTo_inTheCurrentVersion() {
            when(config.getFocusedReviewPromptVersion()).thenReturn(VERSION);

            assertThat(ReviewPrompts.focusedReviewPrompt(config)).contains("report a major finding for each attachment which the text "
                    + "of the Jira issue refers to neither by its file name nor in any other way", "with the attachment's file name as the "
                    + "part of the Jira issue it concerns");
        }

        @Test
        void mergePrompt_shouldMergeTheSameProblemOnceWithItsFocusAreas_andKeepEverySpecificFinding() {
            assertThat(ReviewPrompts.mergePrompt(config)).contains("You are provided with several reviews of the same Jira issue",
                    "its focus areas list every focus area whose review reported it",
                    "Never drop a finding because the other reviews do not mention it",
                    "with every major finding before every minor one").doesNotContain("`");
        }

        @Test
        void everyPrompt_shouldBeReplaceable_throughTheOverridesDirectory() throws IOException {
            when(config.isDocumentRetrievalEnabled()).thenReturn(true);
            when(config.getPromptOverridesDir()).thenReturn(Optional.of(overridesDir));
            override(REVIEW_PROMPT_PATH, REVIEW_PROMPT_FILE, "Main override for {{FOCUS_AREA_COUNT}} areas");
            override(REVIEW_PROMPT_PATH, RETRIEVAL_INSTRUCTION_FILE, "Retrieval override");
            override(FOCUSED_REVIEW_PROMPT_PATH, FOCUSED_REVIEW_PROMPT_FILE, "Focused override");
            override(FOCUSED_REVIEW_PROMPT_PATH, GROUNDING_SUFFIX_FILE, "Grounding override");
            override(MERGE_PROMPT_PATH, MERGE_PROMPT_FILE, "Merge override");

            assertThat(ReviewPrompts.reviewPrompt(config)).isEqualTo("Main override for 3 areas" + PART_SEPARATOR + "Retrieval override");
            assertThat(ReviewPrompts.focusedReviewPrompt(config)).isEqualTo("Focused override" + PART_SEPARATOR + "Grounding override");
            assertThat(ReviewPrompts.mergePrompt(config)).isEqualTo("Merge override");
        }

        private void override(String agentPath, String fileName, String text) throws IOException {
            var file = overridesDir.resolve(agentPath).resolve(VERSION).resolve(fileName);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
        }
    }

    // The review tool's answer ends the run, so the model is asked once and the task's result is what the tool returned.
    private static Script review(List<String> focusAreas) {
        var focusAreasJson = focusAreas.stream().map("\"%s\""::formatted).toList();
        return FakeChatModel.ofSequence(_ -> List.of(new ScriptedToolCall("reviewIssue", """
                {"issueKey": "PROJ-7", "focusAreas": %s}""".formatted(focusAreasJson))));
    }

    // The model of a focused review fails for the focus area FAILING_FOCUS_AREA, so the review of that area fails.
    private static ScriptedToolCall focusedReview(String text, int round, List<?> results) {
        var focusArea = text.lines().skip(1).findFirst().orElseThrow();
        return focusArea.equals(FAILING_FOCUS_AREA) ? null : findings("""
                {"severity": "MINOR", "storyPart": "Acceptance criteria", "problem": "findings on %s", "suggestedChange": "State it."}"""
                .formatted(focusArea));
    }

    private static ScriptedToolCall findings(String findingJson) {
        return new ScriptedToolCall(RESULT_TOOL, "{\"result\": {\"findings\": [%s]}}".formatted(findingJson));
    }

    private static ScriptedToolCall result(String improvements) {
        return new ScriptedToolCall(RESULT_TOOL, "{\"result\": {\"suggestedImprovements\": %s}}".formatted(quoted(improvements)));
    }

    private static String quoted(String text) {
        return "\"%s\"".formatted(text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n"));
    }

    private static Map<String, ?> parametersOf(ChatRequest request, String toolName) {
        return request.toolSpecifications().stream().filter(tool -> tool.name().equals(toolName)).findFirst().orElseThrow()
                .parameters().properties();
    }

    private static List<ChatModelListener> recorder(List<ChatRequest> requests) {
        return List.of(new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.add(context.chatRequest());
            }
        });
    }

    private static MockedConstruction<AtlassianMcpTools> mockingTheJiraTools() {
        var getIssue = ToolSpecification.builder().name("jira_get_issue").description("Reads a Jira issue").build();
        return mockConstruction(AtlassianMcpTools.class, (mock, _) -> lenient().when(mock.provideTools(any())).thenReturn(
                ToolProviderResult.builder().add(getIssue, (_, _) -> "{\"key\": \"PROJ-7\"}").build()));
    }
}
