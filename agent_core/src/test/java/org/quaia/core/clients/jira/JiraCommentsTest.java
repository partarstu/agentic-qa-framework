// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.jira;

import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class JiraCommentsTest {
    private static final String HEADING = "**Test case review**";

    @Test
    void parts_shouldKeepTheComment_whenItFitsExactly() {
        var comment = HEADING + "\n" + "x".repeat(100 - HEADING.length() - 1);

        assertThat(JiraComments.parts(comment, 100)).containsExactly(comment);
    }

    @Test
    void parts_shouldCutOnlyBetweenSectionsAndFindings_headingEachPart_leavingNothingOut() {
        var findings = IntStream.rangeClosed(1, 6)
                .mapToObj(index -> "- **[HIGH] Finding %d**\n  Suggested fix: fix %d".formatted(index, index))
                .collect(Collectors.joining("\n"));
        var comment = String.join("\n\n", HEADING + "\nReview iterations: 2, stop reason: converged.", findings,
                "**Duplicate check**\nNo duplicate test cases found.");

        var parts = JiraComments.parts(comment, 160);

        assertThat(parts).hasSizeGreaterThan(1).allSatisfy(part -> assertThat(part.length()).isLessThanOrEqualTo(160));
        for (int index = 0; index < parts.size(); index++) {
            assertThat(parts.get(index)).startsWith("%s (part %d of %d)\n".formatted(HEADING, index + 1, parts.size()));
        }
        var bodies = parts.stream().map(part -> part.substring(part.indexOf('\n') + 1)).toList();
        assertThat(String.join("\n", bodies).replace("\n\n", "\n")).as("every line of the comment, in its order")
                .isEqualTo(comment.substring(HEADING.length() + 1).replace("\n\n", "\n"));
        assertThat(bodies).allSatisfy(body -> assertThat(body).doesNotStartWith("  Suggested fix"))
                .noneSatisfy(body -> assertThat(body).endsWith("**Duplicate check**"));
    }

    @Test
    void parts_shouldKeepASectionHeadingWithItsFirstFinding() {
        var comment = String.join("\n\n", HEADING + "\n" + "a".repeat(60), "**Open findings of the test set**\n- " + "b".repeat(60));

        var parts = JiraComments.parts(comment, 120);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(1)).endsWith("**Open findings of the test set**\n- " + "b".repeat(60));
    }

    @Test
    void parts_shouldGiveAFindingLongerThanAPartAPartOfItsOwn_uncut() {
        var longFinding = "- " + "c".repeat(300);
        var comment = String.join("\n\n", HEADING + "\nshort", longFinding);

        var parts = JiraComments.parts(comment, 120);

        assertThat(parts).hasSize(2);
        assertThat(parts.get(1)).isEqualTo("%s (part 2 of 2)\n%s".formatted(HEADING, longFinding));
    }
}
