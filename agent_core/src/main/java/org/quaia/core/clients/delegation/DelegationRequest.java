// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.delegation;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.utils.JsonMappers;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.unmodifiableMap;

/**
 * The camelCase data part of a request to the orchestrator's delegation endpoint: the capability that selects the agent, the JSON
 * object it receives, the time it may take and the optional short name the dashboard shows for the task instead of the capability.
 */
public record DelegationRequest(@NotNull String capability, @NotNull Map<String, Object> payload, double timeoutSeconds,
                                @Nullable String taskName) {
    public static final int MAX_CAPABILITY_LENGTH = 1000;
    public static final int MAX_TASK_NAME_LENGTH = 120;
    public static final int MAX_PAYLOAD_BYTES = 1_000_000;
    /** The longest time the orchestrator lets a delegated task take, whatever the request asks for. */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(1800);

    public DelegationRequest {
        requirePresent(capability, "capability");
        requirePresent(payload, "payload");
        requireLength(capability, "capability", MAX_CAPABILITY_LENGTH);
        if (taskName != null) {
            requireLength(taskName, "taskName", MAX_TASK_NAME_LENGTH);
            if (taskName.codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("taskName: must have no control characters");
            }
        }
        var size = JsonMappers.toJson(payload).getBytes(UTF_8).length;
        if (size > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("payload: has %d bytes, more than the %d allowed".formatted(size, MAX_PAYLOAD_BYTES));
        }
        if (!(timeoutSeconds > 0)) {
            throw new IllegalArgumentException("timeoutSeconds: must be greater than 0");
        }
        // Not Map.copyOf, which refuses the nulls a JSON object may hold.
        payload = unmodifiableMap(new LinkedHashMap<>(payload));
    }

    /** The time the delegated task may take, at most the given cap. */
    public @NotNull Duration timeout(@NotNull Duration cap) {
        return Duration.ofNanos(Math.round(Math.min(timeoutSeconds, cap.toSeconds()) * 1e9));
    }

    /** The name the dashboard shows for the delegated task: the task name, or the capability when the caller sent none. */
    public @NotNull String displayName() {
        return taskName == null ? capability : taskName;
    }

    private static void requireLength(String value, String field, int maxLength) {
        var length = value.codePointCount(0, value.length());
        if (length < 1 || length > maxLength) {
            throw new IllegalArgumentException("%s: must have 1 to %d characters, but has %d".formatted(field, maxLength, length));
        }
    }

    private static void requirePresent(@Nullable Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException("%s: is required".formatted(field));
        }
    }
}
