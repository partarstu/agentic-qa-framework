// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.a2a.AgentTaskExecutor.AgentExecutionError;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.IncidentInput;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.utils.TaskContext;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.orchestrator.workflows.SingleTestRun.keyOf;

/** Asks the incident creation agent for an incident of every failed or erroneous test case result, all at the same time. */
@Singleton
final class IncidentRequests {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentRequests.class);
    private static final Set<TestExecutionStatus> INCIDENT_STATUSES = EnumSet.of(FAILED, ERROR);

    private final TaskDispatcher dispatcher;
    private final TaskArtifacts taskArtifacts;
    private final ErrorRecorder errors;
    private final OrchestratorConfig config;
    private final BudgetManager budgetManager;

    @Inject
    IncidentRequests(@NotNull TaskDispatcher dispatcher, @NotNull TaskArtifacts taskArtifacts, @NotNull ErrorRecorder errors,
                     @NotNull OrchestratorConfig config, @NotNull BudgetManager budgetManager) {
        this.dispatcher = dispatcher;
        this.taskArtifacts = taskArtifacts;
        this.errors = errors;
        this.config = config;
        this.budgetManager = budgetManager;
    }

    /**
     * Returns the results in their order, each failed or erroneous one with the incident created for it; a result whose incident could
     * not be created stays as it was.
     *
     * @throws CancellationException when the calling thread is interrupted; every request is cancelled
     */
    @NotNull List<TestCaseRun> requestFor(@NotNull List<TestCaseRun> results, @NotNull String projectKey) {
        var failedResults = results.stream().filter(result -> INCIDENT_STATUSES.contains(result.testExecutionStatus())).toList();
        if (failedResults.isEmpty()) {
            LOG.info("No failed tests found. Skipping incident creation.");
            return results;
        }
        LOG.info("Found {} failed test(s). Creating incidents in parallel.", failedResults.size());
        var withIncidents = TaskContext.capture(budgetManager).runForEachToTheEnd(failedResults, result -> withIncident(result, projectKey))
                .iterator();
        var updated = new ArrayList<TestCaseRun>(results.size());
        for (var result : results) {
            updated.add(INCIDENT_STATUSES.contains(result.testExecutionStatus()) ? withIncidents.next() : result);
        }
        return List.copyOf(updated);
    }

    private TestCaseRun withIncident(TestCaseRun result, String projectKey) {
        var key = result.testCaseKey();
        LOG.info("Test case {} failed. Initiating incident creation.", key);
        try {
            var input = new IncidentInput(projectKey, result.testCase(), result.generalErrorMessage(), result.stepResults(),
                    result.startTimestamp(), result.dataRow(), result.systemDescription(), config.getIssuePriorityFieldId());
            var incident = request(input, result.artifacts());
            LOG.info("Incident creation completed for test case {}. Incident key: {}", key,
                    incident.map(created -> created.incidentKey()).orElse("N/A"));
            return result.withIncidentCreationResult(incident.orElse(null));
        } catch (BudgetExceededException budgetExceeded) {
            throw budgetExceeded;
        } catch (RuntimeException e) {
            // An interrupted request can fail like any other, but it is the cancellation of the whole fan-out.
            if (e instanceof CancellationException || Thread.currentThread().isInterrupted()) {
                var message = "Incident creation for test case %s was cancelled.".formatted(key);
                var cancellation = e instanceof CancellationException cancelled ? cancelled : cancellationOf(message, e);
                errors.record(message, null, null, cancellation);
                throw cancellation;
            }
            errors.record("Failed to create incident for test case %s.".formatted(key), null, null, e);
            return result;
        }
    }

    // The agent gets the input as JSON text, then every file of the result as a file part.
    private Optional<IncidentCreationResult> request(IncidentInput input, List<FileArtifact> files) {
        var key = keyOf(input.testCase());
        var parts = new ArrayList<Part<?>>(files.size() + 1);
        parts.add(new TextPart(input.toJson()));
        for (var file : files) {
            parts.add(new FilePart(new FileWithBytes(file.mediaType(), file.name(), Base64.getEncoder().encodeToString(file.content()))));
            LOG.info("Adding artifact '{}' as file part to incident creation message", file.name());
        }
        var message = Message.builder().role(ROLE_USER).messageId(randomUUID().toString()).parts(parts).build();
        var task = dispatcher.send(message, "Create incident report for test case %s".formatted(key), null, null);
        var taskDescription = "Incident creation for test case %s".formatted(key);
        var artifacts = taskArtifacts.artifactsOf(task, taskDescription);
        return switch (taskArtifacts.replyOf(artifacts, taskDescription, IncidentCreationResult.class)) {
            case AgentReply.Result(var incident) -> Optional.of(incident);
            case AgentReply.Failure(AgentExecutionError(var errorMessage)) -> {
                LOG.error("Incident creation failed for test case {}: {}", key, errorMessage);
                yield Optional.empty();
            }
        };
    }
}
