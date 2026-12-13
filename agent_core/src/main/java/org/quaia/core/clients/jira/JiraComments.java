// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.jira;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Splits a Markdown comment that is longer than Jira takes into consecutive comments, cut only between its sections and list items. */
public final class JiraComments {
    /** The most characters Jira takes in one comment. */
    public static final int MAX_LENGTH = 32_767;
    private static final String SECTION_BREAK = "\n\n";
    private static final String PART_HEADING = "%s (part %d of %d)";
    // Room for the widest "(part n of m)" a comment of Jira's size limits can need.
    private static final int PART_LABEL_RESERVE = " (part 99999 of 99999)".length();
    private static final Pattern TOP_LEVEL_ITEM = Pattern.compile("^(?:[-*+]|\\d+[.)]) ");

    private JiraComments() {
    }

    /**
     * The comment as one part when it fits, otherwise as parts of at most {@code maxLength} characters, each headed by the comment's
     * first line followed by {@code (part n of m)}; a section or list item longer than a part on its own becomes a part of its own.
     */
    public static @NotNull List<String> parts(@NotNull String comment, int maxLength) {
        if (comment.length() <= maxLength) {
            return List.of(comment);
        }
        var heading = comment.lines().findFirst().orElse("");
        var units = unitsOf(comment.substring(Math.min(comment.length(), heading.length() + 1)));
        var bodies = new ArrayList<String>();
        var body = new StringBuilder();
        var room = maxLength - heading.length() - PART_LABEL_RESERVE - 1;
        for (var unit : units) {
            var separator = body.isEmpty() ? "" : unit.startsSection() ? SECTION_BREAK : "\n";
            if (!body.isEmpty() && body.length() + separator.length() + unit.text().length() > room) {
                bodies.add(body.toString());
                body.setLength(0);
                separator = "";
            }
            body.append(separator).append(unit.text());
        }
        if (!body.isEmpty()) {
            bodies.add(body.toString());
        }
        var parts = new ArrayList<String>(bodies.size());
        for (int index = 0; index < bodies.size(); index++) {
            parts.add("%s\n%s".formatted(PART_HEADING.formatted(heading, index + 1, bodies.size()), bodies.get(index)));
        }
        return List.copyOf(parts);
    }

    // Each section's lines before its first top-level list item stay with that item, so a section heading never ends a part.
    private static List<Unit> unitsOf(String body) {
        var units = new ArrayList<Unit>();
        for (var section : body.split(SECTION_BREAK)) {
            if (section.isBlank()) {
                continue;
            }
            var current = new StringBuilder();
            boolean startsSection = true;
            for (var line : section.lines().toList()) {
                if (TOP_LEVEL_ITEM.matcher(line).find() && !current.isEmpty() && containsItem(current)) {
                    units.add(new Unit(current.toString(), startsSection));
                    current.setLength(0);
                    startsSection = false;
                }
                current.append(current.isEmpty() ? "" : "\n").append(line);
            }
            units.add(new Unit(current.toString(), startsSection));
        }
        return units;
    }

    private static boolean containsItem(CharSequence text) {
        return text.toString().lines().anyMatch(line -> TOP_LEVEL_ITEM.matcher(line).find());
    }

    private record Unit(String text, boolean startsSection) {
    }
}
