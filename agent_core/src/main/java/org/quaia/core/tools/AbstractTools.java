// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.security.SecretRegistry;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.UNKNOWN;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.isBlank;

public class AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(AbstractTools.class);

    // The message goes back to the model, and an exception can carry a value the tool resolved (e.g. a URL with a secret). A
    // prompt-guard rejection stays as it is, because it must end the whole task instead of going back to the model. A failure of a
    // cancelled task is its cancellation, which is no error to log or to hand to the model.
    protected RuntimeException rethrowAsToolException(Exception e, String operationContext) {
        return switch (e) {
            case CancellationException cancellation -> cancellation;
            case Exception _ when Thread.currentThread().isInterrupted() ->
                    cancellationOf(SecretRegistry.global().redact("Cancelled while %s".formatted(operationContext)), e);
            case ToolExecutionException toolExecutionException -> withoutSecrets(toolExecutionException);
            case PromptGuardException rejection -> rejection;
            default -> {
                LOG.error("Error during {}", operationContext, e);
                var message = "Error while %s: %s".formatted(operationContext, e.getMessage());
                yield new ToolExecutionException(SecretRegistry.global().redact(message), UNKNOWN, e);
            }
        };
    }

    /** Turns the failure into a tool error which ends the agent's run instead of going back to the model. */
    protected RuntimeException rethrowAsRunEndingToolException(Exception e, String operationContext) {
        return switch (rethrowAsToolException(e, operationContext)) {
            case ToolExecutionException toolException when toolException.getErrorCategory() != NON_RETRYABLE_ERROR ->
                    new ToolExecutionException(toolException.getMessage(), NON_RETRYABLE_ERROR, toolException);
            case RuntimeException unchanged -> unchanged;
        };
    }

    /** Runs the call; a mistake of the model (a {@link ToolExecutionException}) goes back to it, every other failure ends the run. */
    protected <T> T callEndingTheRunOnFailure(@NotNull Supplier<T> call, @NotNull String operationContext) {
        try {
            return call.get();
        } catch (RuntimeException e) {
            throw endingTheRunUnlessForTheModel(e, operationContext);
        }
    }

    /** Runs the call as {@link #callEndingTheRunOnFailure(Supplier, String)} does, for a call without a result. */
    protected void runEndingTheRunOnFailure(@NotNull Runnable call, @NotNull String operationContext) {
        try {
            call.run();
        } catch (RuntimeException e) {
            throw endingTheRunUnlessForTheModel(e, operationContext);
        }
    }

    private RuntimeException endingTheRunUnlessForTheModel(RuntimeException failure, String operationContext) {
        return failure instanceof ToolExecutionException ? failure : rethrowAsRunEndingToolException(failure, operationContext);
    }

    /**
     * Resolves a path the model supplied against {@code folder}, which must be absolute and normalized, and rejects every
     * path that would leave it, so that a crafted path cannot make the agent read an arbitrary file of the host.
     */
    protected static Path resolveWithinFolder(@NotNull Path folder, @Nullable String filePath, @NotNull String folderName) {
        if (isBlank(filePath)) {
            throw retryable("File path cannot be null or empty");
        }
        Path resolved;
        try {
            resolved = folder.resolve(filePath).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw retryable("File path is not a valid path: %s (%s)".formatted(filePath, e.getReason()));
        }
        if (!resolved.startsWith(folder)) {
            throw retryable("File path '%s' is outside of the %s '%s'".formatted(filePath, folderName, folder));
        }
        return resolved;
    }

    /** @throws ToolExecutionException back to the model with the message if the value the model supplied is blank */
    protected static @NotNull String requireNonBlank(@Nullable String value, @NotNull String message) {
        if (isBlank(value)) {
            throw retryable(message);
        }
        return value;
    }

    /**
     * Rejects a value the model has to shorten, naming the parameter, the limit and the value's length in code points.
     *
     * @throws ToolExecutionException back to the model if the value is longer than the limit
     */
    protected static void requireMaxLength(@NotNull String parameter, @Nullable String value, int maxLength) {
        int length = value == null ? 0 : value.codePointCount(0, value.length());
        if (length > maxLength) {
            throw retryable("%s must be at most %d characters long; got %d.".formatted(parameter, maxLength, length));
        }
    }

    /** @throws ToolExecutionException back to the model with the message if the value is outside {@code [min, max]} */
    protected static int requireBetween(int value, int min, int max, @NotNull String message) {
        if (value < min || value > max) {
            throw retryable(message);
        }
        return value;
    }

    private static ToolExecutionException withoutSecrets(ToolExecutionException exception) {
        var redactedMessage = SecretRegistry.global().redact(exception.getMessage());
        return Objects.equals(redactedMessage, exception.getMessage())
                ? exception
                : new ToolExecutionException(redactedMessage, exception.getErrorCategory(), exception);
    }
}
