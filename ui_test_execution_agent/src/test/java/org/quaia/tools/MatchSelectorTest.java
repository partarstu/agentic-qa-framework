// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.quaia.knowledge_graph.model.node.UiElement;

import java.awt.Rectangle;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MatchSelectorTest {

    @Test
    @DisplayName("The best match message renders the target element, its specific data and the bounding box IDs as sections")
    void getBestElementVisualMatchUserMessage_shouldRenderTheSpecificData_whenElementIsDataDependent() {
        var element = new UiElement(UUID.randomUUID(), "day cell", "A day of the calendar.", "In the grid", "Calendar", null, true);

        var message = MatchSelector.getBestElementVisualMatchUserMessage(element, "30", List.of("1", "2"));

        assertThat(message).isEqualTo("""
                ## Target element
                day cell. A day of the calendar. In the grid

                ## Specific data of this data-dependent element
                30

                ## Bounding box IDs
                - 1
                - 2

                ## Screenshot""");
    }

    @Test
    @DisplayName("The best match message leaves out the specific data of an element which does not depend on data")
    void getBestElementVisualMatchUserMessage_shouldLeaveOutTheSpecificData_whenElementIsNotDataDependent() {
        var element = new UiElement(UUID.randomUUID(), "Save", "The save button.", "Bottom", "Form", null, false);

        var message = MatchSelector.getBestElementVisualMatchUserMessage(element, "30", List.of("1"));

        assertThat(message).doesNotContain("Specific data").contains("## Bounding box IDs\n- 1\n\n## Screenshot");
    }

    @Test
    void getIntersections_shouldKeepOnlyTheNonEmptyIntersectionsOfEveryPair() {
        var first = List.of(new Rectangle(0, 0, 10, 10), new Rectangle(50, 50, 10, 10));
        var second = List.of(new Rectangle(5, 5, 10, 10), new Rectangle(100, 100, 5, 5));

        assertThat(MatchSelector.getIntersections(first, second)).containsExactly(new Rectangle(5, 5, 5, 5));
    }

    @Test
    void getBoxesWithIds_shouldGiveEveryBoxADistinctFourCharacterIdInTheGivenOrder() {
        var boxes = List.of(new Rectangle(0, 0, 1, 1), new Rectangle(2, 2, 1, 1), new Rectangle(4, 4, 1, 1));

        var boxesWithIds = MatchSelector.getBoxesWithIds(boxes);

        assertThat(boxesWithIds.values()).containsExactlyElementsOf(boxes);
        assertThat(boxesWithIds.keySet()).hasSize(3).allMatch(id -> id.length() == 4);
    }
}
