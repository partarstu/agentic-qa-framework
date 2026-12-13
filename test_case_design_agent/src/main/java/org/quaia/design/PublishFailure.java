// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.HttpCalls.HttpCallException;

import java.util.Optional;

import static org.quaia.core.utils.CommonUtils.errorMessageOf;

/** A write to the test management system that failed while the test cases of a design were published, with the test case it was for. */
public final class PublishFailure extends RuntimeException {
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int FIRST_SERVER_ERROR = 500;

    private final Write write;
    private final String testCase;

    /** @param testCase the key of the test case, or its name while it has none */
    public PublishFailure(@NotNull Write write, @NotNull String testCase, @NotNull RuntimeException cause) {
        super("%s failed: %s".formatted(write.describe(testCase), reasonOf(cause)), cause);
        this.write = write;
        this.testCase = testCase;
    }

    /** The writes of a publish, each named as a design's error report names it. */
    public enum Write {
        SAVING("saving the test case %s"),
        COMPLETING("completing the test case %s"),
        LINKING("linking the test case %s to the story"),
        LABELLING("labelling the test case %s"),
        COMMENTING("commenting the test case %s"),
        SETTING_STATUS("setting the status of the test case %s");

        private final String description;

        Write(String description) {
            this.description = description;
        }

        @NotNull String describe(@NotNull String testCase) {
            return description.formatted(testCase);
        }
    }

    public @NotNull Write write() {
        return write;
    }

    public @NotNull String testCase() {
        return testCase;
    }

    /** Whether another attempt can succeed: the system was not reached, did not answer, or answered that it is busy or failing. */
    public boolean isRetryable() {
        return isTemporaryHttpFailure(getCause());
    }

    /** Whether the failure, or one of its causes, is a call that got no answer, or one that a busy or failing system refused. */
    public static boolean isTemporaryHttpFailure(@NotNull Throwable failure) {
        return httpFailureOf(failure).map(httpFailure -> httpFailure.statusCode().isEmpty()
                || httpFailure.statusCode().getAsInt() == TOO_MANY_REQUESTS || httpFailure.statusCode().getAsInt() >= FIRST_SERVER_ERROR)
                .orElse(false);
    }

    private static String reasonOf(RuntimeException cause) {
        return httpFailureOf(cause)
                .map(failure -> "%s%s".formatted(failure.getMessage(), failure.answer().map(": %s"::formatted).orElse("")))
                .orElseGet(() -> errorMessageOf(cause));
    }

    private static Optional<HttpCallException> httpFailureOf(Throwable failure) {
        for (var current = failure; current != null; current = current.getCause()) {
            if (current instanceof HttpCallException httpFailure) {
                return Optional.of(httpFailure);
            }
        }
        return Optional.empty();
    }
}
