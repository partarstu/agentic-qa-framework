// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class DuplicateCandidatesTest {
    private static final Logger LOG = LoggerFactory.getLogger(DuplicateCandidatesTest.class);
    private static final Function<Hit, String> KEY = Hit::key;

    @Test
    void of_shouldKeepTheFirstCandidateOfEachKeyInAnyCase_andSkipBlankKeysAndTheOwnKey() {
        var first = new Hit("PROJ-1", "first");
        var candidates = DuplicateCandidates.of(List.of(first, new Hit("proj-1 ", "second"), new Hit(" ", "blank"), new Hit(null, "none"),
                new Hit("PROJ-9", "own"), new Hit("PROJ-2", "other")), KEY, " proj-9");

        assertThat(candidates.values()).extracting(Hit::text).containsExactly("first", "other");
        assertThat(candidates.byKey()).containsOnlyKeys("proj-1", "proj-2");
        assertThat(candidates.byKey().get("proj-1")).isSameAs(first);
    }

    @Test
    void of_shouldKeepEveryKey_whenNoOwnKeyIsGiven() {
        var candidates = DuplicateCandidates.of(List.of(new Hit("PROJ-1", "a"), new Hit("PROJ-2", "b")), KEY, null);

        assertThat(candidates.values()).extracting(Hit::key).containsExactly("PROJ-1", "PROJ-2");
        assertThat(candidates.isEmpty()).isFalse();
    }

    @Test
    void of_shouldBeEmpty_whenOnlyTheOwnKeyIsFound() {
        assertThat(DuplicateCandidates.of(List.of(new Hit("PROJ-1", "own")), KEY, "PROJ-1").isEmpty()).isTrue();
    }

    @Test
    void byKey_shouldBeUnmodifiable_andIndependentOfTheGivenMap() {
        var candidates = DuplicateCandidates.of(new ArrayList<>(List.of(new Hit("PROJ-1", "a"))), KEY, null);

        assertThat(candidates.byKey()).isUnmodifiable();
        assertThat(candidates.values()).isUnmodifiable();
    }

    @Test
    void keepJudged_shouldKeepTheVerdictsNamingACandidateInAnyCase_andLogAndDropTheOthers() {
        var candidates = DuplicateCandidates.of(List.of(new Hit("PROJ-1", "a"), new Hit("PROJ-2", "b")), KEY, null);
        var verdicts = List.of(new Hit(" proj-2", "kept"), new Hit("PROJ-7", "unknown"), new Hit(null, "keyless"));
        var judged = new ArrayList<Hit>();

        var messages = loggedMessagesOf(DuplicateCandidatesTest.class,
                () -> judged.addAll(candidates.keepJudged(verdicts, KEY, "PROJ-5", LOG)));

        assertThat(judged).extracting(Hit::text).containsExactly("kept");
        assertThat(messages).containsExactly(
                "The duplicate judge named PROJ-7, which is no candidate of PROJ-5; ignoring it.",
                "The duplicate judge named null, which is no candidate of PROJ-5; ignoring it.");
    }

    private record Hit(String key, String text) {
    }
}
