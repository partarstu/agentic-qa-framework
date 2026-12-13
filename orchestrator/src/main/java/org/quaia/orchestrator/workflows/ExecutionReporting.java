// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.reporting.TestReporter;

import java.time.InstantSource;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;

import static java.time.ZoneOffset.UTC;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;

/**
 * Uploads a run's results into a new test plan of the test management system and writes the HTML report of them, one run at a time,
 * since the report tool writes into fixed directories; each step's failure is recorded and returned, and never stops the other step.
 */
@Singleton
final class ExecutionReporting {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionReporting.class);
    private static final DateTimeFormatter PLAN_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(UTC);

    private final TestReporter reporter;
    private final ErrorRecorder errors;
    private final InstantSource clock;
    private final ReentrantLock reportLock = new ReentrantLock(true);

    @Inject
    ExecutionReporting(@NotNull TestReporter reporter, @NotNull ErrorRecorder errors) {
        this(reporter, errors, InstantSource.system());
    }

    ExecutionReporting(TestReporter reporter, ErrorRecorder errors, InstantSource clock) {
        this.reporter = reporter;
        this.errors = errors;
        this.clock = clock;
    }

    /**
     * Uploads and reports the results and returns the failure of each step that failed.
     *
     * @throws CancellationException when the calling thread is interrupted
     */
    @NotNull List<String> uploadAndReport(@NotNull List<TestCaseRun> results, @NotNull String projectKey,
                                          @NotNull TestManagementClient testManagement) {
        try {
            reportLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf("The report of the results of project %s was cancelled.".formatted(projectKey), e);
        }
        try {
            var failures = new ArrayList<String>();
            upload(results, projectKey, testManagement, failures);
            report(results, failures);
            return List.copyOf(failures);
        } finally {
            reportLock.unlock();
        }
    }

    private void upload(List<TestCaseRun> results, String projectKey, TestManagementClient testManagement, List<String> failures) {
        try {
            var testPlanName = "Automated Test Execution - %s".formatted(PLAN_TIME.format(clock.instant()));
            var testPlanKey = testManagement.createTestPlan(projectKey, testPlanName).filter(key -> !key.isEmpty());
            if (testPlanKey.isEmpty()) {
                recordFailure(failures, "No test plan was created; the upload of the test execution results was skipped.", null);
                return;
            }
            LOG.info("Uploading {} test execution result(s) to test management system.", results.size());
            testManagement.createTestExecutions(results, projectKey, testPlanKey.get());
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (RuntimeException e) {
            rethrowIfCancelled("The upload of the results of project %s".formatted(projectKey), e);
            recordFailure(failures, "Uploading the test execution results to the test management system failed: %s".formatted(
                    errorMessageOf(e)), e);
        }
    }

    private void report(List<TestCaseRun> results, List<String> failures) {
        try {
            reporter.generateReport(results);
            LOG.info("HTML test report generation completed.");
        } catch (CancellationException cancellation) {
            throw cancellation;
        } catch (RuntimeException e) {
            rethrowIfCancelled("The HTML test report", e);
            recordFailure(failures, "Generating the HTML test report failed: %s".formatted(errorMessageOf(e)), e);
        }
    }

    private void recordFailure(List<String> failures, String message, @Nullable Throwable cause) {
        errors.record(message, null, null, cause);
        failures.add(message);
    }
}
