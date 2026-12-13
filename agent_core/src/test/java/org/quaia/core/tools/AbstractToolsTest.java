// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.security.SecretRegistry;

import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.UNKNOWN;

class AbstractToolsTest {

    private static final Pattern KEY_PATTERN = Pattern.compile("(?i).*token.*");
    private static final Pattern NEVER_MATCHING = Pattern.compile("(?!)");

    private final AbstractTools tools = new AbstractTools();

    @BeforeEach
    void setUp() {
        SecretRegistry.global().reset(KEY_PATTERN);
        SecretRegistry.global().register("apiToken", "s3cr3t-token");
    }

    @AfterEach
    void tearDown() {
        SecretRegistry.global().reset(NEVER_MATCHING);
    }

    @Test
    void rethrowAsToolException_shouldReplaceTheSecret_whenAToolExceptionCarriesIt() {
        var original = new ToolExecutionException("Invalid URL 'http://host/?token=s3cr3t-token'", NON_RETRYABLE_ERROR);

        var rethrown = tools.rethrowAsToolException(original, "sending request");

        assertThat(rethrown).isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
            assertThat(exception).hasMessage("Invalid URL 'http://host/?token={{secret:apiToken}}'").hasCause(original);
            assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR);
        });
    }

    @Test
    void callEndingTheRunOnFailure_shouldReturnTheResult_passAMistakeOfTheModelBack_andEndTheRunOnAnyOtherFailure() {
        var mistake = new ToolExecutionException("Fetch the story first", TRANSIENT_TOOL_ERROR);

        assertThat(tools.callEndingTheRunOnFailure(() -> "done", "generating")).isEqualTo("done");
        assertThatThrownBy(() -> tools.callEndingTheRunOnFailure(() -> {
            throw mistake;
        }, "generating")).isSameAs(mistake);
        assertThatThrownBy(() -> tools.callEndingTheRunOnFailure(() -> {
            throw new IllegalStateException("model unavailable");
        }, "generating")).isInstanceOfSatisfying(ToolExecutionException.class,
                exception -> assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR))
                .hasMessage("Error while generating: model unavailable");
    }

    @Test
    void runEndingTheRunOnFailure_shouldRunTheCall_passAMistakeOfTheModelBack_andEndTheRunOnAnyOtherFailure() {
        var runs = new int[1];
        var mistake = new ToolExecutionException("Review first", TRANSIENT_TOOL_ERROR);

        tools.runEndingTheRunOnFailure(() -> runs[0]++, "reviewing");
        assertThatThrownBy(() -> tools.runEndingTheRunOnFailure(() -> {
            throw mistake;
        }, "reviewing")).isSameAs(mistake);
        assertThatThrownBy(() -> tools.runEndingTheRunOnFailure(() -> {
            throw new IllegalStateException("review failed");
        }, "reviewing")).isInstanceOfSatisfying(ToolExecutionException.class,
                exception -> assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR))
                .hasMessage("Error while reviewing: review failed");
        assertThat(runs[0]).isEqualTo(1);
    }

    @Test
    void rethrowAsToolException_shouldReturnTheSameException_whenItCarriesNoSecret() {
        var original = new ToolExecutionException("Host 'evil.example' is not allowed", NON_RETRYABLE_ERROR);

        assertThat(tools.rethrowAsToolException(original, "sending request")).isSameAs(original);
    }

    @Test
    void rethrowAsToolException_shouldReplaceTheSecret_whenAnUnexpectedExceptionCarriesIt() {
        var original = new IllegalStateException("Connection refused: /?token=s3cr3t-token");

        var rethrown = tools.rethrowAsToolException(original, "sending request");

        assertThat(rethrown).isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
            assertThat(exception).hasMessage("Error while sending request: Connection refused: /?token={{secret:apiToken}}")
                    .hasCause(original);
            assertThat(exception.getErrorCategory()).isEqualTo(UNKNOWN);
        });
    }

    @Test
    void rethrowAsToolException_shouldReturnAPromptGuardRejectionAsItIs_soThatItEndsTheTask() {
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");

        assertThat(tools.rethrowAsToolException(rejection, "checking the state of the screen")).isSameAs(rejection);
    }

    @Test
    void rethrowAsToolException_shouldReturnACancellationAsItIs_withoutLoggingAnError() {
        var cancellation = new CancellationException("The selection was interrupted");
        var rethrown = new AtomicReference<RuntimeException>();

        var logged = loggedMessagesOf(AbstractTools.class, () -> rethrown.set(tools.rethrowAsToolException(cancellation, "selecting")));

        assertThat(rethrown.get()).isSameAs(cancellation);
        assertThat(logged).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("failuresOfACancelledTask")
    void rethrowAsToolException_shouldTurnAFailureOnAnInterruptedThreadIntoTheCancellation_withoutLoggingAnError(Exception failure) {
        var rethrown = new AtomicReference<RuntimeException>();

        var logged = loggedMessagesOf(AbstractTools.class, () -> {
            Thread.currentThread().interrupt();
            try {
                rethrown.set(tools.rethrowAsToolException(failure, "sending request to http://host/?token=s3cr3t-token"));
            } finally {
                Thread.interrupted();
            }
        });

        assertThat(rethrown.get()).isInstanceOf(CancellationException.class)
                .hasMessage("Cancelled while sending request to http://host/?token={{secret:apiToken}}").hasCause(failure);
        assertThat(logged).isEmpty();
    }

    @Test
    void rethrowAsRunEndingToolException_shouldReturnTheCancellation_whenTheThreadIsInterrupted() {
        var failure = new IllegalStateException("Interrupted while waiting for 2 run(s) of the task");

        Thread.currentThread().interrupt();
        RuntimeException rethrown;
        try {
            rethrown = tools.rethrowAsRunEndingToolException(failure, "designing");
        } finally {
            Thread.interrupted();
        }

        assertThat(rethrown).isInstanceOf(CancellationException.class).hasCause(failure);
    }

    static Stream<Exception> failuresOfACancelledTask() {
        return Stream.of(new IllegalStateException("Interrupted while waiting for 2 run(s) of the task"),
                new ToolExecutionException("Service unavailable", TRANSIENT_TOOL_ERROR),
                new PromptGuardException("The prompt guard could not be reached"));
    }

    @Test
    void rethrowAsRunEndingToolException_shouldEndTheRun_withoutTheSecret_whenAnUnexpectedExceptionCarriesIt() {
        var original = new IllegalStateException("Connection refused: /?token=s3cr3t-token");

        var rethrown = tools.rethrowAsRunEndingToolException(original, "searching");

        assertThat(rethrown).isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
            assertThat(exception).hasMessage("Error while searching: Connection refused: /?token={{secret:apiToken}}")
                    .hasRootCause(original);
            assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR);
        });
    }

    @Test
    void rethrowAsRunEndingToolException_shouldEndTheRun_whenAToolExceptionWouldGoBackToTheModel() {
        var original = new ToolExecutionException("Service unavailable", TRANSIENT_TOOL_ERROR);

        var rethrown = tools.rethrowAsRunEndingToolException(original, "searching");

        assertThat(rethrown).isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
            assertThat(exception).hasMessage("Service unavailable").hasCause(original);
            assertThat(exception.getErrorCategory()).isEqualTo(NON_RETRYABLE_ERROR);
        });
    }

    @Test
    void rethrowAsRunEndingToolException_shouldReturnARunEndingToolExceptionAndAPromptGuardRejectionAsTheyAre() {
        var runEnding = new ToolExecutionException("Host 'evil.example' is not allowed", NON_RETRYABLE_ERROR);
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");

        assertThat(tools.rethrowAsRunEndingToolException(runEnding, "searching")).isSameAs(runEnding);
        assertThat(tools.rethrowAsRunEndingToolException(rejection, "searching")).isSameAs(rejection);
    }

    @Test
    void resolveWithinFolder_shouldResolveTheRelativePathInsideTheFolder(@TempDir Path folder) {
        var resolved = AbstractTools.resolveWithinFolder(folder, "products/product.json", "schema folder");

        assertThat(resolved).isEqualTo(folder.resolve("products").resolve("product.json"));
    }

    @Test
    void resolveWithinFolder_shouldRejectThePath_whenItLeavesTheFolder(@TempDir Path folder) {
        assertThatThrownBy(() -> AbstractTools.resolveWithinFolder(folder, "../outside.json", "schema folder"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("is outside of the schema folder");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " \t")
    void requireNonBlank_shouldPassTheMessageBackToTheModel_whenTheValueIsBlank(String value) {
        assertThatThrownBy(() -> AbstractTools.requireNonBlank(value, "Provide the issue key."))
                .isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
                    assertThat(exception).hasMessage("Provide the issue key.");
                    assertThat(exception.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR);
                });
    }

    @Test
    void requireNonBlank_shouldReturnTheValueUnchanged_whenItIsNotBlank() {
        assertThat(AbstractTools.requireNonBlank(" PROJ-1 ", "Provide the issue key.")).isEqualTo(" PROJ-1 ");
    }

    @Test
    void requireMaxLength_shouldNameTheParameterTheLimitAndTheLengthInCodePoints_whenTheValueIsLonger() {
        assertThatThrownBy(() -> AbstractTools.requireMaxLength("summary", "😀😀😀", 2))
                .isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
                    assertThat(exception).hasMessage("summary must be at most 2 characters long; got 3.");
                    assertThat(exception.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR);
                });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "😀😀")
    void requireMaxLength_shouldAcceptAValueUpToTheLimit(String value) {
        assertThatCode(() -> AbstractTools.requireMaxLength("summary", value, 2)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 11})
    void requireBetween_shouldPassTheMessageBackToTheModel_whenTheValueIsOutsideTheRange(int value) {
        assertThatThrownBy(() -> AbstractTools.requireBetween(value, 1, 10, "The count must be between 1 and 10."))
                .isInstanceOfSatisfying(ToolExecutionException.class, exception -> {
                    assertThat(exception).hasMessage("The count must be between 1 and 10.");
                    assertThat(exception.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR);
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10})
    void requireBetween_shouldReturnTheValue_whenItIsWithinTheRange(int value) {
        assertThat(AbstractTools.requireBetween(value, 1, 10, "The count must be between 1 and 10.")).isEqualTo(value);
    }
}
