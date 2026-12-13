// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.TestCaseDesignRequest;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind;
import org.quaia.core.utils.AdditionalFieldsInstruction;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.agents.TaskDispatcher.TaskTimeout;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.workflows.TestCaseIndexUpdate.IndexUpdate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.quaia.core.a2a.client.A2aAgentClient.statusTextOf;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.MERGED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.RESTORED;
import static org.quaia.core.clients.jira.JiraRestClient.isIssueKey;
import static org.quaia.core.clients.jira.JiraRestClient.quotableKey;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.JsonMappers.toData;

/** The two workflows a Jira webhook starts: the review of a user story's requirements and the design of its test cases. */
@Singleton
final class JiraWorkflows implements RouteGroup {
    private static final Logger LOG = LoggerFactory.getLogger(JiraWorkflows.class);
    private static final String MESSAGE = "message";
    private static final String DESIGN_FAILED = "Test case design failed for user story %s: %s";
    private static final String DESIGN_RUNNING = "A test case design for Jira user story %s is already running.";
    private static final String SYNC_STILL_RUNNING = "a sync of the test cases of project %s has been running for more than %d minutes; "
            + "send the story again later.";
    private static final String DESIGN_TIMED_OUT = "Test case design for Jira user story %s did not finish within %d seconds and was "
            + "cancelled.";

    private final TaskDispatcher dispatcher;
    private final TaskArtifacts taskArtifacts;
    private final ErrorRecorder errors;
    private final OrchestratorConfig config;
    private final TestCaseIndexUpdate indexUpdate;
    // The orchestrator runs as one instance, so the stories whose design it handles are known here.
    private final Set<String> designedStories = ConcurrentHashMap.newKeySet();

    /** The answer to a completed design, with the keys of the published test cases in the design's order. */
    record DesignAnswer(@NotNull String message, @NotNull List<String> testCaseKeys, int reviewIterations,
                        @NotNull DesignStopReason stopReason) {
    }

    @Inject
    JiraWorkflows(@NotNull TaskDispatcher dispatcher, @NotNull TaskArtifacts taskArtifacts, @NotNull ErrorRecorder errors,
                  @NotNull OrchestratorConfig config, @NotNull TestCaseIndexUpdate indexUpdate) {
        this.dispatcher = dispatcher;
        this.taskArtifacts = taskArtifacts;
        this.errors = errors;
        this.config = config;
        this.indexUpdate = indexUpdate;
    }

    @Override
    public void register(@NotNull JavalinConfig javalin) {
        javalin.routes.post("/new-requirements-available", this::reviewRequirements);
        javalin.routes.post("/story-ready-for-test-case-generation", this::designTestCases);
    }

    private void reviewRequirements(Context context) {
        try {
            LOG.info("Received an event from Jira, requesting requirements review from an agent.");
            var storyKey = issueKeyOf(context);
            var task = dispatcher.sendText(reviewTaskTextOf(storyKey), "Review the Jira user story %s".formatted(storyKey), null);
            taskArtifacts.requireCompleted(task, "Review of the user story %s".formatted(storyKey));
            LOG.info("Received response from an agent, requirements review seems to be complete.");
            RouteGroup.answer(context, Map.of(MESSAGE, "Review of the requirements for Jira user story %s completed.".formatted(storyKey)));
        } catch (RuntimeException | Error failure) {
            throw failureOf(failure, "Requirements review failed: %s");
        }
    }

    private void designTestCases(Context context) {
        try {
            LOG.info("Received an event from Jira, requesting the test case design from an agent.");
            var storyKey = issueKeyOf(context);
            if (!designedStories.add(storyKey)) {
                throw errors.fail(CONFLICT, DESIGN_RUNNING.formatted(storyKey), null, null, null);
            }
            try {
                var result = design(storyKey);
                LOG.info("Test case design for {} saved {} test case(s) {} after {} review iteration(s), stop reason: {}; deleted {}, "
                        + "merged {}, restored {} test case(s).", storyKey, result.testCaseKeys().size(), result.testCaseKeys(),
                        result.iterations(), result.stopReason().value(), countOf(result, DELETED), countOf(result, MERGED),
                        countOf(result, RESTORED));
                RouteGroup.answer(context, new DesignAnswer("Test case design for Jira user story %s completed.".formatted(storyKey),
                        result.testCaseKeys(), result.iterations(), result.stopReason()));
            } finally {
                designedStories.remove(storyKey);
            }
        } catch (RuntimeException | Error failure) {
            throw failureOf(failure, "Test case generation workflow failed: %s");
        }
    }

    private String reviewTaskTextOf(String storyKey) {
        var taskText = "Jira user story with key %s".formatted(storyKey);
        return AdditionalFieldsInstruction.render(config).map(instruction -> "%s\n\n%s".formatted(taskText, instruction)).orElse(taskText);
    }

    private static long countOf(TestCaseDesignResult result, TestCaseChangeKind kind) {
        return result.changes().stream().filter(change -> change.change() == kind).count();
    }

    // The design agent fetches the configured additional fields in code, so its model gets no instruction to fetch them.
    private TestCaseDesignResult design(String storyKey) {
        var isIndexUpdated = updateIndex(storyKey);
        var taskDescription = "Design test cases for Jira user story %s".formatted(storyKey);
        var message = Message.builder()
                .role(ROLE_USER)
                .messageId(randomUUID().toString())
                .parts(new TextPart(taskDescription), new DataPart(toData(new TestCaseDesignRequest(storyKey, !isIndexUpdated))))
                .build();
        var limit = config.getTestCaseDesignTaskTimeout();
        var task = dispatcher.send(message, taskDescription, null,
                new TaskTimeout(limit, DESIGN_TIMED_OUT.formatted(storyKey, limit.toSeconds())));
        if (task.status().state() == TASK_STATE_FAILED) {
            throw designFailure(storyKey, statusTextOf(task.status()), task);
        }
        var artifacts = taskArtifacts.artifactsOf(task, taskDescription);
        return switch (taskArtifacts.replyOf(artifacts, taskDescription, TestCaseDesignResult.class)) {
            case AgentReply.Result(var result) -> result;
            case AgentReply.Failure(AgentExecutionError(var errorMessage)) -> throw designFailure(storyKey, errorMessage, task);
        };
    }

    private HttpFailure designFailure(String storyKey, String reason, DispatchedTask task) {
        return errors.fail(INTERNAL_SERVER_ERROR, DESIGN_FAILED.formatted(storyKey, reason), task.taskId(), task.agentId(), null);
    }

    // A design goes on against the index as it stands when the update failed; only another sync still running stops it.
    private boolean updateIndex(String storyKey) {
        var projectKey = storyKey.substring(0, storyKey.lastIndexOf('-'));
        return switch (indexUpdate.update(projectKey)) {
            case IndexUpdate.Updated() -> true;
            case IndexUpdate.NotUpdated(var reason) -> {
                LOG.warn("The test case index of project {} could not be updated before the design of {}: {}", projectKey, storyKey,
                        reason);
                yield false;
            }
            case IndexUpdate.SyncStillRunning() -> throw errors.fail(SERVICE_UNAVAILABLE, DESIGN_FAILED.formatted(storyKey,
                    SYNC_STILL_RUNNING.formatted(projectKey, TestCaseIndexUpdate.RUNNING_SYNC_WAIT.toMinutes())), null, null, null);
        };
    }

    // A failure that already carries its answer passes as it is; any other is recorded and answered with 500, an Error rethrown unchanged.
    private RuntimeException failureOf(Throwable failure, String messageTemplate) {
        if (failure instanceof HttpFailure orchestratorFailure) {
            return orchestratorFailure;
        }
        var answer = errors.fail(INTERNAL_SERVER_ERROR, messageTemplate.formatted(errorMessageOf(failure)), null, null, failure);
        if (failure instanceof Error error) {
            throw error;
        }
        return answer;
    }

    /**
     * The Jira issue key of the JSON body's {@code issueKey}, read before any agent runs.
     *
     * @throws HttpFailure with 422 when the body is malformed or its key is missing or no Jira issue key
     */
    static @NotNull String issueKeyOf(@NotNull Context context) {
        return requestBody(context, StoryWebhook.class).issueKey();
    }

    /** The body of a Jira automation webhook, which names the story. */
    record StoryWebhook(@NotNull String issueKey) {
        StoryWebhook {
            if (issueKey == null || issueKey.isEmpty()) {
                throw new IllegalArgumentException("Request has no Jira issue key in the payload.");
            }
            if (!isIssueKey(issueKey)) {
                var quoted = quotableKey(issueKey);
                throw new IllegalArgumentException("'%s' is not a Jira issue key in the format PROJ-123.".formatted(quoted));
            }
        }
    }
}
