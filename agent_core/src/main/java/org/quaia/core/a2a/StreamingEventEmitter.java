// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;

/**
 * Bridges live test-execution progress to the A2A streaming channel. Implementations forward each incremental event
 * (step result, precondition result, log line) to the active {@code AgentEmitter} so that streaming clients receive it
 * in real time. The abstraction is intentionally free of A2A transport types so that execution components such as
 * {@code TestExecutionContext} and {@code LogCapture} can publish progress without coupling to the transport layer.
 */
public interface StreamingEventEmitter {

    /** Signals that the given test step is about to be executed, so observers can display the current activity. */
    void emitStepStarted(@NotNull TestStep step);

    /** Signals that the given precondition is about to be executed, so observers can display the current activity. */
    void emitPreconditionStarted(@NotNull String precondition);

    void emitStepResult(@NotNull TestStepResult stepResult);

    void emitPreconditionResult(@NotNull PreconditionResult preconditionResult);

    void emitLog(@NotNull String logLine);

    /** Streams a human-readable status line, such as why the run currently waits, without a result attached. */
    void emitStatus(@NotNull String message);

    /**
     * Emitter that discards every event. Used when no streaming channel is active, e.g. in unit tests that exercise
     * the execution components in isolation.
     */
    StreamingEventEmitter NOOP = new StreamingEventEmitter() {
        @Override
        public void emitStepStarted(@NotNull TestStep step) {
        }

        @Override
        public void emitPreconditionStarted(@NotNull String precondition) {
        }

        @Override
        public void emitStepResult(@NotNull TestStepResult stepResult) {
        }

        @Override
        public void emitPreconditionResult(@NotNull PreconditionResult preconditionResult) {
        }

        @Override
        public void emitLog(@NotNull String logLine) {
        }

        @Override
        public void emitStatus(@NotNull String message) {
        }
    };
}
