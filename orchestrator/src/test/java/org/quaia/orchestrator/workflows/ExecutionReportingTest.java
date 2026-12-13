// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.clients.testmanagement.ZephyrClient;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.reporting.TestReporter;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;

@Timeout(10)
class ExecutionReportingTest {
    private static final List<TestCaseRun> RESULTS = List.of(new TestCaseRun(List.of(), "TC-1", "Name", PASSED, "", List.of(), Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00Z"),
            null, null, null, null, List.of()));

    private final ZephyrClient testManagement = mock(ZephyrClient.class);
    private final TestReporter reporter = mock(TestReporter.class);
    private final ErrorRecorder errors = mock(ErrorRecorder.class);
    private final ExecutionReporting reporting = new ExecutionReporting(reporter, errors,
            InstantSource.fixed(Instant.parse("2026-11-17T13:05:02.987Z")));

    @Test
    void uploadAndReport_shouldUploadTheResultsIntoANewTestPlan_andWriteTheReport() {
        when(testManagement.createTestPlan(anyString(), anyString())).thenReturn(Optional.of("CYCLE-1"));

        var logged = loggedMessagesOf(ExecutionReporting.class,
                () -> assertThat(reporting.uploadAndReport(RESULTS, "PROJ", testManagement)).isEmpty());

        verify(testManagement).createTestPlan("PROJ", "Automated Test Execution - 2026-11-17 13:05:02");
        verify(testManagement).createTestExecutions(RESULTS, "PROJ", "CYCLE-1");
        verify(reporter).generateReport(RESULTS);
        assertThat(logged).containsExactly("Uploading 1 test execution result(s) to test management system.",
                "HTML test report generation completed.");
        verifyNoInteractions(errors);
    }

    @Test
    void uploadAndReport_shouldRecordAFailedUpload_andStillWriteTheReport() {
        var failure = new IllegalStateException("TMS down");
        when(testManagement.createTestPlan(anyString(), anyString())).thenThrow(failure);

        var failures = reporting.uploadAndReport(RESULTS, "PROJ", testManagement);

        var message = "Uploading the test execution results to the test management system failed: TMS down";
        assertThat(failures).containsExactly(message);
        verify(errors).record(message, null, null, failure);
        verify(reporter).generateReport(RESULTS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", ""})
    void uploadAndReport_shouldSkipOnlyTheUpload_whenNoTestPlanWasCreated(String testPlanKey) {
        when(testManagement.createTestPlan(anyString(), anyString())).thenReturn("none".equals(testPlanKey) ? Optional.empty()
                : Optional.of(testPlanKey));

        var failures = reporting.uploadAndReport(RESULTS, "PROJ", testManagement);

        assertThat(failures).containsExactly("No test plan was created; the upload of the test execution results was skipped.");
        verify(errors).record("No test plan was created; the upload of the test execution results was skipped.", null, null, null);
        verify(testManagement, never()).createTestExecutions(any(), anyString(), anyString());
        verify(reporter).generateReport(RESULTS);
    }

    @Test
    void uploadAndReport_shouldRecordAFailedReport() {
        when(testManagement.createTestPlan(anyString(), anyString())).thenReturn(Optional.of("CYCLE-1"));
        var failure = new IllegalStateException("allure crashed");
        doThrow(failure).when(reporter).generateReport(RESULTS);

        assertThat(reporting.uploadAndReport(RESULTS, "PROJ", testManagement))
                .containsExactly("Generating the HTML test report failed: allure crashed");
        verify(errors).record("Generating the HTML test report failed: allure crashed", null, null, failure);
    }

    @Test
    void uploadAndReport_shouldPassACancelledReportOn_withoutRecordingIt() {
        when(testManagement.createTestPlan(anyString(), anyString())).thenReturn(Optional.of("CYCLE-1"));
        doThrow(new CancellationException("cancelled")).when(reporter).generateReport(RESULTS);

        assertThatThrownBy(() -> reporting.uploadAndReport(RESULTS, "PROJ", testManagement)).isInstanceOf(CancellationException.class);
        verifyNoInteractions(errors);
    }

    @Test
    void uploadAndReport_shouldPassAnInterruptedUploadOnAsACancellation() {
        when(testManagement.createTestPlan(anyString(), anyString())).thenAnswer(_ -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted call");
        });

        try {
            assertThatThrownBy(() -> reporting.uploadAndReport(RESULTS, "PROJ", testManagement)).isInstanceOf(CancellationException.class);
        } finally {
            Thread.interrupted();
        }
        verify(errors, never()).record(anyString(), isNull(), isNull(), any());
        verifyNoInteractions(reporter);
    }

    @Test
    void uploadAndReport_shouldServeOneRunAtATime() throws Exception {
        when(testManagement.createTestPlan(anyString(), anyString())).thenReturn(Optional.of("CYCLE-1"));
        var running = new AtomicInteger();
        var mostAtOnce = new AtomicInteger();
        var firstStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(_ -> {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            firstStarted.countDown();
            release.await(5, SECONDS);
            running.decrementAndGet();
            return null;
        }).when(reporter).generateReport(RESULTS);

        var first = Thread.ofVirtual().start(() -> reporting.uploadAndReport(RESULTS, "PROJ", testManagement));
        assertThat(firstStarted.await(5, SECONDS)).isTrue();
        var second = Thread.ofVirtual().start(() -> reporting.uploadAndReport(RESULTS, "PROJ", testManagement));
        while (second.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        verify(testManagement).createTestPlan(anyString(), anyString());

        release.countDown();
        first.join(5_000);
        second.join(5_000);

        assertThat(mostAtOnce.get()).isEqualTo(1);
        verify(reporter, times(2)).generateReport(RESULTS);
    }
}
