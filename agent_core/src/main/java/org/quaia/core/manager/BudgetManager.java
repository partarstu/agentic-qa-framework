// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.manager;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.lang.ScopedValue.CallableOp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.ToIntFunction;

import static java.time.Instant.now;
import static java.util.Comparator.comparing;

/** The budget account of every task: its time from its start, its tokens, its model requests and the tool calls its models ask for. */
@Singleton
public class BudgetManager {
    private static final Logger LOG = LoggerFactory.getLogger(BudgetManager.class);
    /** Bucket used when usage is recorded outside of an A2A task, e.g. by a manual run or a test. */
    private static final String UNKNOWN_TASK_ID = "unknown";
    /** The task an agent that runs several tasks at once binds to the work it does for that task; it overrides the current task. */
    private static final ScopedValue<String> BOUND_TASK_ID = ScopedValue.newInstance();
    /** Every tool call of an agent that reports its activity may come with an activity report, which counts as a tool call too. */
    private static final int TOOL_CALLS_PER_ACTIVITY_REPORTED_CALL = 2;

    public final int timeBudgetSeconds;
    private final int tokenBudget;
    private final OptionalInt requestLimitPerTask;
    private final OptionalInt toolCallsLimitPerTask;
    /** Accumulated usage of the current run, one entry per {@code (task id, sub-agent operation, model)}. */
    private final Map<UsageKey, TokenUsageRecord> tokenUsage = new ConcurrentHashMap<>();
    private final Map<String, Instant> taskStarts = new ConcurrentHashMap<>();
    private final AtomicReference<String> currentTaskId = new AtomicReference<>(UNKNOWN_TASK_ID);
    private final Set<String> tasksReportingActivity = ConcurrentHashMap.newKeySet();
    /** The calls of the tools that end a run with its result, which the models' requested tool calls include but no limit counts. */
    private final Map<String, AtomicInteger> resultToolCallsByTask = new ConcurrentHashMap<>();
    private final ReadWriteLock usageLock = new ReentrantReadWriteLock();

    @Inject
    public BudgetManager(AgentConfig agentConfig) {
        timeBudgetSeconds = agentConfig.budgets().executionTimeBudgetSeconds();
        tokenBudget = agentConfig.budgets().tokenBudget();
        requestLimitPerTask = agentConfig.budgets().requestLimitPerTask();
        toolCallsLimitPerTask = agentConfig.budgets().toolCallsLimitPerTask();
    }

    /** Identifies the usage bucket of one sub-agent operation and model within one task. */
    private record UsageKey(String taskId, String operationName, String configuredModel) {
    }

    public void reset() {
        tokenUsage.clear();
        taskStarts.clear();
        tasksReportingActivity.clear();
        resultToolCallsByTask.clear();
        LOG.debug("Budget counters reset.");
    }

    /**
     * Binds the usage recorded from now on to the given task, so that the report of a finished task carries exactly what that task
     * spent, and starts the task's execution time.
     */
    public void beginTask(@NotNull String taskId) {
        currentTaskId.set(taskId);
        taskStarts.put(taskId, now());
    }

    /**
     * Doubles the tool-call limit of a task whose agent reports its activity, because every tool call may come with an activity report;
     * the allowance ends with {@link #releaseTask(String)}.
     */
    public void allowActivityReports(@NotNull String taskId) {
        tasksReportingActivity.add(taskId);
    }

    /**
     * Runs the action with the usage it records and the token budget it checks bound to the given task, so that tasks running at the
     * same time keep separate accounts; the binding covers only the calling thread.
     */
    public <T, X extends Throwable> T callInTask(@NotNull String taskId, @NotNull CallableOp<? extends T, X> action) throws X {
        return ScopedValue.where(BOUND_TASK_ID, taskId).call(action);
    }

    /** The task the usage recorded on the calling thread belongs to: the bound task, else the current one. */
    public @NotNull String activeTaskId() {
        return BOUND_TASK_ID.orElse(currentTaskId.get());
    }

    /**
     * Returns the task's usage, one entry per sub-agent operation and model in that order, and frees its buckets; called once per task
     * after the usage has been reported.
     */
    public List<TokenUsageRecord> releaseTask(@NotNull String taskId) {
        // Exclusive, so that no model call is added to the task's buckets between reading and removing them
        usageLock.writeLock().lock();
        try {
            var released = tokenUsage.entrySet().stream()
                    .filter(entry -> entry.getKey().taskId().equals(taskId))
                    .map(Map.Entry::getValue)
                    .sorted(comparing(TokenUsageRecord::operationName).thenComparing(TokenUsageRecord::configuredModel))
                    .toList();
            tokenUsage.keySet().removeIf(key -> key.taskId().equals(taskId));
            taskStarts.remove(taskId);
            tasksReportingActivity.remove(taskId);
            resultToolCallsByTask.remove(taskId);
            currentTaskId.compareAndSet(taskId, UNKNOWN_TASK_ID);
            return released;
        } finally {
            usageLock.writeLock().unlock();
        }
    }

    /**
     * Adds the usage of one model call to its operation's bucket within the current task and returns that operation's accumulated
     * usage.
     */
    public TokenUsageRecord consumeTokens(@NotNull TokenUsageRecord callUsage) {
        usageLock.readLock().lock();
        try {
            var key = new UsageKey(activeTaskId(), callUsage.operationName(), callUsage.configuredModel());
            return tokenUsage.merge(key, callUsage, TokenUsageRecord::plus);
        } finally {
            usageLock.readLock().unlock();
        }
    }

    /** Records a call of a tool that ends a run with its result, which the active task's tool-call limit does not count. */
    public void consumeResultToolCall() {
        usageLock.readLock().lock();
        try {
            resultToolCallsByTask.computeIfAbsent(activeTaskId(), _ -> new AtomicInteger()).incrementAndGet();
        } finally {
            usageLock.readLock().unlock();
        }
    }

    /** Fails when the active task has run longer than the budget allows since it began; a task never begun has no time limit. */
    public void checkTimeBudget() {
        var start = taskStarts.get(activeTaskId());
        if (start == null) {
            return;
        }
        long elapsedSeconds = Duration.between(start, now()).getSeconds();
        if (timeBudgetSeconds > 0 && elapsedSeconds > timeBudgetSeconds) {
            throw new TimeBudgetExceededException("Execution time budget exceeded: %ds > %ds".formatted(elapsedSeconds,
                    timeBudgetSeconds));
        }
    }

    /**
     * Fails when the active task has used more tokens than the budget allows.
     */
    public void checkTokenBudget() {
        int current = sumOfActiveTask(TokenUsageRecord::totalTokens);
        if (tokenBudget > 0 && current > tokenBudget) {
            throw new BudgetExceededException("Token budget exceeded: %d > %d".formatted(current, tokenBudget));
        }
    }

    /** Fails before a model request that the active task may no longer make, because it already made as many as its limit allows. */
    public void checkRequestLimit() {
        requestLimitPerTask.ifPresent(limit -> {
            int made = sumOfActiveTask(TokenUsageRecord::requests);
            if (made >= limit) {
                throw new BudgetExceededException("Request limit exceeded: the task already made %d of %d requests".formatted(made, limit));
            }
        });
    }

    /**
     * Fails when the models of the active task have asked for more tool calls than its limit, with its activity allowance, allows; the
     * calls of the tools that end a run with its result do not count.
     */
    public void checkToolCallLimit() {
        toolCallsLimitPerTask.ifPresent(configuredLimit -> {
            var taskId = activeTaskId();
            int limit = tasksReportingActivity.contains(taskId) ? TOOL_CALLS_PER_ACTIVITY_REPORTED_CALL * configuredLimit : configuredLimit;
            var resultToolCalls = resultToolCallsByTask.get(taskId);
            int requested = sumOfActiveTask(TokenUsageRecord::toolCalls) - (resultToolCalls == null ? 0 : resultToolCalls.get());
            if (requested > limit) {
                throw new BudgetExceededException("Tool call limit exceeded: %d > %d".formatted(requested, limit));
            }
        });
    }

    private int sumOfActiveTask(ToIntFunction<TokenUsageRecord> count) {
        var taskId = activeTaskId();
        return tokenUsage.entrySet().stream()
                .filter(entry -> entry.getKey().taskId().equals(taskId))
                .mapToInt(entry -> count.applyAsInt(entry.getValue()))
                .sum();
    }

    /** Fails when the active task has used up its time, its tokens or its tool calls. */
    public void checkAllBudgets() {
        checkTimeBudget();
        checkTokenBudget();
        checkToolCallLimit();
    }

    public static class BudgetExceededException extends RuntimeException {
        public BudgetExceededException(@NotNull String message) {
            super(message);
        }
    }

    /** The task ran out of its time, which a later run of it may not. */
    public static final class TimeBudgetExceededException extends BudgetExceededException {
        public TimeBudgetExceededException(@NotNull String message) {
            super(message);
        }
    }
}
