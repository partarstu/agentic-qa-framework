// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.manager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.BudgetSettings;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.manager.BudgetManager.TimeBudgetExceededException;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.io.IOException;
import java.time.Instant;
import java.util.OptionalInt;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mockStatic;

class BudgetManagerTest {

    private BudgetManager budgetManager;

    @BeforeEach
    void setUp() {
        budgetManager = new BudgetManager(new AgentConfig());
        budgetManager.reset();
    }

    private static TokenUsageRecord usage(String operationName, int inputTokens, int outputTokens, int cachedTokens) {
        return new TokenUsageRecord(operationName, "openai", "gpt-test", "gpt-test", "gpt-test", "api.example.org", 1, inputTokens,
                outputTokens, cachedTokens, 0, 0, 120);
    }

    @Test
    void checkTokenBudget_shouldNotThrow_whenUnderLimit() {
        int limit = new AgentConfig().budgets().tokenBudget();
        if (limit <= 0)
            return;

        budgetManager.consumeTokens(usage("execute_test_step", limit - 1, 0, 0));

        assertThatCode(budgetManager::checkTokenBudget).doesNotThrowAnyException();
    }

    @Test
    void checkTokenBudget_shouldNotThrow_whenAtLimit() {
        int limit = new AgentConfig().budgets().tokenBudget();
        if (limit <= 0)
            return;

        budgetManager.consumeTokens(usage("execute_test_step", limit, 0, 0));

        assertThatCode(budgetManager::checkTokenBudget).doesNotThrowAnyException();
    }

    @Test
    void checkTokenBudget_shouldThrow_whenOverLimit() {
        int limit = new AgentConfig().budgets().tokenBudget();
        if (limit <= 0)
            return;

        try {
            budgetManager.consumeTokens(usage("execute_test_step", limit + 1, 0, 0));
        } catch (RuntimeException e) {
            // Expected
        }

        assertThatThrownBy(budgetManager::checkTokenBudget)
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Token budget exceeded");
    }

    @Test
    void consumeTokens_AndCheckBudget_shouldTrackDetailedUsage() {
        budgetManager.beginTask("task-1");
        budgetManager.consumeTokens(usage("execute_test_step", 50, 30, 20));

        assertThat(budgetManager.releaseTask("task-1"))
                .extracting(TokenUsageRecord::totalTokens, TokenUsageRecord::inputTokens, TokenUsageRecord::outputTokens,
                        TokenUsageRecord::cachedTokens)
                .containsExactly(tuple(80, 50, 30, 20));
    }

    @Test
    void consumeTokens_shouldAccumulatePerOperation() {
        budgetManager.consumeTokens(usage("execute_test_step", 50, 30, 20));

        var accumulated = budgetManager.consumeTokens(usage("execute_test_step", 5, 3, 2));

        assertThat(accumulated.inputTokens()).isEqualTo(55);
        assertThat(accumulated.outputTokens()).isEqualTo(33);
        assertThat(accumulated.cachedTokens()).isEqualTo(22);
        assertThat(accumulated.operationName()).isEqualTo("execute_test_step");
    }

    @Test
    void releaseTask_shouldHandOutOneRecordPerOperationOfThatTaskAndFreeIt() {
        budgetManager.beginTask("task-1");
        budgetManager.consumeTokens(usage("execute_test_step", 50, 30, 20));
        budgetManager.consumeTokens(usage("execute_test_step", 5, 3, 2));
        budgetManager.consumeTokens(usage("execute_precondition", 7, 1, 0));

        var released = budgetManager.releaseTask("task-1");

        assertThat(released).extracting(TokenUsageRecord::operationName, TokenUsageRecord::inputTokens)
                .containsExactly(tuple("execute_precondition", 7), tuple("execute_test_step", 55));
        assertThat(budgetManager.releaseTask("task-1")).isEmpty();
    }

    @Test
    void releaseTask_shouldKeepTheUsageOfAnotherTask() {
        budgetManager.beginTask("task-1");
        budgetManager.consumeTokens(usage("execute_test_step", 50, 30, 20));
        budgetManager.beginTask("task-2");
        budgetManager.consumeTokens(usage("execute_test_step", 1, 1, 1));

        budgetManager.releaseTask("task-1");

        assertThat(budgetManager.releaseTask("task-2")).extracting(TokenUsageRecord::totalTokens).containsExactly(2);
    }

    @Test
    void callInTask_shouldRecordTheUsageForTheBoundTask_whenAnotherTaskIsCurrent() {
        budgetManager.beginTask("current-task");

        var result = budgetManager.callInTask("bound-task", () -> budgetManager.consumeTokens(usage("item_selection", 4, 2, 0)));

        assertThat(result.totalTokens()).isEqualTo(6);
        assertThat(budgetManager.releaseTask("bound-task")).extracting(TokenUsageRecord::totalTokens).containsExactly(6);
        assertThat(budgetManager.releaseTask("current-task")).isEmpty();
    }

    @Test
    void callInTask_shouldRecordForTheCurrentTaskAgain_whenTheActionHasReturned() {
        budgetManager.beginTask("current-task");
        budgetManager.callInTask("bound-task", () -> budgetManager.consumeTokens(usage("item_selection", 1, 0, 0)));

        budgetManager.consumeTokens(usage("item_selection", 2, 0, 0));

        assertThat(budgetManager.releaseTask("current-task")).extracting(TokenUsageRecord::inputTokens).containsExactly(2);
    }

    @Test
    void checkTokenBudget_shouldCountOnlyTheUsageOfTheBoundTask() {
        int limit = new AgentConfig().budgets().tokenBudget();
        budgetManager.callInTask("busy-task", () -> budgetManager.consumeTokens(usage("item_selection", limit + 1, 0, 0)));

        assertThatCode(() -> budgetManager.callInTask("other-task", () -> {
            budgetManager.checkTokenBudget();
            return null;
        })).doesNotThrowAnyException();
        assertThatThrownBy(() -> budgetManager.callInTask("busy-task", () -> {
            budgetManager.checkTokenBudget();
            return null;
        })).hasMessageContaining("Token budget exceeded");
    }

    @Test
    void releaseTask_shouldLoseNoUsage_whenModelCallsLandWhileReleasing() throws Exception {
        int callsPerRound = 2_000;
        for (int round = 0; round < 50; round++) {
            budgetManager.reset();
            var released = new AtomicInteger();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var calls = executor.submit(() -> budgetManager.callInTask("task-1", () -> {
                    for (int call = 0; call < callsPerRound; call++) {
                        budgetManager.consumeTokens(usage("execute_test_step", 1, 0, 0));
                    }
                    return null;
                }));
                var release = executor.submit(() -> released.set(budgetManager.releaseTask("task-1").stream()
                        .mapToInt(TokenUsageRecord::inputTokens).sum()));
                calls.get(10, TimeUnit.SECONDS);
                release.get(10, TimeUnit.SECONDS);
            }

            int remaining = budgetManager.releaseTask("task-1").stream().mapToInt(TokenUsageRecord::inputTokens).sum();
            assertThat(released.get() + remaining).as("round %d", round).isEqualTo(callsPerRound);
        }
    }

    @Test
    void reset_shouldClearDetailedUsage() {
        budgetManager.beginTask("task-1");
        budgetManager.consumeTokens(usage("execute_test_step", 50, 30, 20));
        budgetManager.reset();

        assertThat(budgetManager.releaseTask("task-1")).isEmpty();
    }

    @Test
    void checkTimeBudget_shouldNotThrow_whenTheActiveTaskWasNeverBegun() {
        var afterTheBudget = Instant.ofEpochSecond(1000).plusSeconds(budgetManager.timeBudgetSeconds + 10);
        try (MockedStatic<Instant> mockedInstant = mockStatic(Instant.class, Mockito.CALLS_REAL_METHODS)) {
            mockedInstant.when(Instant::now).thenReturn(afterTheBudget);

            assertThatCode(budgetManager::checkTimeBudget).doesNotThrowAnyException();
        }
    }

    @Test
    void checkTimeBudget_shouldMeasureEveryTaskFromItsOwnStart_andForgetAReleasedTask() {
        var start = Instant.ofEpochSecond(1000);
        try (MockedStatic<Instant> mockedInstant = mockStatic(Instant.class, Mockito.CALLS_REAL_METHODS)) {
            mockedInstant.when(Instant::now).thenReturn(start);
            budgetManager.beginTask("task-1");
            mockedInstant.when(Instant::now).thenReturn(start.plusSeconds(budgetManager.timeBudgetSeconds));
            budgetManager.beginTask("task-2");
            mockedInstant.when(Instant::now).thenReturn(start.plusSeconds(budgetManager.timeBudgetSeconds + 10));

            assertThatCode(budgetManager::checkTimeBudget).doesNotThrowAnyException();
            assertThatThrownBy(() -> budgetManager.callInTask("task-1", () -> {
                budgetManager.checkTimeBudget();
                return null;
            })).hasMessageStartingWith("Execution time budget exceeded");

            budgetManager.releaseTask("task-1");
            assertThatCode(() -> budgetManager.callInTask("task-1", () -> {
                budgetManager.checkTimeBudget();
                return null;
            })).doesNotThrowAnyException();
        }
    }

    @Test
    void checkTimeBudget_shouldNotThrow_whenNotYetActivated() {
        assertThatCode(budgetManager::checkTimeBudget).doesNotThrowAnyException();
    }

    @Test
    void checkTimeBudget_shouldThrow_whenOverLimit() {
        int limit = new AgentConfig().budgets().executionTimeBudgetSeconds();
        if (limit <= 0)
            return;

        Instant start = Instant.ofEpochSecond(1000);
        Instant later = start.plusSeconds(limit + 10);

        try (MockedStatic<Instant> mockedInstant = mockStatic(Instant.class, Mockito.CALLS_REAL_METHODS)) {
            mockedInstant.when(Instant::now).thenReturn(start);
            budgetManager.reset();
            budgetManager.beginTask("task-1");

            mockedInstant.when(Instant::now).thenReturn(later);

            assertThatThrownBy(budgetManager::checkTimeBudget)
                    .isInstanceOf(TimeBudgetExceededException.class)
                    .hasMessageContaining("Execution time budget exceeded");
        }
    }

    private static BudgetManager withTaskLimits(OptionalInt requestLimit, OptionalInt toolCallsLimit) {
        var config = Mockito.spy(new AgentConfig());
        var budgets = config.budgets();
        Mockito.doReturn(new BudgetSettings(budgets.tokenBudget(), budgets.toolCallsBudget(), budgets.executionTimeBudgetSeconds(),
                requestLimit, toolCallsLimit)).when(config).budgets();
        return new BudgetManager(config);
    }

    private static TokenUsageRecord calls(String model, int requests, int toolCalls) {
        return new TokenUsageRecord("main", "anthropic", model, model, model, null, requests, 10, 1, 0, 0, toolCalls, 5);
    }

    @Test
    void checkRequestLimit_shouldFailBeforeARequestBeyondTheLimitOfTheTask() {
        var limited = withTaskLimits(OptionalInt.of(50), OptionalInt.empty());
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 49, 0));

        assertThatCode(limited::checkRequestLimit).doesNotThrowAnyException();

        limited.consumeTokens(calls("claude", 1, 0));
        assertThatThrownBy(limited::checkRequestLimit)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Request limit exceeded: the task already made 50 of 50 requests");
    }

    @Test
    void checkToolCallLimit_shouldFail_whenTheModelsOfTheTaskAskedForMoreToolCallsThanTheLimit() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(60));
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 30, 60));

        assertThatCode(limited::checkToolCallLimit).doesNotThrowAnyException();

        limited.consumeTokens(calls("claude", 1, 1));
        assertThatThrownBy(limited::checkToolCallLimit)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Tool call limit exceeded: 61 > 60");
    }

    @Test
    void checkToolCallLimit_shouldNotCountTheCallsOfTheToolsThatEndARunWithItsResult() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(60));
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 30, 63));
        IntStream.range(0, 3).forEach(_ -> limited.consumeResultToolCall());

        assertThatCode(limited::checkToolCallLimit).doesNotThrowAnyException();

        limited.consumeTokens(calls("claude", 1, 1));
        assertThatThrownBy(limited::checkToolCallLimit)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Tool call limit exceeded: 61 > 60");
    }

    @Test
    void checkToolCallLimit_shouldCountOnlyTheResultToolCallsOfTheActiveTask_untilItIsReleased() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(30));
        limited.beginTask("other-task");
        limited.consumeResultToolCall();
        limited.beginTask("task-1");
        limited.consumeResultToolCall();
        limited.releaseTask("task-1");
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 30, 31));

        assertThatThrownBy(limited::checkToolCallLimit).hasMessage("Tool call limit exceeded: 31 > 30");
    }

    @Test
    void checkToolCallLimit_shouldAllowTwiceTheConfiguredLimit_whenTheTaskReportsActivity() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(30));
        limited.beginTask("task-1");
        limited.allowActivityReports("task-1");
        limited.consumeTokens(calls("claude", 30, 60));

        assertThatCode(limited::checkToolCallLimit).doesNotThrowAnyException();

        limited.consumeTokens(calls("claude", 1, 1));
        assertThatThrownBy(limited::checkToolCallLimit)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Tool call limit exceeded: 61 > 60");
    }

    @Test
    void checkToolCallLimit_shouldKeepTheConfiguredLimit_whenTheTaskReportsNoActivity() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(30));
        limited.allowActivityReports("reporting-task");
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 30, 31));

        assertThatThrownBy(limited::checkToolCallLimit)
                .isInstanceOf(BudgetExceededException.class)
                .hasMessage("Tool call limit exceeded: 31 > 30");
    }

    @Test
    void checkToolCallLimit_shouldKeepTheConfiguredLimit_whenTheTaskWithTheAllowanceWasReleased() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(30));
        limited.beginTask("task-1");
        limited.allowActivityReports("task-1");
        limited.releaseTask("task-1");
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 30, 31));

        assertThatThrownBy(limited::checkToolCallLimit).hasMessage("Tool call limit exceeded: 31 > 30");
    }

    @Test
    void checkToolCallLimit_shouldStayUnlimited_whenTheTaskReportsActivityWithoutALimit() {
        budgetManager.beginTask("task-1");
        budgetManager.allowActivityReports("task-1");
        budgetManager.consumeTokens(calls("claude", 10_000, 10_000));

        assertThatCode(budgetManager::checkToolCallLimit).doesNotThrowAnyException();
    }

    @Test
    void activeTaskId_shouldBeTheBoundTask_whileAnActionRunsInIt_andTheCurrentTaskOtherwise() {
        budgetManager.beginTask("current-task");

        assertThat(budgetManager.callInTask("bound-task", budgetManager::activeTaskId)).isEqualTo("bound-task");
        assertThat(budgetManager.activeTaskId()).isEqualTo("current-task");
    }

    @Test
    void callInTask_shouldPassOnTheCheckedExceptionOfTheAction() {
        assertThatThrownBy(() -> budgetManager.callInTask("task-1", () -> {
            throw new IOException("Disk full");
        })).isInstanceOf(IOException.class).hasMessage("Disk full");
    }

    @Test
    void taskLimits_shouldCountOnlyTheActiveTask() {
        var limited = withTaskLimits(OptionalInt.of(2), OptionalInt.of(2));
        limited.callInTask("other-task", () -> limited.consumeTokens(calls("claude", 5, 5)));
        limited.beginTask("task-1");
        limited.consumeTokens(calls("claude", 1, 1));

        assertThatCode(limited::checkRequestLimit).doesNotThrowAnyException();
        assertThatCode(limited::checkToolCallLimit).doesNotThrowAnyException();
    }

    @Test
    void taskLimits_shouldNotLimit_whenTheAgentSetsNone() {
        budgetManager.consumeTokens(calls("claude", 10_000, 10_000));

        assertThatCode(budgetManager::checkRequestLimit).doesNotThrowAnyException();
        assertThatCode(budgetManager::checkToolCallLimit).doesNotThrowAnyException();
    }

    @Test
    void releaseTask_shouldHandOutOneRecordPerOperationAndModelInThatOrder() {
        budgetManager.beginTask("task-1");
        budgetManager.consumeTokens(calls("model-b", 1, 0));
        budgetManager.consumeTokens(calls("model-a", 1, 0));
        budgetManager.consumeTokens(calls("model-b", 2, 3));

        assertThat(budgetManager.releaseTask("task-1"))
                .extracting(TokenUsageRecord::requestModel, TokenUsageRecord::requests, TokenUsageRecord::toolCalls)
                .containsExactly(tuple("model-a", 1, 0), tuple("model-b", 3, 3));
    }

    @Test
    void checkAllBudgets_shouldCheckTheToolCallLimitOfTheTask() {
        var limited = withTaskLimits(OptionalInt.empty(), OptionalInt.of(1));
        limited.beginTask("task-1");
        limited.consumeTokens(calls("model-a", 1, 2));

        assertThatThrownBy(limited::checkAllBudgets).hasMessage("Tool call limit exceeded: 2 > 1");
    }
}
