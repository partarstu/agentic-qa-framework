// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.dto.panel.prompt.PromptPayload.Confirmation;
import org.quaia.dto.panel.prompt.PromptPayload.FailureContextCapture;
import org.quaia.dto.panel.prompt.PromptPayload.Message;
import org.quaia.dto.panel.prompt.PromptPayload.NextAction;
import org.quaia.dto.panel.prompt.PromptPayload.ProcedureEditor;
import org.quaia.dto.panel.prompt.PromptPayload.StartStep;
import org.quaia.dto.panel.prompt.PromptPayload.VerificationFailure;
import org.quaia.dto.panel.prompt.PromptPayload;
import org.quaia.panel.PendingPrompt.PromptActions.Action;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * The one open prompt: its answer future, its deadline and the action running for it. Thread-safe; the actions of a prompt run one
 * at a time, because two of them would drive the display and the LLM concurrently.
 */
final class PendingPrompt<A> {
    private static final Logger LOG = LoggerFactory.getLogger(PendingPrompt.class);
    private static final Duration PAUSED_RECHECK = Duration.ofMillis(200);

    private final UUID id;
    private final PromptSpec<A> spec;
    private final Instant openedAt;
    private final Instant upperBound;
    private final CompletableFuture<A> answer = new CompletableFuture<>();
    private final ReentrantLock actionLock = new ReentrantLock();
    private final Object state = new Object();
    private Instant deadline;
    private boolean held;
    private @Nullable Duration pausedRemaining;
    private boolean closed;
    private @Nullable Thread runningAction;
    private boolean runningActionDrivesDisplay;

    PendingPrompt(@NotNull UUID id, @NotNull PromptSpec<A> spec, @NotNull Instant openedAt, @NotNull Duration maxWait) {
        this.id = id;
        this.spec = spec;
        this.openedAt = openedAt;
        this.upperBound = openedAt.plus(maxWait);
        this.deadline = spec.countdown() == null ? upperBound : openedAt.plus(spec.countdown());
    }

    UUID id() {
        return id;
    }

    PromptSpec<A> spec() {
        return spec;
    }

    Instant openedAt() {
        return openedAt;
    }

    CompletableFuture<A> answer() {
        return answer;
    }

    Instant deadline() {
        synchronized (state) {
            return deadline;
        }
    }

    boolean isCountdown() {
        return spec.countdown() != null;
    }

    boolean isHeld() {
        synchronized (state) {
            return held;
        }
    }

    /**
     * Moves the deadline of a running countdown to the prompt upper bound and runs {@code onHeld}; false when there is no countdown
     * to hold.
     */
    boolean hold(@NotNull Runnable onHeld) {
        // onHeld publishes the held prompt, which must reach the panel before the close of a prompt that closes meanwhile
        synchronized (state) {
            if (!isCountdown() || held || closed) {
                return false;
            }
            held = true;
            pausedRemaining = null;
            deadline = upperBound;
            onHeld.run();
            return true;
        }
    }

    /** The time left that a paused countdown resumes with, or null when it is not paused. */
    @Nullable Duration pausedRemaining() {
        synchronized (state) {
            return pausedRemaining;
        }
    }

    /**
     * Freezes the time left of a running countdown, with the deadline at the prompt upper bound until {@link #resume}, and runs
     * {@code onPaused}; false when there is no running countdown to pause.
     */
    boolean pause(@NotNull Instant now, @NotNull Runnable onPaused) {
        synchronized (state) {
            if (!isCountdown() || held || closed || pausedRemaining != null) {
                return false;
            }
            var remaining = Duration.between(now, deadline);
            pausedRemaining = remaining.isNegative() ? Duration.ZERO : remaining;
            deadline = upperBound;
            onPaused.run();
            return true;
        }
    }

    /** Restarts a paused countdown with the time it had left and runs {@code onResumed}; false when it is not paused. */
    boolean resume(@NotNull Instant now, @NotNull Runnable onResumed) {
        synchronized (state) {
            if (closed || pausedRemaining == null) {
                return false;
            }
            var resumed = now.plus(pausedRemaining);
            deadline = resumed.isBefore(upperBound) ? resumed : upperBound;
            pausedRemaining = null;
            onResumed.run();
            return true;
        }
    }

    /** How long the waiter may wait before it reads the deadline again; a paused countdown can resume with an earlier one. */
    @NotNull Duration waitAt(@NotNull Instant now) {
        synchronized (state) {
            var untilDeadline = Duration.between(now, deadline);
            return pausedRemaining == null || untilDeadline.compareTo(PAUSED_RECHECK) < 0 ? untilDeadline : PAUSED_RECHECK;
        }
    }

    /** Runs the action unless another one runs or the prompt has closed, in which case it is empty. */
    @NotNull <R> Optional<Object> runAction(@NotNull Action<R> action, @NotNull Object request) {
        if (!actionLock.tryLock()) {
            return Optional.empty();
        }
        try {
            synchronized (state) {
                if (closed) {
                    return Optional.empty();
                }
                runningAction = Thread.currentThread();
                runningActionDrivesDisplay = action.drivesDisplay();
            }
            try {
                return Optional.of(action.run(request));
            } finally {
                synchronized (state) {
                    runningAction = null;
                    if (closed) {
                        // The close interrupted this request thread for the action only; writing the response must not see it
                        Thread.interrupted();
                    }
                }
            }
        } finally {
            actionLock.unlock();
        }
    }

    /**
     * Rejects every later action and interrupts the running one; one that drives the display is awaited for up to {@code
     * displayActionWait}, so it never keeps driving the screen into what the run does next.
     */
    void close(@NotNull Duration displayActionWait) {
        boolean awaitAction;
        synchronized (state) {
            closed = true;
            if (runningAction == null) {
                return;
            }
            // Under the lock the action thread clears runningAction with, so the interrupt never hits it after the action returned
            runningAction.interrupt();
            awaitAction = runningActionDrivesDisplay;
        }
        if (awaitAction) {
            awaitRunningAction(displayActionWait);
        }
    }

    // The caller may itself be interrupted by a cancel, which must not cut the wait short and must survive it
    private void awaitRunningAction(Duration wait) {
        boolean callerInterrupted = Thread.interrupted();
        try {
            if (actionLock.tryLock(wait.toMillis(), MILLISECONDS)) {
                actionLock.unlock();
            } else {
                LOG.warn("The action of operator prompt {} still runs {} ms after the prompt closed", id, wait.toMillis());
            }
        } catch (InterruptedException _) {
            callerInterrupted = true;
        } finally {
            if (callerInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Everything one prompt needs: what it shows, the answer it accepts and how that answer is checked, the default applied at its
     * deadline, the countdown that sets the deadline instead of the prompt upper bound, its actions and its images.
     */
    record PromptSpec<A>(@NotNull PromptPayload payload, @NotNull Class<A> answerType, @Nullable A defaultAnswer,
                         @Nullable Duration countdown, @NotNull Consumer<A> check, @NotNull PromptActions actions,
                         @NotNull PromptImages images) {

        static <A> PromptSpec<A> of(@NotNull PromptPayload payload, @NotNull Class<A> answerType, @NotNull PromptImages images) {
            return new PromptSpec<>(payload, answerType, null, null, _ -> {
            }, PromptActions.NONE, images);
        }

        PromptSpec<A> withDefault(@NotNull A answer) {
            return new PromptSpec<>(payload, answerType, answer, countdown, check, actions, images);
        }

        PromptSpec<A> withCountdown(@NotNull Duration duration) {
            return new PromptSpec<>(payload, answerType, defaultAnswer, duration, check, actions, images);
        }

        PromptSpec<A> withCheck(@NotNull Consumer<A> answerCheck) {
            return new PromptSpec<>(payload, answerType, defaultAnswer, countdown, answerCheck, actions, images);
        }

        PromptSpec<A> withActions(@NotNull PromptActions promptActions) {
            return new PromptSpec<>(payload, answerType, defaultAnswer, countdown, check, promptActions, images);
        }

        /** The name the browser selects the prompt's view by. */
        String type() {
            return switch (payload) {
                case StartStep _ -> "start-step";
                case Confirmation _ -> "confirmation";
                case NextAction _ -> "next-action";
                case Message _ -> "message";
                case VerificationFailure _ -> "verification-failure";
                case FailureContextCapture _ -> "failure-context";
                case ProcedureEditor _ -> "procedure-editor";
            };
        }
    }

    /** The actions the browser may invoke while one prompt is open, by name, each with the request record it accepts. */
    static final class PromptActions {
        static final PromptActions NONE = new PromptActions(Map.of());

        private final Map<String, Action<?>> actions;

        private PromptActions(Map<String, Action<?>> actions) {
            this.actions = Map.copyOf(actions);
        }

        /** An action whose handler validates the request and returns what is sent back; one that drives the display is awaited on close. */
        record Action<R>(Class<R> requestType, boolean drivesDisplay, Function<R, ?> handler) {
            Object run(Object request) {
                return handler.apply(requestType.cast(request));
            }
        }

        static Builder builder() {
            return new Builder();
        }

        @NotNull Optional<Action<?>> find(@NotNull String name) {
            return Optional.ofNullable(actions.get(name));
        }

        static final class Builder {
            private final Map<String, Action<?>> actions = new HashMap<>();

            <R> Builder add(String name, Class<R> requestType, Function<R, ?> handler) {
                actions.put(name, new Action<>(requestType, false, handler));
                return this;
            }

            <R> Builder addDrivingDisplay(String name, Class<R> requestType, Function<R, ?> handler) {
                actions.put(name, new Action<>(requestType, true, handler));
                return this;
            }

            PromptActions build() {
                return new PromptActions(actions);
            }
        }
    }
}
