// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.tool.ToolProviderRequest;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;
import org.quaia.core.integration.AtlassianMcpDouble;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.tools.ActivityTools;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.withEnvironment;
import static org.quaia.core.a2a.BoundedTaskExecutor.LOGS_ARTIFACT;
import static org.quaia.core.a2a.BoundedTaskExecutor.RESULT_ARTIFACT;

@ExtendWith(MockitoExtension.class)
class AgentTaskExecutorTest {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTaskExecutorTest.class);
    private static final AgentTaskExecutor.AgentIdentity AGENT =
            new AgentTaskExecutor.AgentIdentity("Incident Creation Agent", "1.4.0", "anthropic:claude-haiku-5-5", null);
    private static final String MAIN_OPERATION = "create_incident";
    private static final StubResult RESULT = new StubResult("PROJ-9", 9);
    private static final String RESULT_JSON = "{\"incidentKey\":\"PROJ-9\",\"incidentId\":9}";
    private static final TokenUsageRecord USAGE =
            new TokenUsageRecord(MAIN_OPERATION, "anthropic", "claude-haiku-5-5", "anthropic:claude-haiku-5-5", "claude-haiku-5-5", null, 1,
                    120,
                    30, 0, 0, 0, 900);
    private static final Duration FLUSH_INTERVAL = Duration.ofMillis(20);
    private static final RetryPolicy TOOL_RETRY_POLICY = new RetryPolicy(3, 0, 0);
    private static final String USAGE_ARTIFACT = "agentUsage";
    private static final ModelPricing PRICING =
            ModelPricing.fromJson("""
                    {"claude-haiku-5-5": {"input": 0.10, "output": 0.50, "cacheRead": 0.01, "cacheWrite": 0.125}}""");

    @Mock
    private RequestContext context;
    @Mock
    private AgentEmitter emitter;
    @Mock
    private BudgetManager budgetManager;
    @Mock
    private GenAiMetrics metrics;
    @Captor
    private ArgumentCaptor<List<Part<?>>> partsCaptor;
    @Captor
    private ArgumentCaptor<Message> messageCaptor;

    record StubResult(String incidentKey, int incidentId) implements FinalResult {
    }

    private record LogChunk(String artifactId, String text, Boolean append, Boolean lastChunk) {
    }

    private static final class StubAgentExecutor extends AgentTaskExecutor<StubResult> {
        private final Function<TaskRequest, StubResult> agent;

        private StubAgentExecutor(AgentIdentity identity, AgentConfig config, BudgetManager budgetManager, GenAiMetrics metrics,
                                  Function<TaskRequest, StubResult> agent) {
            super(identity, StubResult.class, MAIN_OPERATION, config, budgetManager, metrics, modelFactory(), FLUSH_INTERVAL);
            this.agent = agent;
        }

        @Override
        protected @NonNull StubResult run(@NonNull TaskRequest request) {
            return agent.apply(request);
        }
    }

    @BeforeEach
    void setUp() {
        lenient().when(context.getTaskId()).thenReturn("task-1");
        lenient().when(context.getMessage()).thenReturn(textMessage("Create an incident for TC-1"));
        lenient().when(emitter.newAgentMessage(anyList(), any())).thenAnswer(invocation ->
                Message.builder().role(Message.Role.ROLE_AGENT).parts(invocation.<List<Part<?>>>getArgument(0)).messageId("m").build());
        lenient().when(budgetManager.callInTask(anyString(), any()))
                .thenAnswer(invocation -> invocation.<ScopedValue.CallableOp<?, ?>>getArgument(1).call());
    }

    @Test
    void execute_shouldSendTheResultUsageAndCompletion_afterTheLastLogChunk() throws Exception {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));
        var executor = executor(request -> {
            LOG.info("Working on {}", request.text());
            return RESULT;
        });

        executor.execute(context, emitter);

        var inOrder = inOrder(emitter, budgetManager);
        inOrder.verify(emitter).submit();
        inOrder.verify(emitter).startWork();
        inOrder.verify(budgetManager).beginTask("task-1");
        inOrder.verify(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(true));
        inOrder.verify(emitter).addArtifact(eq(List.of(new TextPart(RESULT_JSON))), isNull(), eq("agentExecutionResult"), isNull());
        inOrder.verify(emitter).addArtifact(partsCaptor.capture(), isNull(), eq(USAGE_ARTIFACT), isNull());
        inOrder.verify(emitter).complete();
        var usageFile = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        assertThat(usageFile.mimeType()).isEqualTo("application/json");
        assertThat(usageFile.name()).isEqualTo("usage.json");
        var usageJson = new ObjectMapper().readTree(decode(usageFile.bytes()));
        assertThat(usageJson.get("modelName").asText()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(usageJson.get("inputTokens").asInt()).isEqualTo(120);
        assertThat(usageJson.get("costUsd").asDouble()).isEqualTo((120 * 0.10 + 30 * 0.50) / 1_000_000);
        assertThat(usageJson.get("operations").get(0).get("operation").asText()).isEqualTo(MAIN_OPERATION);
        assertThat(logChunks(emitter)).extracting(LogChunk::text).anyMatch(text -> text.contains("Working on Create an incident for TC-1"));
        verify(metrics).recordTaskUsage("Incident Creation Agent", List.of(USAGE));
    }

    @Test
    void execute_shouldRecordTheUsageMetrics_whenTheAgentFails() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));

        executor(_ -> {
            throw new IllegalStateException("The model is unavailable");
        }).execute(context, emitter);

        verify(metrics).recordTaskUsage("Incident Creation Agent", List.of(USAGE));
        verify(emitter).fail(any(Message.class));
    }

    @Test
    void warnIfOnlyCommented_shouldLogTheComments_whenTheyAreAllTheResultHolds() {
        var logged = loggedMessagesOf(AgentTaskExecutor.class,
                () -> AgentTaskExecutor.warnIfOnlyCommented(new CommentedResult(" ", List.of(), 0, false, null,
                        "No failure details given")));

        assertThat(logged).contains("Agent returned incomplete result. LLM comments: No failure details given");
    }

    @Test
    void warnIfOnlyCommented_shouldLogNothing_whenTheResultHasContentBesideTheComments() {
        var withText = new CommentedResult("PROJ-1", List.of(), 0, false, null, "Created");
        var withList = new CommentedResult(null, List.of("PROJ-2"), 0, false, null, "Linked");
        var withNumber = new CommentedResult(null, List.of(), 7, false, null, "Counted");
        var withFlag = new CommentedResult(null, List.of(), 0, true, null, "Flagged");
        var withObject = new CommentedResult(null, List.of(), 0, false, RESULT, "Nested");
        var withoutComments = new CommentedResult(null, List.of(), 0, false, null, " ");

        for (var result : List.of(withText, withList, withNumber, withFlag, withObject, withoutComments)) {
            assertThat(loggedMessagesOf(AgentTaskExecutor.class, () -> AgentTaskExecutor.warnIfOnlyCommented(result))).isEmpty();
        }
    }

    @Test
    void warnIfOnlyCommented_shouldLogNothing_whenTheResultHoldsNothingButTheComments() {
        assertThat(loggedMessagesOf(AgentTaskExecutor.class,
                () -> AgentTaskExecutor.warnIfOnlyCommented(new OnlyComments("Nothing else to report")))).isEmpty();
    }

    record OnlyComments(String llmComments) implements FinalResult {
    }

    record CommentedResult(String incidentKey, List<String> linkedIssues, int incidentId, boolean isDuplicate, StubResult details,
                           String llmComments) implements FinalResult {
    }

    @Test
    void execute_shouldSendAZeroUsage_whenTheTaskUsedNoModel() throws Exception {
        executor(_ -> RESULT).execute(context, emitter);

        verify(emitter).addArtifact(partsCaptor.capture(), isNull(), eq(USAGE_ARTIFACT), isNull());
        var usageFile = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        var usageJson = new ObjectMapper().readTree(decode(usageFile.bytes()));
        assertThat(usageJson.get("totalTokens").asInt()).isZero();
        assertThat(usageJson.get("costUsd").asDouble()).isZero();
        assertThat(usageJson.get("operations")).isEmpty();
        verify(emitter).complete();
    }

    @Test
    void execute_shouldStreamTheUsageSummaryAndTheIncompleteResultWarningWithTheTasksLogs() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));
        var commentedAgent = new AgentTaskExecutor<>(AGENT, CommentedResult.class, MAIN_OPERATION, pricedConfig(PRICING), budgetManager,
                metrics, modelFactory(), FLUSH_INTERVAL) {
            @Override
            protected @NonNull CommentedResult run(@NonNull TaskRequest request) {
                return new CommentedResult(null, List.of(), 0, false, null, "The failure names no test case");
            }
        };

        commentedAgent.execute(context, emitter);

        assertThat(logChunks(emitter)).extracting(LogChunk::text)
                .anyMatch(text -> text.contains("Agent returned incomplete result. LLM comments: The failure names no test case"))
                .anyMatch(text -> text.contains("Token usage [anthropic:claude-haiku-5-5]: input=120, output=30, total=150, requests=1, "
                        + "tool_calls=0, cost=$0.0000"));
    }

    @Test
    void execute_shouldFailTheTaskWithoutRunningTheAgent_whenTheRequestHasNoMessage() {
        when(context.getMessage()).thenReturn(null);
        var agentRan = new CountDownLatch(1);

        executor(_ -> {
            agentRan.countDown();
            return RESULT;
        }).execute(context, emitter);

        verify(emitter).fail(messageCaptor.capture());
        assertThat(textOf(messageCaptor.getValue())).isEqualTo("An error occurred: No message found in the request message.");
        verify(emitter, never()).startWork();
        verify(emitter, never()).addArtifact(anyList(), any(), any(), any());
        assertThat(agentRan.getCount()).isEqualTo(1);
    }

    @Test
    void execute_shouldSendTheErrorArtifactAndFailTheTask_whenTheAgentFails() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));

        executor(_ -> {
            throw new IllegalStateException("The model is unavailable");
        }).execute(context, emitter);

        var inOrder = inOrder(emitter);
        inOrder.verify(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(true));
        inOrder.verify(emitter).addArtifact(
                eq(List.of(new TextPart("{\"errorMessage\":\"Agent execution failed with error: The model is unavailable\"}"))),
                isNull(), eq(RESULT_ARTIFACT), isNull());
        inOrder.verify(emitter).fail(messageCaptor.capture());
        assertThat(textOf(messageCaptor.getValue())).isEqualTo("The model is unavailable");
        verify(emitter, never()).addArtifact(anyList(), any(), eq(USAGE_ARTIFACT), any());
        verify(emitter, never()).complete();
    }

    @Test
    void execute_shouldSendTheLastLogChunkAndFailTheTask_whenTheRunEndsWithAnError() {
        executor(_ -> {
            LOG.info("Loading the native library");
            throw new LinkageError("native library missing");
        }).execute(context, emitter);

        var inOrder = inOrder(emitter);
        inOrder.verify(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(true));
        inOrder.verify(emitter).fail(messageCaptor.capture());
        assertThat(textOf(messageCaptor.getValue())).isEqualTo("An error occurred: native library missing");
        verify(emitter, never()).complete();
        assertThat(MDC.get("taskId")).isNull();
    }

    @Test
    void execute_shouldNameEveryFailureInTheFailedStatus_whenTheAgentFailedSeveralTimes() {
        executor(_ -> {
            var failure = new IllegalStateException("first sub-agent failed");
            failure.addSuppressed(new IllegalArgumentException("second sub-agent failed"));
            throw failure;
        }).execute(context, emitter);

        verify(emitter).fail(messageCaptor.capture());
        assertThat(textOf(messageCaptor.getValue()))
                .isEqualTo("IllegalStateException: first sub-agent failed; IllegalArgumentException: second sub-agent failed");
        verify(emitter).addArtifact(
                eq(List.of(new TextPart("{\"errorMessage\":\"Agent execution failed with error: first sub-agent failed\"}"))),
                isNull(), eq(RESULT_ARTIFACT), isNull());
    }

    @Test
    void execute_shouldStreamTheLogsAsChunksOfOneArtifactTaggedWithTheTask_whileTheAgentRuns() throws Exception {
        var firstChunkSent = new CountDownLatch(1);
        doAnswer(_ -> {
            firstChunkSent.countDown();
            return null;
        }).when(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(false));

        executor(_ -> {
            LOG.info("Before the first chunk");
            await(firstChunkSent);
            LOG.info("After the first chunk");
            return RESULT;
        }).execute(context, emitter);

        var chunks = logChunks(emitter);
        assertThat(chunks).extracting(LogChunk::artifactId).containsOnly(chunks.getFirst().artifactId());
        assertThat(chunks.getFirst().append()).isFalse();
        assertThat(chunks.getFirst().lastChunk()).isFalse();
        assertThat(chunks.getFirst().text()).contains("Before the first chunk");
        assertThat(chunks.subList(1, chunks.size())).extracting(LogChunk::append).containsOnly(true);
        assertThat(chunks.getLast().lastChunk()).isTrue();
        assertThat(chunks).filteredOn(LogChunk::lastChunk).hasSize(1);
        var lines = chunks.stream().flatMap(chunk -> chunk.text().lines()).toList();
        var mapper = new ObjectMapper();
        for (var marker : List.of("Before the first chunk", "After the first chunk")) {
            var line = mapper.readTree(lines.stream().filter(each -> each.contains(marker)).findFirst().orElseThrow());
            assertThat(line.get("agentName").asText()).isEqualTo("Incident Creation Agent");
            assertThat(line.get("taskId").asText()).isEqualTo("task-1");
        }
    }

    @Test
    void execute_shouldSendTheLogLinesJoinedByLineBreaks_withoutABreakAfterTheLastLine() {
        executor(_ -> {
            LOG.info("First line");
            LOG.info("Second line");
            return RESULT;
        }).execute(context, emitter);

        var text = logChunks(emitter).getLast().text();
        assertThat(text.lines()).hasSize(3);
        assertThat(text.lines().toList().getFirst()).contains("First line");
        assertThat(text.lines().toList().get(1)).contains("Second line");
        assertThat(text.lines().toList().getLast()).contains("Token usage [anthropic:claude-haiku-5-5]");
        assertThat(text).doesNotEndWith("\n");
    }

    @Test
    void execute_shouldStreamNoLineOfALoggerOutsideTheApplication() {
        executor(_ -> {
            LoggerFactory.getLogger("com.external.ThirdPartyLibrary").warn("Library warning with a request body");
            LOG.info("Application line");
            return RESULT;
        }).execute(context, emitter);

        var text = logChunks(emitter).stream().map(LogChunk::text).collect(joining());
        assertThat(text).contains("Application line").doesNotContain("Library warning with a request body");
    }

    @Test
    void execute_shouldSendAnEmptyLastChunk_whenEveryLineWasSentBefore() {
        var firstChunkSent = new CountDownLatch(1);
        doAnswer(_ -> {
            firstChunkSent.countDown();
            return null;
        }).when(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(false));

        executor(_ -> {
            LOG.info("The only line");
            await(firstChunkSent);
            return RESULT;
        }).execute(context, emitter);

        var lastChunk = logChunks(emitter).getLast();
        assertThat(lastChunk.lastChunk()).isTrue();
        assertThat(lastChunk.append()).isTrue();
        assertThat(lastChunk.text()).doesNotContain("The only line");
    }

    @Test
    void execute_shouldSendOnlyTheUsageSummaryAsLog_whenTheAgentLoggedNothing() {
        executor(_ -> RESULT).execute(context, emitter);

        assertThat(logChunks(emitter)).singleElement().satisfies(chunk -> {
            assertThat(chunk.text().lines()).singleElement().asString()
                    .contains("Token usage [anthropic:claude-haiku-5-5]: input=0, output=0, total=0, requests=0, tool_calls=0, "
                            + "cost=$0.0000");
            assertThat(chunk.lastChunk()).isTrue();
        });
        verify(emitter).complete();
    }

    @Test
    void execute_shouldKeepStreamingTheLogsTaggedWithTheTask_whenAChunkCannotBeSent() throws Exception {
        var failedChunk = new CountDownLatch(1);
        var nextChunkSent = new CountDownLatch(1);
        doAnswer(_ -> {
            failedChunk.countDown();
            throw new IllegalStateException("queue closed");
        }).doAnswer(_ -> {
            nextChunkSent.countDown();
            return null;
        }).when(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(false));

        executor(_ -> {
            LOG.info("Line of the lost chunk");
            await(failedChunk);
            LOG.info("Line after the lost chunk");
            await(nextChunkSent);
            return RESULT;
        }).execute(context, emitter);

        var sentText = logChunks(emitter).stream().skip(1).map(LogChunk::text).collect(joining());
        assertThat(sentText).contains("Line after the lost chunk");
        var failureLine = sentText.lines().filter(line -> line.contains("Failed to stream a log chunk")).findFirst().orElseThrow();
        assertThat(new ObjectMapper().readTree(failureLine).get("taskId").asText()).isEqualTo("task-1");
        verify(emitter).complete();
    }

    @Test
    void execute_shouldForwardEachReportedActivityAsAWorkingStatus_beforeTheResult() {
        executor(_ -> {
            new ActivityTools().reportActivity("Fetching Jira issue PROJ-1");
            return RESULT;
        }).execute(context, emitter);

        var inOrder = inOrder(emitter);
        inOrder.verify(emitter).updateStatus(eq(TASK_STATE_WORKING), messageCaptor.capture());
        inOrder.verify(emitter).complete();
        assertThat(textOf(messageCaptor.getValue())).isEqualTo("Fetching Jira issue PROJ-1");
    }

    @Test
    void mcpTools_shouldServeTheAllowListedToolsOfTheServer_withEveryRequestAuthenticatedByTheJiraAccount() {
        var executor = new StubAgentExecutor(AGENT, pricedConfig(PRICING), budgetManager, metrics, _ -> RESULT);
        var jiraAccount = new JiraSettings(Optional.empty(), Optional.of("agent@example.com"), Optional.of("agent-jira-token"), "", 0,
                Duration.ZERO, List.of());

        try (var mcpServer = new AtlassianMcpDouble(AtlassianMcpDouble.JIRA_TOOLS)) {
            var settings = new AtlassianMcpSettings(mcpServer.url(), Duration.ofSeconds(5), Duration.ofSeconds(5));
            try (var tools = executor.mcpTools(settings, jiraAccount, Set.of("jira_get_issue"))) {
                var provided = tools.provideTools(new ToolProviderRequest("task-1", UserMessage.from("read the story")));

                assertThat(provided.tools().keySet()).extracting(ToolSpecification::name).containsExactly("jira_get_issue");
            }
            assertThat(mcpServer.authorizations()).isNotEmpty()
                    .containsOnly("Basic YWdlbnRAZXhhbXBsZS5jb206YWdlbnQtamlyYS10b2tlbg==");
        }
    }

    @Test
    void mainAgentSetup_shouldAddTheActivityToolAndInstructionAndGrantTheTaskTheAllowance_whenTheTaskBuildsItsMainAgent() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of());
        var ownTool = new Object();
        var setup = new AtomicReference<AgentTaskExecutor.MainAgentSetup>();
        var reportingAgent = new AgentTaskExecutor<>(AGENT, StubResult.class, MAIN_OPERATION, pricedConfig(PRICING), budgetManager,
                metrics, modelFactory(), FLUSH_INTERVAL) {
            @Override
            protected @NonNull StubResult run(@NonNull TaskRequest request) {
                setup.set(mainAgentSetup(request, "Create an incident.", ownTool));
                return RESULT;
            }
        };

        reportingAgent.execute(context, emitter);

        assertThat(setup.get().tools()).hasSize(2);
        assertThat(setup.get().tools().getFirst()).isSameAs(ownTool);
        assertThat(setup.get().tools().getLast()).isInstanceOf(ActivityTools.class);
        assertThat(setup.get().systemPrompt()).isEqualTo("Create an incident.\n" + ActivityTools.SYSTEM_PROMPT_INSTRUCTION);
        var inOrder = inOrder(budgetManager);
        inOrder.verify(budgetManager).beginTask("task-1");
        inOrder.verify(budgetManager).allowActivityReports("task-1");
        inOrder.verify(budgetManager).releaseTask("task-1");
    }

    @Test
    void mainAgentSetup_shouldGiveOnlyTheActivityTool_whenTheAgentHasNoToolsOfItsOwn() {
        var setup = executor(_ -> RESULT).mainAgentSetup(new TaskRequest("task-2", "Review PROJ-1", List.of(), List.of()), "Review.");

        assertThat(setup.tools()).singleElement().isInstanceOf(ActivityTools.class);
        verify(budgetManager).allowActivityReports("task-2");
    }

    @Test
    void execute_shouldGrantNoActivityAllowance_whenTheTaskBuildsNoMainAgent() {
        executor(_ -> RESULT).execute(context, emitter);

        verify(budgetManager, never()).allowActivityReports(any());
    }

    @Test
    void execute_shouldCompleteTheTask_whenAnActivityCannotBeForwarded() {
        doThrow(new IllegalStateException("queue closed")).when(emitter).updateStatus(any(), any());

        executor(_ -> {
            new ActivityTools().reportActivity("Fetching Jira issue PROJ-1");
            return RESULT;
        }).execute(context, emitter);

        verify(emitter).complete();
    }

    @Test
    void execute_shouldGiveTheAgentTheTextAndFilesOfTheRequest() {
        var image = new FilePart(new FileWithBytes("image/png", "screen.png", Base64.getEncoder().encodeToString(new byte[]{1})));
        when(context.getMessage()).thenReturn(Message.builder().role(Message.Role.ROLE_USER)
                .parts(List.of(new TextPart("Create an incident"), image)).messageId("m-1").build());
        var received = new AtomicReference<TaskRequest>();

        executor(request -> {
            received.set(request);
            return RESULT;
        }).execute(context, emitter);

        assertThat(received.get().taskId()).isEqualTo("task-1");
        assertThat(received.get().text()).isEqualTo("Create an incident");
        assertThat(received.get().files()).singleElement().isInstanceOf(ImageContent.class);
    }

    @Test
    void execute_shouldBindTheTaskLogContextOnlyWhileTheTaskRuns() {
        var contextDuringRun = new AtomicReference<String>();

        executor(_ -> {
            contextDuringRun.set(MDC.get("agentName") + "/" + MDC.get("taskId"));
            return RESULT;
        }).execute(context, emitter);

        assertThat(contextDuringRun.get()).isEqualTo("Incident Creation Agent/task-1");
        assertThat(MDC.get("taskId")).isNull();
        assertThat(MDC.get("agentName")).isNull();
    }

    @Test
    void execute_shouldRunOneTaskAtATime() throws Exception {
        var otherContext = mock(RequestContext.class);
        when(otherContext.getTaskId()).thenReturn("task-2");
        when(otherContext.getMessage()).thenReturn(textMessage("Second request"));
        var otherEmitter = mock(AgentEmitter.class);
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var runs = Collections.synchronizedList(new ArrayList<String>());
        var executor = executor(request -> {
            runs.add("start " + request.taskId());
            if (request.taskId().equals("task-1")) {
                firstStarted.countDown();
                await(releaseFirst);
            }
            runs.add("end " + request.taskId());
            return RESULT;
        });

        var first = Thread.ofVirtual().start(() -> executor.execute(context, emitter));
        await(firstStarted);
        var second = Thread.ofVirtual().start(() -> executor.execute(otherContext, otherEmitter));
        awaitWaiting(second);
        assertThat(runs).containsExactly("start task-1");
        releaseFirst.countDown();
        first.join(5_000);
        second.join(5_000);

        assertThat(runs).containsExactly("start task-1", "end task-1", "start task-2", "end task-2");
        verify(emitter).complete();
        verify(otherEmitter).complete();
    }

    @Test
    void execute_shouldKeepEachTasksResultUsageAndLogsApart_whenTwoTasksRunAtOnce() throws Exception {
        var sharedBudget = new BudgetManager(withEnvironment(Map.of()));
        var secondContext = mock(RequestContext.class);
        when(secondContext.getTaskId()).thenReturn("task-2");
        when(secondContext.getMessage()).thenReturn(textMessage("Second request"));
        var secondEmitter = mock(AgentEmitter.class);
        var bothRunning = new CountDownLatch(2);
        var executor = new StubAgentExecutor(AGENT, pricedConfig(PRICING, 2), sharedBudget, metrics, request -> {
            bothRunning.countDown();
            await(bothRunning);
            LOG.info("Working on {}", request.text());
            var inputTokens = request.taskId().equals("task-1") ? 100 : 200;
            sharedBudget.consumeTokens(new TokenUsageRecord(MAIN_OPERATION, "anthropic", "claude-haiku-5-5", "anthropic:claude-haiku-5-5",
                    "claude-haiku-5-5", null, 1, inputTokens, 30, 0, 0, 0, 900));
            sharedBudget.checkAllBudgets();
            return new StubResult(request.taskId(), inputTokens);
        });

        var first = Thread.ofVirtual().start(() -> executor.execute(context, emitter));
        var second = Thread.ofVirtual().start(() -> executor.execute(secondContext, secondEmitter));
        first.join(5_000);
        second.join(5_000);

        verify(emitter).addArtifact(eq(List.of(new TextPart("{\"incidentKey\":\"task-1\",\"incidentId\":100}"))), isNull(),
                eq(RESULT_ARTIFACT), isNull());
        verify(secondEmitter).addArtifact(eq(List.of(new TextPart("{\"incidentKey\":\"task-2\",\"incidentId\":200}"))), isNull(),
                eq(RESULT_ARTIFACT), isNull());
        assertThat(usageOf(emitter).get("inputTokens").asInt()).isEqualTo(100);
        assertThat(usageOf(secondEmitter).get("inputTokens").asInt()).isEqualTo(200);
        assertThat(logChunks(emitter)).extracting(LogChunk::text).anyMatch(text -> text.contains("Working on Create an incident for TC-1"))
                .noneMatch(text -> text.contains("Second request"));
        assertThat(logChunks(secondEmitter)).extracting(LogChunk::text).anyMatch(text -> text.contains("Working on Second request"))
                .noneMatch(text -> text.contains("TC-1"));
        verify(emitter).complete();
        verify(secondEmitter).complete();
    }

    @Test
    void execute_shouldLogTheTaskStartWithTheAgentVersionAndModel_andItsCompletion() {
        var executor = executor(_ -> RESULT);

        var logged = loggedMessagesOf(AgentTaskExecutor.class, () -> executor.execute(context, emitter));

        assertThat(logged).contains("Executing task task-1 with agent version 1.4.0 using model anthropic:claude-haiku-5-5",
                "Task task-1 completed successfully.");
    }

    @Test
    void cancel_shouldEndTheRunningTaskAsCanceled_afterItsLastLogChunk() throws Exception {
        var cancelContext = mock(RequestContext.class);
        when(cancelContext.getTaskId()).thenReturn("task-1");
        var cancelEmitter = mock(AgentEmitter.class);
        var agentStarted = new CountDownLatch(1);
        var executor = executor(_ -> {
            LOG.info("Waiting for the model");
            agentStarted.countDown();
            await(new CountDownLatch(1));
            return RESULT;
        });
        var execution = Thread.ofVirtual().start(() -> executor.execute(context, emitter));
        await(agentStarted);

        var logged = loggedMessagesOf(BoundedTaskExecutor.class, () -> executor.cancel(cancelContext, cancelEmitter));
        execution.join(5_000);

        var inOrder = inOrder(emitter, cancelEmitter);
        inOrder.verify(emitter).addArtifact(anyList(), anyString(), eq(LOGS_ARTIFACT), isNull(), anyBoolean(), eq(true));
        inOrder.verify(cancelEmitter).cancel();
        assertThat(execution.isAlive()).isFalse();
        verify(emitter, never()).addArtifact(anyList(), any(), eq(RESULT_ARTIFACT), any());
        verify(emitter, never()).complete();
        verify(emitter, never()).fail(any(Message.class));
        assertThat(logged).contains("Task task-1 was canceled.");
    }

    @Test
    void cancel_shouldEndTheTaskAsCanceled_whenItDoesNotRunHere() {
        executor(_ -> RESULT).cancel(context, emitter);

        verify(emitter).cancel();
    }

    @Test
    void announceStart_shouldNameTheAgentAndNoMcpServer_whenItUsesNone() {
        var logged = loggedMessagesOf(AgentTaskExecutor.class, executor(_ -> RESULT)::announceStart);

        assertThat(logged).containsExactly("Incident Creation Agent started.", "Using following MCP server: none");
    }

    @Test
    void announceStart_shouldNameTheMcpServer_whenTheAgentUsesOne() {
        var agent = new AgentTaskExecutor.AgentIdentity("Incident Creation Agent", "1.4.0", "model", "http://mcp:9000/mcp");

        var logged = loggedMessagesOf(AgentTaskExecutor.class,
                new StubAgentExecutor(agent, pricedConfig(PRICING), budgetManager, metrics, _ -> RESULT)::announceStart);

        assertThat(logged).contains("Using following MCP server: http://mcp:9000/mcp");
    }

    @Test
    void announceShutdown_shouldLogTheShutdown() {
        assertThat(loggedMessagesOf(AgentTaskExecutor.class, executor(_ -> RESULT)::announceShutdown)).containsExactly("Shutting down.");
    }

    private StubAgentExecutor executor(Function<TaskRequest, StubResult> agent) {
        return new StubAgentExecutor(AGENT, pricedConfig(PRICING), budgetManager, metrics, agent);
    }

    /** A QuAIA agent's configuration whose usage is priced by these prices and whose failing tools are retried three times. */
    static AgentConfig pricedConfig(ModelPricing pricing) {
        return pricedConfig(pricing, 1);
    }

    /** A QuAIA agent's configuration as {@link #pricedConfig(ModelPricing)} builds it, which runs the given number of tasks at once. */
    static AgentConfig pricedConfig(ModelPricing pricing, int maxConcurrentTasks) {
        var config = mock(AgentConfig.class);
        when(config.telemetry()).thenReturn(new TelemetrySettings("org.quaia", "test-agent", pricing));
        when(config.getToolRetryPolicy()).thenReturn(TOOL_RETRY_POLICY);
        when(config.getAgentModelSettings()).thenReturn(new ModelSettings(ThinkingEffort.NONE, 4096));
        when(config.getMaxConcurrentTasks()).thenReturn(maxConcurrentTasks);
        return config;
    }

    /** A model factory whose every model is an unscripted mock. */
    static ModelFactory modelFactory() {
        var modelFactory = mock(ModelFactory.class);
        when(modelFactory.getModel(anyString(), anyString(), any())).thenReturn(new GenAiModel(mock(ChatModel.class)));
        return modelFactory;
    }

    @SuppressWarnings("unchecked")
    private List<LogChunk> logChunks(AgentEmitter emitter) {
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        var ids = ArgumentCaptor.forClass(String.class);
        var appends = ArgumentCaptor.forClass(Boolean.class);
        var lastChunks = ArgumentCaptor.forClass(Boolean.class);
        verify(emitter, atLeastOnce())
                .addArtifact(partsCaptor.capture(), ids.capture(), eq(LOGS_ARTIFACT), isNull(), appends.capture(), lastChunks.capture());
        var chunks = new ArrayList<LogChunk>();
        for (int index = 0; index < ids.getAllValues().size(); index++) {
            var file = (FileWithBytes) ((FilePart) partsCaptor.getAllValues().get(index).getFirst()).file();
            chunks.add(new LogChunk(ids.getAllValues().get(index), decode(file.bytes()), appends.getAllValues().get(index),
                    lastChunks.getAllValues().get(index)));
        }
        return chunks;
    }

    @SuppressWarnings("unchecked")
    private static JsonNode usageOf(AgentEmitter emitter) throws Exception {
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(partsCaptor.capture(), isNull(), eq(USAGE_ARTIFACT), isNull());
        var usageFile = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        return new ObjectMapper().readTree(decode(usageFile.bytes()));
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), UTF_8);
    }

    private static String textOf(Message message) {
        return ((TextPart) message.parts().getFirst()).text();
    }

    private static Message textMessage(String text) {
        return Message.builder().role(Message.Role.ROLE_USER).parts(List.of(new TextPart(text))).messageId("m-1").build();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting", e);
        }
    }

    private static void awaitWaiting(Thread thread) {
        var deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.WAITING);
    }
}
