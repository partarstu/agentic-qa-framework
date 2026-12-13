// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.spec.*;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.BoundedTaskExecutor.TaskRun;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.PreconditionRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.security.SecretRegistry;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.utils.JsonMappers;

import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.quaia.core.utils.CommonUtils.isBlank;

/**
 * Executes the test case an A2A task carries as its data part and streams its progress: step and precondition results, the current
 * activity and the logs.
 */
public abstract class AbstractAgentExecutor extends BoundedTaskExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(AbstractAgentExecutor.class);

    private static final String STEP_RESULT_ARTIFACT = "testStepResult";
    private static final String PRECONDITION_RESULT_ARTIFACT = "preconditionResult";
    private static final String TEST_CASE_CONTENT = "test case";
    static final String INCOMPLETE_TEST_CASE = "The test case needs a name and at least one test step.";
    // A test case drives one screen or one test data context, and its secrets live in the process-wide SecretRegistry.
    private static final int ONE_TEST_CASE_AT_A_TIME = 1;

    private final BudgetManager budgetManager;
    private final TaskTokenUsage taskUsage;
    private final AgentConfig config;

    /** @param config the agent's configuration: the model and prices of the usage of its tasks, and the keys of the secret data */
    protected AbstractAgentExecutor(@NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics, @NotNull String agentName,
                                    @NotNull AgentConfig config) {
        super(Duration.ZERO, ONE_TEST_CASE_AT_A_TIME);
        this.budgetManager = budgetManager;
        this.taskUsage = new TaskTokenUsage(budgetManager, metrics, agentName, config.getModelName(), config.telemetry().modelPricing());
        this.config = config;
    }

    @Override
    protected void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run) {
        var taskId = context.getTaskId();
        LOG.info("Starting task {} from the queue.", taskId);
        try {
            events.startWork();
            budgetManager.beginTask(taskId);
            var testCase = testCaseOf(TaskRequest.from(taskId, requireNonNull(context.getMessage())));
            SecretRegistry.global().reset(config.getSensitiveDataKeyPattern());
            runTestCase(testCase, events, run, taskId);
        } catch (IllegalArgumentException e) {
            LOG.error("Task {} carries no test case to execute: {}", taskId, e.getMessage());
            failTask(events, run, e.getMessage());
        } catch (Exception e) {
            LOG.error("Error while processing test case execution request for task {}", taskId, e);
            failTask(events, run, "Couldn't start the task %s".formatted(taskId));
        }
    }

    private static TestCase testCaseOf(TaskRequest request) {
        var testCase = request.singleData(TestCase.class, TEST_CASE_CONTENT);
        if (isBlank(testCase.name()) || testCase.testSteps() == null || testCase.testSteps().isEmpty()
                || testCase.testSteps().stream().anyMatch(step -> step == null || isBlank(step.stepDescription()))) {
            throw new IllegalArgumentException(INCOMPLETE_TEST_CASE);
        }
        return testCase;
    }

    /** Runs the execution and turns its outcome into the task's terminal event, sending the last log chunk before it on both paths. */
    private void runTestCase(TestCase testCase, TaskEvents events, TaskRun run, String taskId) {
        // A completed or failed task accepts no further artifact, so the last log chunk goes before the terminal event.
        var logs = new TaskLogStream(events);
        TestExecutionResult result;
        try (var _ = logs.startFlushing(TaskLogStream.FLUSH_INTERVAL)) {
            result = executeTestCase(testCase, new AgentBackedStreamingEventEmitter(events, logs));
        } catch (PromptGuardException e) {
            LOG.error("The prompt guard stopped the execution of the test case.", e);
            failRun(logs, events, run, taskId, e.getMessage());
            return;
        } catch (Exception e) {
            if (run.isCancelled()) {
                LOG.info("The execution of the test case of task {} ended by its cancel: {}", taskId, e.getMessage());
            } else {
                LOG.error("Got exception during the execution of the test case.", e);
            }
            failRun(logs, events, run, taskId, "Got exception while executing the test case, no results available. " +
                    "Before re-sending please investigate the root cause based on the agent's logs.");
            return;
        }
        logs.sendLastChunk();
        emitTokenUsage(events, run, taskId);
        completeWithResult(result, events, run);
    }

    private void failRun(TaskLogStream logs, TaskEvents events, TaskRun run, String taskId, String message) {
        logs.sendLastChunk();
        emitTokenUsage(events, run, taskId);
        failTask(events, run, message);
    }

    /**
     * Reports the task's usage, one entry per sub-agent operation, before the terminal event and frees its usage buckets even
     * when the report cannot be emitted.
     */
    private void emitTokenUsage(TaskEvents events, TaskRun run, String taskId) {
        var usage = taskUsage.release(taskId);
        if (!run.isCancelled()) {
            taskUsage.emit(events, taskId, usage);
        }
    }

    /**
     * Ends the task with one {@link TestCaseRun} artifact holding the whole result, the logs file and the agent's end-of-test parts,
     * since the parts streamed with each step already reached the task; a non-streaming caller reads the whole result from it.
     */
    private void completeWithResult(TestExecutionResult result, TaskEvents events, TaskRun run) {
        if (run.isCancelled()) {
            LOG.info("Skipping result completion because the task was cancelled.");
            return;
        }
        try {
            // Last sink before the result leaves the agent: any secret that reached a step result, an error message or
            // a captured log line is replaced by its placeholder.
            String resultJson = SecretRegistry.global().redact(JsonMappers.toJson(TestCaseRun.of(result)));
            List<Part<?>> parts = new ArrayList<>();
            parts.add(new TextPart(resultJson));
            parts.addAll(buildFinalArtifactParts(result));
            parts.add(logsFile(result));
            events.artifact(RESULT_ARTIFACT, parts);
            LOG.info("Completing test execution with the consolidated result: {}", resultJson);
            events.complete(resultJson);
        } catch (Exception e) {
            LOG.error("Got exception while finalizing the result for the test case '{}'", result.testCaseName(), e);
            failTask(events, run, "Got exception while finalizing the test result. " +
                    "Before re-sending please investigate the root cause based on the agent's logs.");
        }
    }

    private static Part<?> logsFile(TestExecutionResult result) {
        var fileName = "execution_logs_%s.log".formatted(result.testCaseName().replaceAll("\\s", "_").toLowerCase(Locale.ROOT));
        return TaskEvents.textFile("text/plain", fileName, String.join("\n", result.logs()));
    }

    /** Executes the test case, streaming its progress through the emitter as the execution advances. */
    protected abstract @NotNull TestExecutionResult executeTestCase(@NotNull TestCase testCase, @NotNull StreamingEventEmitter eventEmitter);

    /**
     * Builds the agent-specific artifact parts streamed alongside a single step result (e.g. a UI screenshot).
     * The default implementation contributes nothing.
     */
    protected List<Part<?>> buildStepArtifactParts(TestStepResult stepResult) {
        return List.of();
    }

    /**
     * Builds the agent-specific artifact parts streamed with the terminal completion event (e.g. an end-of-test
     * screenshot). The default implementation contributes nothing.
     */
    protected List<Part<?>> buildFinalArtifactParts(TestExecutionResult result) {
        return List.of();
    }

    private static void failTask(TaskEvents events, TaskRun run, String message) {
        if (run.isCancelled()) {
            LOG.info("Skipping task failure because the task was cancelled.");
            return;
        }
        events.fail(message);
    }

    /**
     * {@link StreamingEventEmitter} that publishes incremental progress as the task's events. Step results ({@link StepRun}) and
     * precondition results ({@link PreconditionRun}) are streamed as artifacts (a JSON part plus any agent-specific parts), the current
     * activity as {@code WORKING} status updates, and log lines through the task's log stream.
     */
    private final class AgentBackedStreamingEventEmitter implements StreamingEventEmitter {
        private final TaskEvents events;
        private final TaskLogStream logs;

        private AgentBackedStreamingEventEmitter(TaskEvents events, TaskLogStream logs) {
            this.events = events;
            this.logs = logs;
        }

        @Override
        public void emitStepStarted(@NotNull TestStep step) {
            emitActivity(new ExecutionActivity(ExecutionActivity.ActivityType.TEST_STEP, step.stepDescription()));
        }

        @Override
        public void emitPreconditionStarted(@NotNull String precondition) {
            emitActivity(new ExecutionActivity(ExecutionActivity.ActivityType.PRECONDITION, precondition));
        }

        /**
         * Streams the currently-executing item as the message of a {@code working} status update, so observers see what
         * is being executed right now (as opposed to the result artifacts, which describe what has already completed).
         */
        private void emitActivity(ExecutionActivity activity) {
            // The consumer (e.g. the orchestrator dashboard) renders the working-status message verbatim as the
            // "currently executing" line, so it must be a human-readable sentence rather than serialized JSON.
            String description = switch (activity.activityType()) {
                case TEST_STEP -> "Executing test step: %s".formatted(activity.description());
                case PRECONDITION -> "Handling precondition: %s".formatted(activity.description());
            };
            events.workingStatus(description);
        }

        @Override
        public void emitStatus(@NotNull String message) {
            events.workingStatus(message);
        }

        @Override
        public void emitStepResult(@NotNull TestStepResult stepResult) {
            emitArtifact(STEP_RESULT_ARTIFACT, () -> {
                List<Part<?>> parts = new ArrayList<>();
                parts.add(new TextPart(redactedJson(StepRun.of(stepResult))));
                parts.addAll(buildStepArtifactParts(stepResult));
                return parts;
            });
        }

        @Override
        public void emitPreconditionResult(@NotNull PreconditionResult preconditionResult) {
            emitArtifact(PRECONDITION_RESULT_ARTIFACT, () -> List.of(new TextPart(redactedJson(PreconditionRun.of(preconditionResult)))));
        }

        @Override
        public void emitLog(@NotNull String logLine) {
            logs.add(logLine);
        }

        // A result that cannot be streamed must not fail the execution, which still reports it with the final result.
        private void emitArtifact(String artifactName, Supplier<List<Part<?>>> parts) {
            try {
                events.artifact(artifactName, parts.get());
            } catch (Exception e) {
                String warning = "Failed to stream the artifact '%s' to the caller.".formatted(artifactName);
                LOG.warn(warning, e);
            }
        }

        private static String redactedJson(Object value) {
            return SecretRegistry.global().redact(JsonMappers.toJson(value));
        }
    }

    /**
     * Identifies the test step or precondition that is about to be executed. It is streamed as the message of a
     * {@code working} task status update right before the item runs, so that an observing client (e.g. a live dashboard)
     * can show what is currently being executed.
     *
     * @param activityType the kind of item being executed, either {@link ActivityType#TEST_STEP} or {@link ActivityType#PRECONDITION}
     * @param description   the human-readable description of the item being executed
     */
    record ExecutionActivity(@NotNull ActivityType activityType, @NotNull String description) {
        enum ActivityType {
            @JsonProperty("testStep")
            TEST_STEP,
            @JsonProperty("precondition")
            PRECONDITION
        }
    }
}
