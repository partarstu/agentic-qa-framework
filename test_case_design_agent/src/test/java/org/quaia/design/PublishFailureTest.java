// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.design.PublishFailure.Write;

import java.util.Optional;
import java.util.OptionalInt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;

class PublishFailureTest {

    @ParameterizedTest(name = "status {0}: retryable {1}")
    @CsvSource({",true", "429,true", "500,true", "503,true", "400,false", "403,false", "404,false", "413,false"})
    void isRetryable_shouldHoldOnlyWhenTheSystemWasNotReachedDidNotAnswerOrIsBusyOrFailing(@Nullable Integer status, boolean retryable) {
        var failure = new PublishFailure(Write.LINKING, "PROJ-T1", httpFailure(status, "Zephyr API failed", null));

        assertThat(failure.isRetryable()).isEqualTo(retryable);
    }

    @Test
    void isRetryable_shouldFindTheHttpFailureBehindAnotherException() {
        var wrapped = new ToolExecutionException("labels failed", NON_RETRYABLE_ERROR, httpFailure(503, "Zephyr API failed", null));

        assertThat(new PublishFailure(Write.LABELLING, "PROJ-T1", wrapped).isRetryable()).isTrue();
    }

    @Test
    void isRetryable_shouldNotHold_forAFailureWithoutAnHttpCall() {
        var failure = new PublishFailure(Write.COMMENTING, "PROJ-T1", new IllegalStateException("The test case has no field"));

        assertThat(failure.isRetryable()).isFalse();
    }

    @Test
    void message_shouldNameTheWriteAndTheTestCase_withTheStatusAndTheAnswerOfTheSystem() {
        var failure = new PublishFailure(Write.SAVING, "Login works",
                httpFailure(403, "Zephyr API answered with status 403", "{\"message\": \"No permission\"}"));

        assertThat(failure).hasMessage("saving the test case Login works failed: Zephyr API answered with status 403: "
                + "{\"message\": \"No permission\"}");
        assertThat(failure.write()).isEqualTo(Write.SAVING);
        assertThat(failure.testCase()).isEqualTo("Login works");
    }

    @Test
    void message_shouldGiveTheReason_whenTheSystemDidNotAnswer() {
        var failure = new PublishFailure(Write.SETTING_STATUS, "PROJ-T1",
                httpFailure(null, "Zephyr API could not be reached: Connection reset", null));

        assertThat(failure).hasMessage("setting the status of the test case PROJ-T1 failed: Zephyr API could not be reached: "
                + "Connection reset");
    }

    private static HttpCallException httpFailure(@Nullable Integer status, String message, @Nullable String answer) {
        var failure = mock(HttpCallException.class);
        when(failure.statusCode()).thenReturn(status == null ? OptionalInt.empty() : OptionalInt.of(status));
        when(failure.getMessage()).thenReturn(message);
        when(failure.answer()).thenReturn(Optional.ofNullable(answer));
        return failure;
    }
}
