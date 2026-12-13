// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.NotNull;

import java.util.Base64;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.StreamSupport;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Reads what the streamed events of an A2A task carry: its id, its state and the text of its artifacts. */
public final class A2aTaskEvents {
    private static final ObjectMapper JSON = new ObjectMapper();

    private A2aTaskEvents() {
    }

    /** The text of the named artifact, its chunks joined in the order they arrived, text parts and file parts alike. */
    public static @NotNull String artifactText(@NotNull List<JsonNode> events, @NotNull String artifactName) {
        var text = new StringBuilder();
        events.stream()
                .map(event -> event.path("artifactUpdate").path("artifact"))
                .filter(artifact -> artifactName.equals(artifact.path("name").asText()))
                .flatMap(artifact -> StreamSupport.stream(artifact.path("parts").spliterator(), false))
                .forEach(part -> text.append(partText(part)));
        if (text.isEmpty()) {
            throw new AssertionError("No artifact %s in %s".formatted(artifactName, events));
        }
        return text.toString();
    }

    /** The JSON lines of the named artifact, blank lines left out. */
    public static @NotNull List<JsonNode> artifactLines(@NotNull List<JsonNode> events, @NotNull String artifactName) {
        return artifactText(events, artifactName).lines().filter(line -> !line.isBlank()).map(A2aTaskEvents::readJson).toList();
    }

    public static @NotNull String taskIdOf(@NotNull List<JsonNode> events) {
        return events.stream()
                .map(event -> event.path("statusUpdate").path("taskId").asText(event.path("task").path("id").asText()))
                .filter(id -> !id.isEmpty())
                .findFirst()
                .orElseThrow(() -> new AssertionError("No event names the task: %s".formatted(events)));
    }

    public static @NotNull Predicate<JsonNode> inState(@NotNull String state) {
        return event -> state.equals(event.path("statusUpdate").path("status").path("state")
                .asText(event.path("task").path("status").path("state").asText()));
    }

    public static @NotNull JsonNode readJson(@NotNull String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Not JSON: %s".formatted(json), e);
        }
    }

    private static String partText(JsonNode part) {
        if (part.hasNonNull("text")) {
            return part.path("text").asText();
        }
        return new String(Base64.getDecoder().decode(part.path("raw").asText()), UTF_8);
    }
}
