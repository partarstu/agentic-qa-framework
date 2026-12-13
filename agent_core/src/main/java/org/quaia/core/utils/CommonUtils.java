// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.exceptions.PromptGuardException;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkArgument;
import static java.lang.Thread.currentThread;
import static java.nio.file.Files.isDirectory;
import static java.time.Instant.now;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.Optional.empty;
import static java.util.Optional.of;
import static java.util.Optional.ofNullable;
import static java.util.stream.Collectors.joining;

public class CommonUtils {
    private static final Logger LOG = LoggerFactory.getLogger(CommonUtils.class);
    private static final int SMALLEST_PLAIN_DECIMAL_EXPONENT = -4;
    private static final int LARGEST_PLAIN_DECIMAL_EXPONENT = 16;

    public static Optional<String> getObjectPrettyPrinted(ObjectMapper mapper,
            Map<String, String> toolExecutionInfoByToolName) {
        try {
            return of(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(toolExecutionInfoByToolName));
        } catch (JsonProcessingException e) {
            LOG.error("Couldn't write the provided tool execution info by tool name as a pretty string.", e);
            return empty();
        }
    }

    public static Optional<Integer> parseStringAsInteger(String str) {
        if (isBlank(str)) {
            return empty();
        }
        try {
            return Optional.of(Integer.parseInt(str.trim()));
        } catch (NumberFormatException e) {
            LOG.error("Failed to parse string as integer: '{}'", str, e);
            return empty();
        }
    }

    public static Optional<Double> parseStringAsDouble(String str) {
        if (isBlank(str)) {
            return empty();
        }
        try {
            return Optional.of(Double.parseDouble(str.trim()));
        } catch (NumberFormatException e) {
            return empty();
        }
    }

    /**
     * The finite value as the shortest decimal text that reads back as it: plain with at least one decimal place from 1e-4 to below
     * 1e16 (500.0, 287.364125967, -0.0), in exponent form with at least two exponent digits otherwise (1e+16, 1.5e-05).
     */
    public static @NotNull String shortestDecimalText(double value) {
        if (value == 0) {
            return Double.doubleToRawLongBits(value) < 0 ? "-0.0" : "0.0";
        }
        var decimal = BigDecimal.valueOf(value).stripTrailingZeros();
        var exponent = decimal.precision() - decimal.scale() - 1;
        if (exponent >= SMALLEST_PLAIN_DECIMAL_EXPONENT && exponent < LARGEST_PLAIN_DECIMAL_EXPONENT) {
            var text = decimal.toPlainString();
            return text.contains(".") ? text : "%s.0".formatted(text);
        }
        var digits = decimal.unscaledValue().abs().toString();
        var mantissa = digits.length() == 1 ? digits : "%s.%s".formatted(digits.charAt(0), digits.substring(1));
        return "%s%se%s%02d".formatted(value < 0 ? "-" : "", mantissa, exponent < 0 ? "-" : "+", Math.abs(exponent));
    }

    public static boolean isBlank(String str) {
        return str == null || str.isBlank();
    }

    public static boolean isNotBlank(String str) {
        return !isBlank(str);
    }

    /**
     * A non-blank, human-readable message of the throwable: its message, or its type when the message is blank, so that a reported error
     * never hides the failure behind an empty text.
     */
    public static @NotNull String errorMessageOf(@NotNull Throwable throwable) {
        return isNotBlank(throwable.getMessage()) ? throwable.getMessage() : throwable.toString();
    }

    /** The texts in single quotes, separated by commas and enclosed in square brackets, e.g. {@code ['a', 'b']}. */
    public static @NotNull String quotedList(@NotNull Collection<String> texts) {
        return texts.stream().map("'%s'"::formatted).collect(joining(", ", "[", "]"));
    }

    /** The cancellation of a task's work, carrying the failure the cancel caused as its cause. */
    public static @NotNull CancellationException cancellationOf(@NotNull String message, @NotNull Throwable cause) {
        var cancellation = new CancellationException(message);
        cancellation.initCause(cause);
        return cancellation;
    }

    /**
     * Throws the cancellation of the work when the failure is one, unchanged, or when the current thread is interrupted, since an
     * interrupted call fails like any other, but the failure of a cancelled task is no failure to report.
     *
     * @param work names the work in the message, e.g. {@code The sync of page 42}
     */
    public static void rethrowIfCancelled(@NotNull String work, @NotNull Throwable failure) {
        if (failure instanceof CancellationException cancellation) {
            throw cancellation;
        }
        if (isCancellation(failure)) {
            throw cancellationOf("%s was cancelled.".formatted(work), failure);
        }
    }

    /** Whether the failure is the cancellation of the task: a {@link CancellationException}, or any failure on an interrupted thread. */
    public static boolean isCancellation(@NotNull Throwable failure) {
        return failure instanceof CancellationException || Thread.currentThread().isInterrupted();
    }

    /**
     * Waits for the duration, or ends the waiting work with a cancellation of the given message when the thread is interrupted, keeping
     * its interrupt.
     */
    public static void sleepOrCancel(@NotNull Duration duration, @NotNull String cancelledMessage) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancellationOf(cancelledMessage, e);
        }
    }

    public static void sleepSeconds(int seconds) {
        try {
            Thread.sleep(Duration.ofSeconds(seconds));
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    public static void sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    public static long getDurationInMillis(Instant start) {
        return Duration.between(start, now()).toMillis();
    }

    public static void deleteFile(@NotNull File file) {
        if (file.exists()) {
            if (!file.delete()) {
                LOG.warn("Failed to delete file: {}", file.getAbsolutePath());
            }
        }
    }

    public static void waitUntil(Instant deadline) {
        while (now().isBefore(deadline)) {
            sleepMillis(100);
        }
    }

    public static void deleteFolderContents(@NotNull Path pathToFolder) {
        checkArgument(isDirectory(pathToFolder), "%s is not a directory".formatted(pathToFolder.toAbsolutePath()));
        try (Stream<Path> walk = Files.walk(pathToFolder)) {
            walk.sorted(Comparator.reverseOrder())
                    .filter(p -> !p.equals(pathToFolder))
                    .map(Path::toFile)
                    .forEach(File::delete);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static <T> Optional<T> getFutureResult(Future<T> future, String resultDescription) {
        try {
            return ofNullable(future.get());
        } catch (InterruptedException | ExecutionException e) {
            // A prompt-guard rejection must end the whole task, so it is not turned into a missing result.
            if (e.getCause() instanceof PromptGuardException rejection) {
                throw rejection;
            }
            LOG.warn("%s task failed".formatted(resultDescription), e);
            if (e instanceof InterruptedException) {
                currentThread().interrupt();
            }
            return empty();
        }
    }

    /** Stops the executor, interrupting the tasks still running once the grace period has passed. */
    public static void shutDownGracefully(@NotNull ExecutorService executor, @NotNull Duration gracePeriod) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(gracePeriod.toMillis(), MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException _) {
            executor.shutdownNow();
            currentThread().interrupt();
        }
    }
}