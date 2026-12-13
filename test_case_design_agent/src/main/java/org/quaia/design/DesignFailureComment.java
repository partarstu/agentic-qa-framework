// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.agents.GenericAiAgent.ProviderFailures;
import org.quaia.core.exceptions.PromptGuardException.InjectionDetected;
import org.quaia.core.manager.BudgetManager.TimeBudgetExceededException;
import org.quaia.core.security.SecretRegistry;
import org.quaia.design.DesignSession.Completion;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.joinSections;

/** The one comment a failed design posts on its user story, written from the design's record and never by its model. */
public final class DesignFailureComment {
    static final String TITLE = "**QuAIA test case design failed (%s)**";
    static final String PROMPT_INJECTION = "Prompt injection attack detected.";
    static final String MAY_BE_TEMPORARY = "Next step: May be temporary: send the story again.";
    static final String NEEDS_A_FIX = "Next step: Needs a fix before sending the story again.";
    private static final String SAVED_SO_FAR = "%s Test cases saved so far: %s.";
    private static final String NOT_SAVED = "\"%s\": not saved";
    private static final Pattern LINE_BREAKS = Pattern.compile("\\R");

    private DesignFailureComment() {
    }

    /**
     * The reason the design failed: the failure's message, followed by the test cases saved so far unless the failure is a failed publish,
     * whose message names them already.
     */
    public static @NotNull String reasonOf(@NotNull DesignSession session, @NotNull Throwable failure) {
        var message = errorMessageOf(failure);
        var saved = DesignPublisher.savedTestCases(session);
        if (saved.isEmpty() || hasCause(session.endingFailure().orElse(null), PublishFailure.class)) {
            return message;
        }
        return SAVED_SO_FAR.formatted(message, saved.get());
    }

    /**
     * The Markdown comment: its title with the time of the failure, the reason, the saved test cases, what each of them lacks and every
     * test case that was not saved, and whether sending the story again may succeed without a fix.
     *
     * @param isCancelled whether the design was cancelled, which another run may not be
     */
    public static @NotNull String render(@NotNull DesignSession session, @NotNull Throwable failure, boolean isCancelled,
                                         @NotNull Instant failedAt) {
        var causes = new Throwable[]{failure, session.endingFailure().orElse(null)};
        var reason = Arrays.stream(causes).anyMatch(cause -> hasCause(cause, InjectionDetected.class))
                ? PROMPT_INJECTION
                : SecretRegistry.global().redact(errorMessageOf(failure));
        var notDone = notDone(session);
        var notDoneSection = notDone.isEmpty() ? "" : joinSections("Not done:", bulletList(notDone));
        var nextStep = isCancelled || Arrays.stream(causes).anyMatch(DesignFailureComment::mayBeTemporary) ? MAY_BE_TEMPORARY : NEEDS_A_FIX;
        return joinSections(TITLE.formatted(failedAt.truncatedTo(ChronoUnit.SECONDS)), "Reason: %s".formatted(oneLine(reason)),
                "Saved: %s".formatted(DesignPublisher.savedTestCases(session).orElse("none")), notDoneSection, nextStep);
    }

    // Each saved test case with the writes it lacks, then each test case never saved, by its name, which the model wrote from the story.
    private static List<String> notDone(DesignSession session) {
        var items = new ArrayList<String>();
        for (var key : session.createdTestCaseKeys()) {
            var missing = Arrays.stream(Completion.values()).filter(completion -> !session.isDone(key, completion))
                    .map(completion -> completion.name().replace('_', ' ').toLowerCase(Locale.ROOT)).collect(joining(", "));
            if (!missing.isEmpty()) {
                items.add("%s: %s".formatted(key, missing));
            }
        }
        session.testCases().forEach((testCaseId, testCase) -> {
            if (!session.isCreated(testCaseId)) {
                items.add(NOT_SAVED.formatted(oneLine(testCase.name())));
            }
        });
        return items;
    }

    // A used-up time, a cancel, a system that did not answer or a busy or failing one, the model provider included, may pass by the time
    // the story is sent again; the provider's failure is judged from where it starts, below the tool failure that carries it.
    private static boolean mayBeTemporary(@Nullable Throwable failure) {
        if (failure == null) {
            return false;
        }
        var isProviderFailure = Stream.iterate(failure, Objects::nonNull, Throwable::getCause).anyMatch(ProviderFailures::isTransient);
        return isProviderFailure || hasCause(failure, TimeBudgetExceededException.class) || hasCause(failure, CancellationException.class)
                || PublishFailure.isTemporaryHttpFailure(failure);
    }

    private static boolean hasCause(@Nullable Throwable failure, Class<? extends Throwable> type) {
        for (var current = failure; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private static String oneLine(String text) {
        return LINE_BREAKS.matcher(text).replaceAll(" ");
    }
}
