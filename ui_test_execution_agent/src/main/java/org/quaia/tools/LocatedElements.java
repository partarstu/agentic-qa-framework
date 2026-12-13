// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.jetbrains.annotations.NotNull;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.tools.ElementLocatorTools.LocatedElementInfo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.util.stream.Collectors.joining;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;

/**
 * The UI elements located since the current atomic step started, so that the mouse tools act only on a point which a location
 * produced instead of one a model made up. Thread-safe, because the location and mouse tools of one step may run in parallel.
 */
@UiAgentRequestScope
public class LocatedElements {
    private final List<LocatedElementInfo> elements = new CopyOnWriteArrayList<>();

    /** Forgets the elements of the previous atomic step. */
    public void startNewStep() {
        elements.clear();
    }

    void add(@NotNull LocatedElementInfo element) {
        elements.add(element);
    }

    /** Throws a retryable tool error unless the normalized point is the centre of, or lies inside, an element located in this step. */
    void requireLocatedPoint(int x, int y) {
        if (elements.stream().anyMatch(element -> contains(element, x, y))) {
            return;
        }
        if (elements.isEmpty()) {
            throw retryable(("No UI element has been located in this step, so the point (%s, %s) is not a located position. Locate the " +
                    "target UI element first and use the center coordinates which the location tool returns.").formatted(x, y));
        }
        throw retryable(("The point (%s, %s) lies outside every UI element located in this step. Use the center coordinates which " +
                "the location tool returned: %s.").formatted(x, y, describeCenters()));
    }

    private static boolean contains(LocatedElementInfo element, int x, int y) {
        if (element.centerXCoordinate() == x && element.centerYCoordinate() == y) {
            return true;
        }
        var region = element.elementScreenRegion();
        return region != null && x >= region.x() && x <= region.x() + region.width() && y >= region.y()
                && y <= region.y() + region.height();
    }

    private String describeCenters() {
        return elements.stream()
                .map(element -> "'%s' at (%s, %s)".formatted(element.name(), element.centerXCoordinate(), element.centerYCoordinate()))
                .collect(joining(", "));
    }
}
