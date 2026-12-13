// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.reporting;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.TestCaseRun;

import java.util.List;

/** Writes the HTML test report of a run's execution results. */
@FunctionalInterface
public interface TestReporter {
    /**
     * Writes the report of the results, replacing the previous one.
     *
     * @throws RuntimeException if the report cannot be written; a cancelled report throws a
     *                          {@link java.util.concurrent.CancellationException} with the interrupt flag kept
     */
    void generateReport(@NotNull List<TestCaseRun> results);
}
