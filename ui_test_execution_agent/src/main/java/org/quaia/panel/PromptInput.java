// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** Checks of the answers and action requests a browser sends, each throwing {@link PromptInputException} on invalid input. */
final class PromptInput {
    static final int MAX_TEXT_LENGTH = 5000;
    static final int MAX_QUERY_LENGTH = 500;
    static final int MAX_LIST_SIZE = 200;

    private PromptInput() {
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new PromptInputException(message);
        }
    }

    static <T> T present(@Nullable T value, String name) {
        require(value != null, "%s is missing".formatted(name));
        return value;
    }

    static String text(@Nullable String value, String name) {
        return text(value, MAX_TEXT_LENGTH, name);
    }

    static String text(@Nullable String value, int maxLength, String name) {
        var present = present(value, name);
        require(present.length() <= maxLength, "%s is longer than %d characters".formatted(name, maxLength));
        return present;
    }

    static List<String> texts(@Nullable List<String> values, String name) {
        list(values, name).forEach(value -> text(value, name));
        return values;
    }

    static <T extends Collection<?>> T list(@Nullable T values, String name) {
        var present = present(values, name);
        require(present.size() <= MAX_LIST_SIZE, "%s has more than %d entries".formatted(name, MAX_LIST_SIZE));
        require(present.stream().allMatch(Objects::nonNull), "%s has an empty entry".formatted(name));
        return present;
    }

    /** Rejects an answer or an action request whose content is invalid; its message is shown to the operator. */
    static final class PromptInputException extends RuntimeException {
        PromptInputException(String message) {
            super(message);
        }
    }
}
