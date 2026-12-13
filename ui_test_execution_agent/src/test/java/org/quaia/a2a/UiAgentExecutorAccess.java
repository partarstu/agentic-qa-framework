// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;

/** Lets the manual tests of other packages run a test case through the executor without widening its protected entry point. */
public final class UiAgentExecutorAccess {
    private UiAgentExecutorAccess() {
    }

    public static TestExecutionResult executeTestCase(@NotNull UiAgentExecutor executor, @NotNull TestCase testCase,
                                                      @NotNull StreamingEventEmitter eventEmitter) {
        return executor.executeTestCase(testCase, eventEmitter);
    }
}
