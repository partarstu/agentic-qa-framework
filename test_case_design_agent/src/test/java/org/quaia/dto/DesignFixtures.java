// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import org.quaia.design.DesignSession.RefinementNote;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.dto.ReviewFinding.FindingCategory;
import org.quaia.dto.ReviewFinding.FindingSeverity;

import java.util.List;
import java.util.Locale;

public final class DesignFixtures {
    private DesignFixtures() {
    }

    public static DesignedTestCase testCase(String name) {
        return testCase(name, null);
    }

    public static DesignedTestCase testCase(String name, @Nullable String key) {
        return new DesignedTestCase(key, List.of(), name, "s", "", null, List.of(), "P-1", List.of("AC-1"));
    }

    public static ReviewFinding finding(@Nullable String owner, FindingSeverity severity) {
        return finding(owner, severity, FindingCategory.EXPECTED_RESULT, List.of(), FindingAction.MODIFY);
    }

    public static ReviewFinding finding(@Nullable String owner, FindingSeverity severity, FindingCategory category, List<String> related,
                                        FindingAction action) {
        var label = category.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return new ReviewFinding(owner, action, severity, category.name(), "%s problem".formatted(label), "fix %s".formatted(label), null,
                related);
    }

    /** A rework note with fixed texts, which a fixed test case keeps or not. */
    public record FixedNote(boolean failed, @NotNull String reviewSection, @NotNull String line, boolean kept) implements RefinementNote {
        public FixedNote(boolean failed, @NotNull String reviewSection, @NotNull String line) {
            this(failed, reviewSection, line, false);
        }

        @Override
        public @NotNull String commentLine(@NotNull DesignedTestCase testCase) {
            return line;
        }

        @Override
        public boolean keptAfterFix(@NotNull DesignedTestCase fixed, @NotNull DesignedTestCase current) {
            return kept;
        }
    }
}
