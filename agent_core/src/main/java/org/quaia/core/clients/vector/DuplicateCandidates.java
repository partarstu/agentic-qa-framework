// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.SequencedMap;
import java.util.function.Function;

import static java.util.Collections.unmodifiableSequencedMap;

/**
 * The candidates of a duplicate check that a judge model compares an item with: one per Jira key, which is case-insensitive, the first
 * of each key, never the checked item itself; a verdict of the judge counts only for an actual candidate.
 *
 * @param byKey the candidates by their key in lower case, in the order of the search
 */
public record DuplicateCandidates<T>(@NotNull SequencedMap<String, T> byKey) {
    public DuplicateCandidates {
        byKey = unmodifiableSequencedMap(new LinkedHashMap<>(byKey));
    }

    /** The candidates with a non-blank key other than {@code ownKey}, the first of each key. */
    public static <T> @NotNull DuplicateCandidates<T> of(@NotNull Collection<T> candidates, @NotNull Function<T, String> keyOf,
                                                         @Nullable String ownKey) {
        var ownNormalisedKey = ownKey == null ? null : normalised(ownKey);
        var byKey = new LinkedHashMap<String, T>();
        for (var candidate : candidates) {
            var key = keyOf.apply(candidate);
            if (key != null && !key.isBlank() && !normalised(key).equals(ownNormalisedKey)) {
                byKey.putIfAbsent(normalised(key), candidate);
            }
        }
        return new DuplicateCandidates<>(byKey);
    }

    public boolean isEmpty() {
        return byKey.isEmpty();
    }

    public @NotNull List<T> values() {
        return List.copyOf(byKey.values());
    }

    /**
     * The verdicts that name an actual candidate; the judge's answer is untrusted, so each other verdict is dropped and logged on the
     * caller's logger.
     */
    public <V> @NotNull List<V> keepJudged(@NotNull Collection<V> verdicts, @NotNull Function<V, String> keyOf,
                                           @NotNull String checkedItem, @NotNull Logger log) {
        var judged = new ArrayList<V>(verdicts.size());
        for (var verdict : verdicts) {
            var key = keyOf.apply(verdict);
            if (key != null && byKey.containsKey(normalised(key))) {
                judged.add(verdict);
            } else {
                log.warn("The duplicate judge named {}, which is no candidate of {}; ignoring it.", key, checkedItem);
            }
        }
        return List.copyOf(judged);
    }

    private static String normalised(String key) {
        return key.strip().toLowerCase(Locale.ROOT);
    }
}
