// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import io.javalin.config.JavalinConfig;
import io.javalin.http.ContentType;
import io.javalin.http.Context;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseType;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.JsonMappers;
import org.quaia.core.utils.TaskContext;
import org.quaia.orchestrator.OrchestratorServer.RouteGroup;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.AgentRouter;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.workflows.ExecutionWorkflow.ProjectRunAnswer.Completed;
import org.quaia.orchestrator.workflows.ExecutionWorkflow.ProjectRunAnswer.NothingRan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import static io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static io.javalin.http.HttpStatus.NOT_FOUND;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toUnmodifiableSet;
import static org.quaia.core.JavalinAppFactory.requestBody;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.quotedList;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.orchestrator.agents.AgentRegistry.hostOf;
import static org.quaia.orchestrator.workflows.SingleTestRun.keyOf;

/**
 * The execution of a project's automated test cases, grouped by their test type, with incidents for the failed ones, the upload of
 * the results and their report, one run at a time; and the manual execution of one test case on a chosen agent.
 */
@Singleton
final class ExecutionWorkflow implements RouteGroup {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionWorkflow.class);
    static final String AUTOMATED_LABEL = "automated";
    private static final String MANUAL_TEST_TYPE = "manual";
    private static final Set<String> TEST_TYPE_LABELS = Arrays.stream(TestCaseType.values()).map(TestCaseType::label)
            .collect(toUnmodifiableSet());

    private final Provider<TestManagementClient> testManagement;
    private final AgentRouter router;
    private final AgentRegistry registry;
    private final TestGroupRun groupRun;
    private final SingleTestRun singleTestRun;
    private final IncidentRequests incidents;
    private final ExecutionReporting reporting;
    private final ErrorRecorder errors;
    private final BudgetManager budgetManager;
    private final ReentrantLock executionLock = new ReentrantLock(true);

    record ProjectExecutionRequest(@NotNull String projectKey) {
        ProjectExecutionRequest {
            requireNonNull(projectKey, "projectKey is required");
        }
    }

    /** A test case to execute on the chosen agent: an Xray key ({@code PROJ-42}) or a Zephyr Scale one ({@code PROJ-T42}). */
    record ManualTestExecutionRequest(@NotNull String testCaseKey, @NotNull String agentId) {
        private static final Pattern TEST_CASE_KEY = Pattern.compile("[A-Z][A-Z0-9_]*-T?\\p{Nd}+");
        private static final int MAX_LENGTH = 100;

        ManualTestExecutionRequest {
            requireLength(testCaseKey, "testCaseKey");
            if (!TEST_CASE_KEY.matcher(testCaseKey).matches()) {
                throw new IllegalArgumentException("testCaseKey must be a test case key such as PROJ-42 or PROJ-T42");
            }
            requireLength(agentId, "agentId");
        }

        private static void requireLength(@Nullable String value, String field) {
            requireNonNull(value, "%s is required".formatted(field));
            var length = value.codePointCount(0, value.length());
            if (length < 1 || length > MAX_LENGTH) {
                throw new IllegalArgumentException("%s must have 1 to %d characters".formatted(field, MAX_LENGTH));
            }
        }
    }

    // The answer of a project run: that nothing ran, or how many ran with the failures of their upload and report.
    sealed interface ProjectRunAnswer {
        record NothingRan(@NotNull String message) implements ProjectRunAnswer {
        }

        record Completed(@NotNull String message, @NotNull List<String> reportingFailures) implements ProjectRunAnswer {
        }
    }

    // The agents chosen for a label, or the failure of their selection.
    private record Selection(@NotNull String label, @NotNull List<String> agentIds, @Nullable RuntimeException failure) {
    }

    @Inject
    ExecutionWorkflow(@NotNull Provider<TestManagementClient> testManagement, @NotNull AgentRouter router, @NotNull AgentRegistry registry,
                      @NotNull TestGroupRun groupRun, @NotNull SingleTestRun singleTestRun, @NotNull IncidentRequests incidents,
                      @NotNull ExecutionReporting reporting, @NotNull ErrorRecorder errors, @NotNull BudgetManager budgetManager) {
        this.testManagement = testManagement;
        this.router = router;
        this.registry = registry;
        this.groupRun = groupRun;
        this.singleTestRun = singleTestRun;
        this.incidents = incidents;
        this.reporting = reporting;
        this.errors = errors;
        this.budgetManager = budgetManager;
    }

    @Override
    public void register(@NotNull JavalinConfig config) {
        config.routes.post("/execute-tests", context -> {
            var request = requestBody(context, ProjectExecutionRequest.class);
            RouteGroup.answer(context, executeExclusively(request.projectKey()));
        });
        config.routes.post("/execute-test", this::executeManually);
    }

    /** Executes the project's test cases as {@link #executeProject} does, once no other run is in progress. */
    @NotNull ProjectRunAnswer executeExclusively(@NotNull String projectKey) {
        try {
            executionLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The execution of the tests of project %s was cancelled.".formatted(projectKey), e);
        }
        try {
            return executeProject(projectKey);
        } finally {
            executionLock.unlock();
        }
    }

    /**
     * Executes the project's test cases that are ready for execution and labelled automated, and answers how many ran.
     *
     * @throws HttpFailure   with 500 when the test cases cannot be fetched
     * @throws CancellationException when the calling thread is interrupted
     */
    @NotNull ProjectRunAnswer executeProject(@NotNull String projectKey) {
        LOG.info("Received request to execute automated tests for project '{}'.", projectKey);
        var testManagementClient = testManagement.get();
        var testCases = automatedTestCasesOf(testManagementClient, projectKey);
        if (testCases.isEmpty()) {
            LOG.info("No test cases ready for execution found for project {}.", projectKey);
            return new NothingRan("No test cases found to execute.");
        }
        LOG.info("Retrieved {} test cases for automatic execution, grouping them by labels and requesting execution for each group.",
                testCases.size());
        var testCasesByType = groupedByType(testCases);
        if (testCasesByType.isEmpty()) {
            LOG.info("No tests found which can be automated based on the label.");
            return new NothingRan("No test cases with '%s' label found.".formatted(AUTOMATED_LABEL));
        }
        var executed = execute(testCasesByType);
        LOG.info("Collected execution results for {} test cases.", executed.size());
        LOG.info("Processing failed tests for incident creation.");
        var results = incidents.requestFor(executed, projectKey);
        List<String> reportingFailures = List.of();
        if (!results.isEmpty()) {
            LOG.info("Generating test execution report based on all execution results.");
            reportingFailures = reporting.uploadAndReport(results, projectKey, testManagementClient);
        }
        var message = "Test execution completed for project %s. Ran %d tests.".formatted(projectKey, results.size());
        return new Completed(message, reportingFailures);
    }

    private void executeManually(Context context) {
        var request = requestBody(context, ManualTestExecutionRequest.class);
        StoredTestCase testCase;
        try {
            testCase = testManagement.get().testCaseByKey(request.testCaseKey());
        } catch (TestCaseNotFoundException e) {
            throw errors.fail(NOT_FOUND, errorMessageOf(e), null, null, e);
        }
        var runs = singleTestRun.run(request.agentId(), testCase, MANUAL_TEST_TYPE, true);
        context.contentType(ContentType.APPLICATION_JSON).result(JsonMappers.toJson(runs));
    }

    private List<StoredTestCase> automatedTestCasesOf(TestManagementClient testManagementClient, String projectKey) {
        try {
            return testManagementClient.readyForExecutionByLabel(projectKey, List.of(AUTOMATED_LABEL))
                    .getOrDefault(AUTOMATED_LABEL, List.of());
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (RuntimeException e) {
            rethrowIfCancelled("Fetching the test cases of project %s".formatted(projectKey), e);
            var message = "Failed to fetch test cases for project %s: %s".formatted(projectKey, errorMessageOf(e));
            throw errors.fail(INTERNAL_SERVER_ERROR, message, null, null, e);
        }
    }

    // A test case joins the group of every test-type label it carries, the groups in the order their labels first appear.
    private static SequencedMap<String, List<StoredTestCase>> groupedByType(List<StoredTestCase> testCases) {
        var testCasesByType = new LinkedHashMap<String, List<StoredTestCase>>();
        for (var testCase : testCases) {
            var typeLabels = testCase.labels().stream().filter(TEST_TYPE_LABELS::contains).toList();
            if (typeLabels.isEmpty()) {
                LOG.warn("Skipping test case {}: no recognized test-type label.", keyOf(testCase));
            }
            for (var label : typeLabels) {
                testCasesByType.computeIfAbsent(label, _ -> new ArrayList<>()).add(testCase);
            }
        }
        return testCasesByType;
    }

    private List<TestCaseRun> execute(SequencedMap<String, List<StoredTestCase>> testCasesByType) {
        var agentsByLabel = selectAgents(List.copyOf(testCasesByType.keySet()));
        var executableGroups = new ArrayList<Entry<String, List<StoredTestCase>>>();
        for (var group : testCasesByType.entrySet()) {
            if (agentsByLabel.get(group.getKey()).isEmpty()) {
                LOG.warn("Skipping execution of test cases for label '{}' as no suitable agents were found.", group.getKey());
            } else {
                executableGroups.add(group);
            }
        }
        var resultsByGroup = TaskContext.capture(budgetManager).runForEachToTheEnd(executableGroups,
                group -> groupRun.run(group.getKey(), group.getValue(), agentsByLabel.get(group.getKey())));
        return resultsByGroup.stream().flatMap(List::stream).toList();
    }

    private Map<String, List<String>> selectAgents(List<String> labels) {
        var agentsByLabel = new LinkedHashMap<String, List<String>>();
        if (registry.isEmpty()) {
            LOG.warn("Agent registry is empty. Cannot select any execution agents.");
            labels.forEach(label -> agentsByLabel.put(label, List.of()));
            return agentsByLabel;
        }
        var selections = TaskContext.capture(budgetManager).runForEachToTheEnd(labels, this::selectionFor);
        for (var selection : selections) {
            var label = selection.label();
            if (selection.failure() != null) {
                LOG.error("Failed to select agents for label '{}': {}", label, errorMessageOf(selection.failure()));
            } else if (selection.agentIds().isEmpty()) {
                LOG.warn("No suitable agents found for label '{}'.", label);
            } else {
                var hosts = selection.agentIds().stream().map(agentId -> hostOf(registry.cardOf(agentId).orElse(null))).toList();
                LOG.info("Selected agent(s) {} on host(s) {} for label '{}'.", quotedList(selection.agentIds()), quotedList(hosts), label);
            }
            agentsByLabel.put(label, selection.agentIds());
        }
        return agentsByLabel;
    }

    private Selection selectionFor(String label) {
        try {
            return new Selection(label, router.selectAll("Execute tests having the following label: %s".formatted(label)), null);
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (RuntimeException e) {
            rethrowIfCancelled("The selection of the agents for label '%s'".formatted(label), e);
            return new Selection(label, List.of(), e);
        }
    }
}
