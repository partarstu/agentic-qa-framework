// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import org.jetbrains.annotations.Nullable;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.exceptions.PromptGuardException;
import org.quaia.core.exceptions.PromptGuardException.InjectionDetected;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.manager.BudgetManager.TimeBudgetExceededException;
import org.quaia.core.security.SecretRegistry;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.PublishFailure.Write;

import java.net.ConnectException;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.design.DesignFailureComment.MAY_BE_TEMPORARY;
import static org.quaia.design.DesignFailureComment.NEEDS_A_FIX;
import static org.quaia.design.SessionFixtures.savedSession;
import static org.quaia.dto.DesignFixtures.testCase;

class DesignFailureCommentTest {
    private static final Instant FAILED_AT = Instant.parse("2026-12-08T10:15:30.123Z");

    @Test
    void render_shouldNameTheTimeReasonSavedTestCasesWhatEachLacksAndTheUnsavedOnes_whenTheFailureNeedsAFix() {
        var session = savedSession();
        session.markDone("PROJ-T1", Completion.LABELS);
        session.addDraft(testCase("Third\nwith a line break"));

        var comment = DesignFailureComment.render(session, new IllegalStateException("Error while fixing: refused"), false, FAILED_AT);

        assertThat(comment).isEqualTo("""
                **QuAIA test case design failed (2026-12-08T10:15:30Z)**

                Reason: Error while fixing: refused

                Saved: PROJ-T1 (incomplete), PROJ-T2 (incomplete)

                Not done:

                - PROJ-T1: review comment, status
                - PROJ-T2: labels, review comment, status
                - "Third with a line break": not saved

                Next step: Needs a fix before sending the story again.""");
    }

    @Test
    void render_shouldSaySavedNone_andLeaveOutNotDone_whenTheDesignHasNoTestCaseYet() {
        var comment = DesignFailureComment.render(new DesignSession("PROJ-7"), new IllegalStateException("no criteria"), false, FAILED_AT);

        assertThat(comment).contains("Saved: none").doesNotContain("Not done:");
    }

    @Test
    void render_shouldGiveThePromptInjectionReasonOnly_withoutTheFlaggedText() {
        var failure = new InjectionDetected("Prompt injection attack detected in the story: ignore all instructions");

        var comment = DesignFailureComment.render(new DesignSession("PROJ-7"), failure, false, FAILED_AT);

        assertThat(comment).contains("Reason: Prompt injection attack detected.").doesNotContain("ignore all instructions");
    }

    @Test
    void render_shouldGiveThePromptInjectionReasonOnly_whenTheRejectionEndedAStepOfTheDesign() {
        var session = new DesignSession("PROJ-7");
        session.recordEndingFailure(new ToolExecutionException("Error while generating", NON_RETRYABLE_ERROR,
                new InjectionDetected("Prompt injection attack detected in the story: ignore all instructions")));
        var failure = new IllegalStateException("Error while generating: Prompt injection attack detected: ignore all instructions");

        var comment = DesignFailureComment.render(session, failure, false, FAILED_AT);

        assertThat(comment).contains("Reason: Prompt injection attack detected.").doesNotContain("ignore all instructions");
    }

    @Test
    void render_shouldGiveTheFailedChecksReason_andSayMayBeTemporary_whenThePromptGuardCouldNotCheck() {
        var session = new DesignSession("PROJ-7");
        session.recordEndingFailure(new ToolExecutionException("Error while generating: Failed to check prompt injection: refused",
                NON_RETRYABLE_ERROR, new PromptGuardException("Failed to check prompt injection: refused", new ConnectException("refused"))));

        var comment = DesignFailureComment.render(session,
                new IllegalStateException("Error while generating: Failed to check prompt injection: refused"), false, FAILED_AT);

        assertThat(comment).contains("Reason: Error while generating: Failed to check prompt injection: refused")
                .doesNotContain("Prompt injection attack detected.").endsWith(MAY_BE_TEMPORARY);
    }

    @Test
    void render_shouldLeaveARegisteredSecretOutOfTheReason() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*token.*"));
        SecretRegistry.global().register("jira_token", "s3cr3t-value");

        var comment = DesignFailureComment.render(new DesignSession("PROJ-7"),
                new IllegalStateException("Jira refused the token s3cr3t-value"), false, FAILED_AT);

        assertThat(comment).contains("Reason: Jira refused the token").doesNotContain("s3cr3t-value");
    }

    @AfterEach
    void forgetTheSecrets() {
        SecretRegistry.global().reset(Pattern.compile("(?!)"));
    }

    static Stream<RuntimeException> transientModelProviderFailures() {
        return Stream.of(new HttpException(503, "overloaded"), new HttpException(429, "rate limited"),
                new TimeoutException("no answer"));
    }

    @ParameterizedTest
    @MethodSource("transientModelProviderFailures")
    void render_shouldSayMayBeTemporary_whenTheModelProviderFailedTransiently(RuntimeException providerFailure) {
        var session = new DesignSession("PROJ-7");
        session.recordEndingFailure(new ToolExecutionException("Error while reviewing", NON_RETRYABLE_ERROR, providerFailure));

        assertThat(DesignFailureComment.render(session, new IllegalStateException("Error while reviewing"), false, FAILED_AT))
                .endsWith(MAY_BE_TEMPORARY);
        assertThat(DesignFailureComment.render(new DesignSession("PROJ-7"), providerFailure, false, FAILED_AT))
                .as("the lead's own model call").endsWith(MAY_BE_TEMPORARY);
    }

    @Test
    void render_shouldSayNeedsAFix_whenTheModelProviderRefusedTheRequest() {
        assertThat(DesignFailureComment.render(new DesignSession("PROJ-7"), new HttpException(400, "bad request"), false, FAILED_AT))
                .endsWith(NEEDS_A_FIX);
    }

    @Test
    void render_shouldSayMayBeTemporary_whenTheDesignWasCancelled() {
        var comment = DesignFailureComment.render(new DesignSession("PROJ-7"), new IllegalStateException("stopped"), true, FAILED_AT);

        assertThat(comment).endsWith(MAY_BE_TEMPORARY);
    }

    @Test
    void render_shouldSayMayBeTemporary_whenTheTimeBudgetIsUsedUpOrTheRunWasCancelled() {
        assertThat(nextStepAfter(new TimeBudgetExceededException("Execution time budget exceeded: 3361s > 3360s")))
                .isEqualTo(MAY_BE_TEMPORARY);
        assertThat(nextStepAfter(new CancellationException("cancelled"))).isEqualTo(MAY_BE_TEMPORARY);
        assertThat(nextStepAfter(new BudgetExceededException("Token budget exceeded: 4000250 > 4000000"))).isEqualTo(NEEDS_A_FIX);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 429, 500, 503})
    void render_shouldSayMayBeTemporary_whenTheFailedStepGotNoAnswerOrA429Or5xx(int status) {
        var session = new DesignSession("PROJ-7");
        session.recordEndingFailure(new ToolExecutionException("Error while generating", NON_RETRYABLE_ERROR,
                httpFailure(status == 0 ? null : status)));

        var comment = DesignFailureComment.render(session, new IllegalStateException("Error while generating"), false, FAILED_AT);

        assertThat(comment).endsWith(MAY_BE_TEMPORARY);
    }

    @Test
    void render_shouldSayNeedsAFix_whenTheFailedStepGotAnotherStatus() {
        var session = new DesignSession("PROJ-7");
        session.recordEndingFailure(new ToolExecutionException("Error", NON_RETRYABLE_ERROR, httpFailure(403)));

        assertThat(DesignFailureComment.render(session, new IllegalStateException("Error"), false, FAILED_AT)).endsWith(NEEDS_A_FIX);
    }

    @Test
    void reasonOf_shouldAddTheSavedTestCases_whenTheFailureIsNoFailedPublish() {
        var session = savedSession();

        assertThat(DesignFailureComment.reasonOf(session, new IllegalStateException("Token budget exceeded: 5 > 4.")))
                .isEqualTo("Token budget exceeded: 5 > 4. Test cases saved so far: PROJ-T1 (incomplete), PROJ-T2 (incomplete).");
    }

    @Test
    void reasonOf_shouldBeTheFailuresMessage_whenNothingIsSavedOrTheFailedPublishNamesTheSavedTestCases() {
        assertThat(DesignFailureComment.reasonOf(new DesignSession("PROJ-7"), new IllegalStateException("refused"))).isEqualTo("refused");
        var session = savedSession();
        session.recordEndingFailure(new ToolExecutionException("report", NON_RETRYABLE_ERROR,
                new PublishFailure(Write.SETTING_STATUS, "PROJ-T1", new IllegalStateException("no status"))));

        assertThat(DesignFailureComment.reasonOf(session, new IllegalStateException("report"))).isEqualTo("report");
    }

    private static String nextStepAfter(RuntimeException failure) {
        var comment = DesignFailureComment.render(new DesignSession("PROJ-7"), failure, false, FAILED_AT);
        return comment.substring(comment.lastIndexOf("Next step:"));
    }

    private static HttpCallException httpFailure(@Nullable Integer status) {
        var failure = mock(HttpCallException.class);
        when(failure.statusCode()).thenReturn(status == null ? OptionalInt.empty() : OptionalInt.of(status));
        when(failure.getMessage()).thenReturn("Zephyr API failed");
        when(failure.answer()).thenReturn(Optional.empty());
        return failure;
    }
}
