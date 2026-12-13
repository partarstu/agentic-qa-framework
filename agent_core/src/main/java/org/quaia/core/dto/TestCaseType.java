// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;

import java.util.Locale;

/** The type of test a test case is, each routed to its executing agent by its label. */
public enum TestCaseType {
    UI, API, SECURITY, PERFORMANCE, LOAD, STRESS;

    /** The label of the test case's type in the test management system. */
    public @NotNull String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
