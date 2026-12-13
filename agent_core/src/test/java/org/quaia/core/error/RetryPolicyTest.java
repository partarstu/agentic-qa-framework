// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.error;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.error.RetryPolicy.Outcome.Done;
import org.quaia.core.error.RetryPolicy.Outcome.Retryable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

import java.util.concurrent.atomic.AtomicInteger;

class RetryPolicyTest {
    private static final String LOGGER_NAME = "RetryPolicyTest.caller";
    private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);

    @Test
    void delayBeforeRetry_shouldGrowByTheMultiplier_whenNoBoundIsSet() {
        var policy = new RetryPolicy(5, 1_000, 0, 2);

        assertThat(policy.delayBeforeRetry(0)).isEqualTo(1_000);
        assertThat(policy.delayBeforeRetry(3)).isEqualTo(8_000);
    }

    @Test
    void delayBeforeRetry_shouldNeverExceedTheMaximumDelay() {
        var policy = new RetryPolicy(10, 1_000, 0, 2, 32_000, 0);

        assertThat(policy.delayBeforeRetry(4)).isEqualTo(16_000);
        assertThat(policy.delayBeforeRetry(5)).isEqualTo(32_000);
        assertThat(policy.delayBeforeRetry(9)).isEqualTo(32_000);
    }

    @RepeatedTest(20)
    void delayBeforeRetry_shouldAddAJitterWithinItsBound_andStayWithinTheMaximumDelay() {
        var policy = new RetryPolicy(2, 1_000, 0, 2, 30_000, 500);

        assertThat(policy.delayBeforeRetry(1)).isBetween(2_000L, 2_500L);
        assertThat(new RetryPolicy(2, 1_000, 0, 2, 1_200, 500).delayBeforeRetry(0)).isBetween(1_000L, 1_200L);
    }

    @Test
    void constructor_shouldReject_whenTheMaximumDelayOrTheJitterIsNegative() {
        assertThatThrownBy(() -> new RetryPolicy(1, 0, 0, 1, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(1, 0, 0, 1, 0, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void run_shouldReturnTheValue_withoutAWarning_whenTheFirstAttemptIsDone() {
        var attempts = new AtomicInteger();

        var messages = loggedMessagesOf(LOGGER_NAME, () -> assertThat(runQuietly(new RetryPolicy(3, 0, 0), () -> {
            attempts.incrementAndGet();
            return new Done<>("value");
        })).isEqualTo("value"));

        assertThat(attempts).hasValue(1);
        assertThat(messages).isEmpty();
    }

    @Test
    void run_shouldRetryWithAWarningOnTheCallersLogger_untilAnAttemptIsDone() {
        var attempts = new AtomicInteger();

        var messages = loggedMessagesOf(LOGGER_NAME, () -> assertThat(runQuietly(new RetryPolicy(3, 1, 0, 2), () ->
                attempts.incrementAndGet() < 3 ? new Retryable<>("Service failed", () -> "gave up") : new Done<>("value")))
                .isEqualTo("value"));

        assertThat(attempts).hasValue(3);
        assertThat(messages).containsExactly("Service failed (attempt 1/4), retrying in 1 ms",
                "Service failed (attempt 2/4), retrying in 2 ms");
    }

    @Test
    void run_shouldGiveUp_afterTheFirstAttemptAndMaxRetriesMore() {
        var attempts = new AtomicInteger();

        var result = runQuietly(new RetryPolicy(2, 0, 0), () -> {
            int attempt = attempts.incrementAndGet();
            return new Retryable<>("Service failed", () -> "gave up after %d".formatted(attempt));
        });

        assertThat(result).isEqualTo("gave up after 3");
        assertThat(attempts).hasValue(3);
    }

    @Test
    void run_shouldPassTheExceptionOfTheGiveUpOn() {
        var failure = new IllegalStateException("unreachable");

        assertThatThrownBy(() -> new RetryPolicy(0, 0, 0).run(LOG, () -> new Retryable<String>("Service failed", () -> {
            throw failure;
        }))).isSameAs(failure);
    }

    @Test
    void run_shouldWaitTheDelayTheFailureAsksFor_insteadOfThePolicys() {
        var attempts = new AtomicInteger();

        var messages = loggedMessagesOf(LOGGER_NAME, () -> runQuietly(new RetryPolicy(1, 60_000, 0), () ->
                attempts.incrementAndGet() == 1 ? new Retryable<>("Service failed", 3L, () -> "gave up") : new Done<>("value")));

        assertThat(messages).containsExactly("Service failed (attempt 1/2), retrying in 3 ms");
    }

    @Test
    void run_shouldStartNoRetry_thatWouldEndAfterTheTimeLimit() {
        var attempts = new AtomicInteger();

        var result = runQuietly(new RetryPolicy(5, 1_000, 500), () -> {
            attempts.incrementAndGet();
            return new Retryable<>("Service failed", () -> "gave up");
        });

        assertThat(result).isEqualTo("gave up");
        assertThat(attempts).hasValue(1);
    }

    @Test
    void run_shouldSetNoTimeLimit_whenTheTimeoutIsNotPositive() {
        var attempts = new AtomicInteger();

        runQuietly(new RetryPolicy(2, 1, 0), () -> {
            attempts.incrementAndGet();
            return new Retryable<>("Service failed", () -> "gave up");
        });

        assertThat(attempts).hasValue(3);
    }

    @Test
    void run_shouldThrowTheInterruption_whenTheWaitBeforeARetryIsInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> new RetryPolicy(1, 1_000, 0).run(LOG, () -> new Retryable<>("Service failed", () -> "gave up")))
                    .isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted();
        }
    }

    private static <T> T runQuietly(RetryPolicy policy, RetryPolicy.Attempt<T> attempt) {
        try {
            return policy.run(LOG, attempt);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
