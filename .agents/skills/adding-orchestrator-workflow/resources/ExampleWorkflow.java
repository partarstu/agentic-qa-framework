// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.util.Map;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.clients.jira.JiraRestClient.isIssueKey;
import static org.quaia.core.clients.jira.JiraRestClient.quotableKey;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.JsonMappers.toJson;
import static org.quaia.orchestrator.OrchestratorServer.RouteGroup.answer;

/** <What the workflow does and who triggers it, in one sentence>. */
@Singleton
final class ExampleWorkflow implements RouteGroup {
    static final String PATH = "/example-workflow";
    private static final Logger LOG = LoggerFactory.getLogger(ExampleWorkflow.class);

    private final TaskDispatcher dispatcher;
    private final TaskArtifacts taskArtifacts;
    private final ErrorRecorder errors;

    @Inject
    ExampleWorkflow(@NotNull TaskDispatcher dispatcher, @NotNull TaskArtifacts taskArtifacts, @NotNull ErrorRecorder errors) {
        this.dispatcher = dispatcher;
        this.taskArtifacts = taskArtifacts;
        this.errors = errors;
    }

    @Override
    public void register(@NotNull JavalinConfig config) {
        config.routes.post(PATH, this::run);
    }

    private void run(Context context) {
        try {
            var request = requestBody(context, ExampleRequest.class);
            var taskDescription = "<What the agent is asked to do, which the routing model selects it by> %s".formatted(request.issueKey());
            var task = dispatcher.sendText(toJson(request), taskDescription, null);
            var artifacts = taskArtifacts.artifactsOf(task, taskDescription);
            var result = switch (taskArtifacts.replyOf(artifacts, taskDescription, ExampleResult.class)) {
                case AgentReply.Result(var value) -> value;
                case AgentReply.Failure(AgentExecutionError(var errorMessage)) -> throw errors.fail(INTERNAL_SERVER_ERROR,
                        "<Workflow name> failed for %s: %s".formatted(request.issueKey(), errorMessage), null, null, null);
            };
            LOG.info("<Workflow name> completed for {}.", request.issueKey());
            answer(context, Map.of("message", "<Workflow name> completed.", "result", result));
        } catch (HttpFailure failure) {
            throw failure;
        } catch (RuntimeException | Error failure) {
            var answer = errors.fail(INTERNAL_SERVER_ERROR, "<Workflow name> failed: %s".formatted(errorMessageOf(failure)), null, null,
                    failure);
            if (failure instanceof Error error) {
                throw error;
            }
            throw answer;
        }
    }

    /** The request that starts the workflow, validated before any agent runs. */
    record ExampleRequest(@NotNull String issueKey) {
        ExampleRequest {
            if (issueKey == null || issueKey.isEmpty()) {
                throw new IllegalArgumentException("Request has no Jira issue key in the payload.");
            }
            if (!isIssueKey(issueKey)) {
                throw new IllegalArgumentException("'%s' is not a Jira issue key in the format PROJ-123.".formatted(quotableKey(issueKey)));
            }
        }
    }

    /** The structured result the agent answers with in its {@code agentExecutionResult} artifact. */
    record ExampleResult(@NotNull String summary) {
    }
}
