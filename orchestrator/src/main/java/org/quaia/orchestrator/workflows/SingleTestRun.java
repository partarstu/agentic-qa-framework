// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.AgentInfo;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskArtifacts.AgentReply;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.agents.TaskDispatcher.DispatchedTask;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static java.util.Objects.requireNonNullElse;
import static java.util.UUID.randomUUID;
import static org.a2aproject.sdk.spec.Message.Role.ROLE_USER;
import static org.quaia.core.a2a.BoundedTaskExecutor.RESULT_ARTIFACT;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;

/**
 * Runs one test case on an execution agent, once per row of its data table, and completes each result the agent reported with what only
 * the orchestrator knows, naming the agent that ran it.
 */
@Singleton
final class SingleTestRun {
    private static final Logger LOG = LoggerFactory.getLogger(SingleTestRun.class);
    private static final String UNKNOWN_VERSION = "unknown";

    private final TaskDispatcher dispatcher;
    private final TaskArtifacts taskArtifacts;
    private final AgentRegistry registry;
    private final ErrorRecorder errors;
    private final OrchestratorConfig config;
    private final InstantSource clock;

    @Inject
    SingleTestRun(@NotNull TaskDispatcher dispatcher, @NotNull TaskArtifacts taskArtifacts, @NotNull AgentRegistry registry,
                  @NotNull ErrorRecorder errors, @NotNull OrchestratorConfig config) {
        this(dispatcher, taskArtifacts, registry, errors, config, InstantSource.system());
    }

    SingleTestRun(TaskDispatcher dispatcher, TaskArtifacts taskArtifacts, AgentRegistry registry, ErrorRecorder errors,
                  OrchestratorConfig config, InstantSource clock) {
        this.dispatcher = dispatcher;
        this.taskArtifacts = taskArtifacts;
        this.registry = registry;
        this.errors = errors;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Sends the test case to the agent, or to the one routing chooses when it is not pinned, once per row of its data table (once
     * without one), and returns the results in the order of the rows; a result the agent answered as an error becomes an error result.
     *
     * @throws HttpFailure           with the status of the dispatch's or the artifacts' failure, else 500 for a failed execution
     * @throws CancellationException when the calling thread is interrupted
     */
    @NotNull List<TestCaseRun> run(@NotNull String agentId, @NotNull StoredTestCase testCase, @NotNull String testType,
                                   boolean isPinnedToAgent) {
        var rows = testCase.dataTable().isEmpty() ? List.of(List.<DataEntry>of()) : testCase.dataTable();
        var runs = new ArrayList<TestCaseRun>(rows.size());
        for (var row : rows) {
            runs.add(runWith(row, agentId, testCase, testType, isPinnedToAgent));
        }
        return List.copyOf(runs);
    }

    private TestCaseRun runWith(List<DataEntry> row, String agentId, StoredTestCase testCase, String testType, boolean isPinnedToAgent) {
        var key = keyOf(testCase);
        var taskDescription = "Execution of test case %s (type: %s)".formatted(key, testType);
        var start = clock.instant();
        var task = dispatch(executionRequestOf(testCase, row), taskDescription, isPinnedToAgent ? agentId : null, key);
        var artifacts = artifactsOf(task, taskDescription, key);
        var end = clock.instant();
        var agentInfo = agentInfoOf(task.agentId());
        var resultArtifacts = artifacts.stream().filter(artifact -> RESULT_ARTIFACT.equals(artifact.name())).toList();
        AgentReply<TestCaseRun> reply;
        try {
            reply = taskArtifacts.replyOf(resultArtifacts, taskDescription, TestCaseRun.class);
        } catch (HttpFailure e) {
            LOG.error("The result of test case {} is unreadable: {}", key, e.getMessage());
            return errorRun(testCase, row, "Failed to read the test results: %s".formatted(e.getMessage()), start, end,
                    describeExecutionSystem(agentInfo), agentInfo);
        }
        var run = switch (reply) {
            case AgentReply.Result<TestCaseRun>(var reported) -> completed(reported, testCase, row, start, end, artifacts, agentInfo);
            case AgentReply.Failure<TestCaseRun>(var error) -> errorRun(testCase, row, error.errorMessage(), start, end,
                    describeExecutionSystem(agentInfo), agentInfo);
        };
        LOG.info("Executed test case {}. Status: {}", key, run.testExecutionStatus().name().toLowerCase(Locale.ROOT));
        return run;
    }

    /** The test case as an execution agent reads it: the preconditions one per line, the steps and the row of the data table. */
    static @NotNull TestCase executionRequestOf(@NotNull StoredTestCase testCase, @NotNull List<DataEntry> row) {
        var preconditions = testCase.preconditionLines().stream().map(line -> new Precondition(line, List.of())).toList();
        return new TestCase(testCase.name(), preconditions, row, testCase.steps());
    }

    /** The error result of a test case that ran into the failure with the row of its data table, at the given times. */
    static @NotNull TestCaseRun errorRun(@NotNull StoredTestCase testCase, @NotNull List<DataEntry> row, @NotNull String message,
                                         @NotNull Instant start, @NotNull Instant end, @Nullable String systemDescription,
                                         @Nullable AgentInfo agentInfo) {
        return new TestCaseRun(List.of(), keyOf(testCase), testCase.name(), ERROR, message, List.of(), start, end, systemDescription, null,
                testCase, agentInfo, row);
    }

    /** Who ran a result: the agent's card name, else its registered name, its card version, else unknown, and the test environment. */
    @NotNull AgentInfo agentInfoOf(@NotNull String agentId) {
        var card = registry.cardOf(agentId);
        return new AgentInfo(card.map(AgentCard::name).orElseGet(() -> registry.nameOf(agentId)),
                card.map(AgentCard::version).orElse(UNKNOWN_VERSION), config.getTestEnvironmentLabel());
    }

    static @NotNull String describeExecutionSystem(@NotNull AgentInfo agentInfo) {
        return "Agent: %s (version %s), Environment: %s".formatted(agentInfo.agentName(), agentInfo.agentVersion(),
                agentInfo.environment());
    }

    static @NotNull String keyOf(@NotNull StoredTestCase testCase) {
        return requireNonNullElse(testCase.key(), "");
    }

    private DispatchedTask dispatch(TestCase request, String taskDescription, @Nullable String pinnedAgentId, String key) {
        var message = Message.builder().role(ROLE_USER).messageId(randomUUID().toString())
                .parts(new DataPart(JsonMappers.toData(request))).build();
        try {
            return dispatcher.send(message, taskDescription, pinnedAgentId, null);
        } catch (HttpFailure | CancellationException passedOn) {
            throw passedOn;
        } catch (RuntimeException e) {
            rethrowIfCancelled("The execution of test case %s".formatted(key), e);
            throw executionFailure(key, e);
        }
    }

    private List<Artifact> artifactsOf(DispatchedTask task, String taskDescription, String key) {
        try {
            return taskArtifacts.artifactsOf(task, taskDescription);
        } catch (HttpFailure passedOn) {
            throw passedOn;
        } catch (RuntimeException e) {
            rethrowIfCancelled("Reading the results of test case %s".formatted(key), e);
            throw executionFailure(key, e);
        }
    }

    private HttpFailure executionFailure(String key, RuntimeException failure) {
        return errors.fail(INTERNAL_SERVER_ERROR, "Failed to execute test case %s. Error: %s".formatted(key, errorMessageOf(failure)), null,
                null, failure);
    }

    // The reported result keeps what the agent reported; the orchestrator adds what only it knows and fills what the agent left empty.
    private static TestCaseRun completed(TestCaseRun reported, StoredTestCase testCase, List<DataEntry> row, Instant start, Instant end,
                                         List<Artifact> artifacts, AgentInfo agentInfo) {
        var systemDescription = reported.systemDescription() == null || reported.systemDescription().isEmpty()
                ? describeExecutionSystem(agentInfo)
                : reported.systemDescription();
        return new TestCaseRun(reported.stepResults(), keyOf(testCase), reported.testCaseName(), reported.testExecutionStatus(),
                reported.generalErrorMessage(), TaskArtifacts.filesOf(artifacts), requireNonNullElse(reported.startTimestamp(), start),
                requireNonNullElse(reported.endTimestamp(), end), systemDescription, reported.incidentCreationResult(), testCase, agentInfo,
                row);
    }
}
