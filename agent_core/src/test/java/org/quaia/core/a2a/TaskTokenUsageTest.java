// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage;
import org.quaia.core.a2a.TaskTokenUsage.AgentUsage.OperationUsage;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.ModelPricing;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.utils.JsonMappers;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.a2a.TaskEvents.textFile;

@ExtendWith(MockitoExtension.class)
class TaskTokenUsageTest {
    private static final String AGENT_MODEL = "anthropic:claude-haiku-5-5";
    private static final TokenUsageRecord USAGE =
            new TokenUsageRecord("item_selection", "google", "model", "model", "model", "host", 1, 7, 3, 0, 0, 0, 100);
    private static final TokenUsageRecord HAIKU_USAGE = new TokenUsageRecord("main", "anthropic", "claude-haiku-5-5", AGENT_MODEL,
            "claude-haiku-5-5", null, 2, 1_000, 200, 400, 0, 1, 900);
    private static final ModelPricing PRICING =
            ModelPricing.fromJson("{\"claude-haiku-5-5\": {\"input\": 0.10, \"output\": 0.50, \"cacheRead\": 0.01}}");

    @Mock
    private AgentEmitter emitter;
    @Mock
    private BudgetManager budgetManager;
    @Mock
    private GenAiMetrics metrics;

    private TaskTokenUsage taskUsage() {
        return new TaskTokenUsage(budgetManager, metrics, "Incident Creation Agent", AGENT_MODEL, PRICING);
    }

    @Test
    void release_shouldFreeTheTasksUsageAndRecordItAsMetricsOfTheAgent() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));

        var usage = taskUsage().release("task-1");

        assertThat(usage).containsExactly(USAGE);
        verify(metrics).recordTaskUsage("Incident Creation Agent", List.of(USAGE));
    }

    @Test
    void release_shouldReturnTheUsage_whenTheMetricsFail() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(USAGE));
        doThrow(new IllegalStateException("exporter down")).when(metrics).recordTaskUsage(any(), anyList());

        assertThat(taskUsage().release("task-1")).containsExactly(USAGE);
    }

    @Test
    void emit_shouldAddTheCostedUsageAsAgentUsageFile() {
        taskUsage().emit(new TaskEvents(emitter), "task-1", List.of(HAIKU_USAGE));

        assertThat(emittedUsageFile()).contains("\"modelName\":\"anthropic:claude-haiku-5-5\"", "\"inputTokens\":1000",
                "\"cacheReadTokens\":400", "\"uncachedInputTokens\":600", "\"operation\":\"main\"",
                "\"modelName\":\"anthropic:claude-haiku-5-5\",\"requests\"");
    }

    @Test
    void emit_shouldAddAZeroUsageNamedByTheAgentsModel_whenTheTaskUsedNoModel() {
        taskUsage().emit(new TaskEvents(emitter), "task-1", List.of());

        assertThat(JsonMappers.fromJson(emittedUsageFile(), AgentUsage.class))
                .isEqualTo(new AgentUsage(AGENT_MODEL, 0, 0, 0, 0, 0, 0, 0.0, List.of()));
    }

    @Test
    void releaseAndLogSummary_shouldLogEveryRecordAndTheCostedSummary() {
        when(budgetManager.releaseTask("task-1")).thenReturn(List.of(HAIKU_USAGE));

        var logged = loggedMessagesOf(TaskTokenUsage.class, () -> {
            var taskUsage = taskUsage();
            taskUsage.logSummary(taskUsage.release("task-1"));
        });

        assertThat(logged).anyMatch(line -> line.startsWith("Token usage of task task-1: operation = main"))
                .contains("Token usage [anthropic:claude-haiku-5-5]: input=1000, output=200, total=1200, requests=2, tool_calls=1, "
                        + "cost=$0.0002");
    }

    @Test
    void emit_shouldNotThrow_whenTheArtifactCannotBeEmitted() {
        doThrow(new IllegalStateException("queue closed")).when(emitter).addArtifact(anyList(), any(), any(), any());

        assertThatCode(() -> taskUsage().emit(new TaskEvents(emitter), "task-1", List.of(USAGE))).doesNotThrowAnyException();
    }

    private String emittedUsageFile() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Part<?>>> partsCaptor = ArgumentCaptor.forClass(List.class);
        verify(emitter).addArtifact(partsCaptor.capture(), isNull(), eq("agentUsage"), isNull());
        var parts = partsCaptor.getValue();
        assertThat(parts).singleElement().isInstanceOf(FilePart.class);
        var file = (FileWithBytes) ((FilePart) parts.getFirst()).file();
        assertThat(file.mimeType()).isEqualTo("application/json");
        assertThat(file.name()).isEqualTo("usage.json");
        return new String(Base64.getDecoder().decode(file.bytes()), StandardCharsets.UTF_8);
    }

    @Nested
    class AgentUsageTests {
        private static final ModelPricing PRICING = ModelPricing.fromJson("""
                {"claude-sonnet-5": {"input": 2.0, "output": 10.0, "cacheRead": 0.2, "cacheWrite": 2.5}}""");

        private static TokenUsageRecord usage(String operation, String model, int requests, int inputTokens, int cacheRead, int cacheWrite,
                                              int output, int toolCalls) {
            return new TokenUsageRecord(operation, "anthropic", model, model, model, null, requests, inputTokens, output, cacheRead,
                    cacheWrite, toolCalls, 10);
        }

        @Test
        void of_shouldSumEveryOperationAndPriceEachWithItsCacheRates() {
            var main = usage("main", "claude-sonnet-5", 2, 125, 20, 5, 30, 3);
            var subAgent = usage("sub_agent", "claude-sonnet-5", 4, 60, 10, 0, 15, 1);

            var agentUsage = AgentUsage.of("anthropic:claude-sonnet-5", List.of(main, subAgent), PRICING);

            assertThat(agentUsage.modelName()).isEqualTo("claude-sonnet-5");
            assertThat(agentUsage.inputTokens()).isEqualTo(185);
            assertThat(agentUsage.outputTokens()).isEqualTo(45);
            assertThat(agentUsage.totalTokens()).isEqualTo(230);
            assertThat(agentUsage.cacheReadTokens()).isEqualTo(30);
            assertThat(agentUsage.requests()).isEqualTo(6);
            assertThat(agentUsage.toolCalls()).isEqualTo(4);
            var mainCost = (100 * 2.0 + 20 * 0.2 + 5 * 2.5 + 30 * 10.0) / 1_000_000;
            var subAgentCost = (50 * 2.0 + 10 * 0.2 + 15 * 10.0) / 1_000_000;
            assertThat(agentUsage.operations()).containsExactly(
                    new OperationUsage("main", "claude-sonnet-5", 2, 100, 20, 5, 30, 3, mainCost),
                    new OperationUsage("sub_agent", "claude-sonnet-5", 4, 50, 10, 0, 15, 1, subAgentCost));
            assertThat(agentUsage.costUsd()).isCloseTo(mainCost + subAgentCost, within(1e-15));
        }

        @Test
        void of_shouldNameEachOperationsModelAsTheAgentConfiguredIt() {
            var agentUsage = AgentUsage.of("anthropic:claude-sonnet-5",
                    List.of(new TokenUsageRecord("main", "anthropic", "claude-sonnet-5", "anthropic:claude-sonnet-5", "claude-sonnet-5",
                            null, 1, 1_000, 100, 0, 0, 0, 10)), PRICING);

            assertThat(agentUsage.modelName()).isEqualTo("anthropic:claude-sonnet-5");
            assertThat(agentUsage.operations()).singleElement().satisfies(operation -> {
                assertThat(operation.modelName()).isEqualTo("anthropic:claude-sonnet-5");
                assertThat(operation.costUsd()).isEqualTo((1_000 * 2.0 + 100 * 10.0) / 1_000_000);
            });
        }

        @Test
        void of_shouldNameTheDistinctModelsOfTheOperationsSortedAndCommaSeparated_whenTheAgentRanSeveralModels() {
            var agentUsage = AgentUsage.of("google-gla:gemini-3.8-flash", List.of(
                    usage("b", "google-gla:gemini-3.8-flash", 1, 1, 0, 0, 1, 0), usage("a", "anthropic:claude-haiku-5-5", 1, 1, 0, 0, 1, 0),
                    usage("c", "google-gla:gemini-3.8-flash", 1, 1, 0, 0, 1, 0)),
                    PRICING);

            assertThat(agentUsage.modelName()).isEqualTo("anthropic:claude-haiku-5-5, google-gla:gemini-3.8-flash");
        }

        @Test
        void of_shouldNameTheAgentsModel_whenTheTaskHadNoOperation() {
            var agentUsage = AgentUsage.of("anthropic:claude-sonnet-5", List.of(), PRICING);

            assertThat(agentUsage).isEqualTo(new AgentUsage("anthropic:claude-sonnet-5", 0, 0, 0, 0, 0, 0, 0.0, List.of()));
        }

        @Test
        void of_shouldHaveNoCost_whenAnyOperationIsUnpriced() {
            var agentUsage = AgentUsage.of("anthropic:claude-sonnet-5",
                    List.of(usage("main", "claude-sonnet-5", 1, 10, 0, 0, 1, 0), usage("sub_agent", "unknown-model", 1, 10, 0, 0, 1, 0)),
                    PRICING);

            assertThat(agentUsage.costUsd()).isNull();
            assertThat(agentUsage.operations()).extracting(OperationUsage::costUsd).containsExactly(0.00003, null);
        }

        @Test
        void summaryLine_shouldStateTheTotalsAndTheCostRoundedToFourDecimals() {
            var agentUsage = new AgentUsage("anthropic:claude-sonnet-5", 185, 45, 230, 30, 6, 4, 0.123456, List.of());

            assertThat(agentUsage.summaryLine())
                    .isEqualTo("Token usage [anthropic:claude-sonnet-5]: input=185, output=45, total=230, requests=6, tool_calls=4, "
                            + "cost=$0.1235");
        }

        @Test
        void summaryLine_shouldShowNoCost_whenTheUsageIsUnpriced() {
            var agentUsage = new AgentUsage("unknown:model", 1, 1, 2, 0, 1, 0, null, List.of());

            assertThat(agentUsage.summaryLine()).endsWith("cost=n/a");
        }

        @Test
        void shouldSerializeIntoTheAgentUsageArtifactWithCamelCaseNamesAndANullCost() {
            var agentUsage = AgentUsage.of("unknown:model", List.of(usage("main", "unknown-model", 1, 10, 4, 1, 2, 1)), PRICING);

            assertThat(JsonMappers.toJson(agentUsage)).isEqualTo("""
                    {"modelName":"unknown-model","inputTokens":10,"outputTokens":2,"totalTokens":12,"cacheReadTokens":4,\
                    "requests":1,"toolCalls":1,"costUsd":null,"operations":[{"operation":"main","modelName":"unknown-model",\
                    "requests":1,"uncachedInputTokens":5,"cacheReadTokens":4,"cacheWriteTokens":1,"outputTokens":2,\
                    "toolCalls":1,"costUsd":null}]}""");
        }

        @Nested
        class ReportedIn {
            private static final String PRICED_MODEL = "test:priced-model";
            private static final ModelPricing PRICING = ModelPricing.fromJson("{\"test:priced-model\": {\"input\": 1.0, \"output\": 2.0}}");

            @Test
            void reportedIn_shouldReadTheAgentUsageFile_inTheShapeTheDashboardStores() {
                var usageFile = """
                        {"modelName": "m", "inputTokens": 1, "outputTokens": 2, "totalTokens": 3, "cacheReadTokens": 0, \
                        "requests": 1, "toolCalls": 0, "costUsd": null, "operations": [{"operation": "main", "modelName": "m", \
                        "requests": 1, "uncachedInputTokens": 1, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 2, \
                        "toolCalls": 0, "costUsd": null}]}""";

                var usage = AgentUsage.reportedIn(List.of(fileArtifact(TaskTokenUsage.ARTIFACT_NAME, usageFile))).orElseThrow();

                assertThat(usage).isEqualTo(new AgentUsage("m", 1, 2, 3, 0, 1, 0, null,
                        List.of(new OperationUsage("main", "m", 1, 1, 0, 0, 2, 0, null))));
            }

            @Test
            void reportedIn_shouldRejectAnAgentUsageFileThatIsNoUsage() {
                var artifacts = List.of(fileArtifact(TaskTokenUsage.ARTIFACT_NAME, "not json"));

                assertThatThrownBy(() -> AgentUsage.reportedIn(artifacts)).isInstanceOf(IllegalArgumentException.class);
            }

            @Test
            void reportedIn_shouldReadTheReportTheAgentsEmit() {
                var record = new TokenUsageRecord("main", "google", PRICED_MODEL, PRICED_MODEL, PRICED_MODEL, null, 2, 100, 20, 40, 0, 1,
                        10);
                var reportEmitter = mock(AgentEmitter.class);
                new TaskTokenUsage(budgetManager, metrics, "agent", PRICED_MODEL, PRICING).emit(new TaskEvents(reportEmitter), "task-1",
                        List.of(record));
                @SuppressWarnings("unchecked")
                ArgumentCaptor<List<Part<?>>> parts = ArgumentCaptor.forClass(List.class);
                ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
                verify(reportEmitter).addArtifact(parts.capture(), isNull(), name.capture(), any());
                var emitted = Artifact.builder().artifactId("usage").name(name.getValue()).parts(parts.getValue()).build();

                assertThat(AgentUsage.reportedIn(List.of(emitted))).contains(AgentUsage.of(PRICED_MODEL, List.of(record), PRICING));
            }

            @Test
            void reportedIn_shouldBeEmpty_whenNoArtifactReportsUsageInAFile() {
                var tokenUsageRecords = """
                        [{"operationName": "summarize_sections", "responseModel": "m", "inputTokens": 1, "outputTokens": 1, \
                        "cachedTokens": 0}]""";
                var artifacts = List.of(textArtifact("agentExecutionResult", "{}"), fileArtifact("logs", "line"),
                        textArtifact(TaskTokenUsage.ARTIFACT_NAME, "a text part of the usage file's artifact"),
                        textArtifact("token_usage", tokenUsageRecords));

                assertThat(AgentUsage.reportedIn(artifacts)).isEmpty();
                assertThat(AgentUsage.reportedIn(List.of())).isEmpty();
            }

            @Test
            void reportedIn_shouldReadTheFirstFileOfTheUsageArtifacts() {
                var first = JsonMappers.toJson(new AgentUsage("first", 1, 1, 2, 0, 1, 0, null, List.of()));
                var artifacts = List.of(textArtifact("token_usage", "[]"), fileArtifact(TaskTokenUsage.ARTIFACT_NAME, first),
                        fileArtifact(TaskTokenUsage.ARTIFACT_NAME, "not json"));

                assertThat(AgentUsage.reportedIn(artifacts)).hasValueSatisfying(usage -> assertThat(usage.modelName()).isEqualTo("first"));
            }

            private static Artifact textArtifact(String name, String text) {
                return Artifact.builder().artifactId(name).name(name).parts(List.of(new TextPart(text))).build();
            }

            private static Artifact fileArtifact(String name, String content) {
                return Artifact.builder().artifactId(name).name(name).parts(List.of(textFile("application/json", "usage.json", content)))
                        .build();
            }
        }
    }
}
