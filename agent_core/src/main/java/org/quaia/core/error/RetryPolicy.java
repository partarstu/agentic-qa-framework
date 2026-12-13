// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.error;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.quaia.core.error.RetryPolicy.Outcome.Done;
import org.quaia.core.error.RetryPolicy.Outcome.Retryable;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * Configuration for retry logic, and the one loop that applies it to every retried operation.
 *
 * @param maxRetries        Maximum number of retries after the first attempt.
 * @param delayMillis       Delay before the first retry in milliseconds.
 * @param timeoutMillis     Total time of the operation including retries, after which no retry starts; 0 or less sets no limit.
 * @param backoffMultiplier Factor by which each further retry waits longer than the one before; 1 keeps the delay fixed.
 * @param maxDelayMillis    Upper bound of every delay, the jitter included.
 * @param maxJitterMillis   Upper bound of the random time added to every delay, so that clients failing together do not retry together.
 */
public record RetryPolicy(int maxRetries, long delayMillis, long timeoutMillis, double backoffMultiplier, long maxDelayMillis,
                          long maxJitterMillis) {

    public RetryPolicy {
        if (backoffMultiplier < 1) {
            throw new IllegalArgumentException("The backoff multiplier must be at least 1, but is %s".formatted(backoffMultiplier));
        }
        if (maxDelayMillis < 0 || maxJitterMillis < 0) {
            throw new IllegalArgumentException("The maximum delay (%d ms) and jitter (%d ms) must not be negative"
                    .formatted(maxDelayMillis, maxJitterMillis));
        }
    }

    /** A policy whose delays grow by the multiplier without a bound and without jitter. */
    public RetryPolicy(int maxRetries, long delayMillis, long timeoutMillis, double backoffMultiplier) {
        this(maxRetries, delayMillis, timeoutMillis, backoffMultiplier, Long.MAX_VALUE, 0);
    }

    /** A policy that waits the same delay before every retry. */
    public RetryPolicy(int maxRetries, long delayMillis, long timeoutMillis) {
        this(maxRetries, delayMillis, timeoutMillis, 1);
    }

    /** The delay before the retry with the given zero-based index. */
    public long delayBeforeRetry(int retryIndex) {
        double backoff = delayMillis * Math.pow(backoffMultiplier, retryIndex);
        long jitter = maxJitterMillis == 0 ? 0 : ThreadLocalRandom.current().nextLong(maxJitterMillis + 1);
        return (long) Math.min(backoff + jitter, maxDelayMillis);
    }

    /**
     * Runs the attempt until it is done, running it again after a retryable outcome while retries are left and the next one would start
     * within the time limit, each after its delay and a warning on the caller's logger.
     *
     * @return the value of the attempt that was done, or what the last retryable outcome gives up with
     * @throws InterruptedException when the wait before a retry is interrupted
     */
    public <T> T run(@NotNull Logger log, @NotNull Attempt<T> attempt) throws InterruptedException {
        long start = System.nanoTime();
        for (int retry = 0; ; retry++) {
            switch (attempt.run()) {
                case Done<T>(var value) -> {
                    return value;
                }
                case Retryable<T>(var reason, var requestedDelayMillis, var giveUp) -> {
                    long delay = requestedDelayMillis == null ? delayBeforeRetry(retry) : requestedDelayMillis;
                    if (retry >= maxRetries || isOutOfTime(start, delay)) {
                        return giveUp.get();
                    }
                    log.warn("{} (attempt {}/{}), retrying in {} ms", reason, retry + 1, maxRetries + 1L, delay);
                    Thread.sleep(delay);
                }
            }
        }
    }

    private boolean isOutOfTime(long startNanos, long delayMillis) {
        return timeoutMillis > 0 && NANOSECONDS.toMillis(System.nanoTime() - startNanos) + delayMillis >= timeoutMillis;
    }

    /** One run of a retried operation. */
    @FunctionalInterface
    public interface Attempt<T> {
        @NotNull Outcome<T> run() throws InterruptedException;
    }

    /** How one attempt ended. */
    public sealed interface Outcome<T> {

        /** The attempt's final value, which ends the retries. */
        record Done<T>(T value) implements Outcome<T> {
        }

        /**
         * A failure that another attempt may not have.
         *
         * @param reason      what failed, the start of the warning before the retry
         * @param delayMillis the delay the failure asks for instead of the policy's, e.g. a service's {@code Retry-After}; {@code null}
         *                    for the policy's
         * @param giveUp      what the operation ends with when no retry is left: a value, or an exception it throws
         */
        record Retryable<T>(@NotNull String reason, @Nullable Long delayMillis, @NotNull Supplier<T> giveUp) implements Outcome<T> {
            /** A failure that waits the policy's delay. */
            public Retryable(@NotNull String reason, @NotNull Supplier<T> giveUp) {
                this(reason, null, giveUp);
            }
        }
    }
}
