// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.quaia.core.clients.vector.MetadataRecords;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** Metadata records kept in a map, each payload stored as the JSON the Qdrant client sends, so a store reads back its own writes. */
public final class InMemoryMetadataRecords {
    private static final ObjectMapper JSON = new ObjectMapper();

    public final Map<String, JsonNode> records = new LinkedHashMap<>();
    public final MetadataRecords mock = mock(MetadataRecords.class);
    private int storedWrites;

    public InMemoryMetadataRecords() {
        lenient().doAnswer(call -> storeWrite(call.getArgument(0), call.getArgument(1))).when(mock).write(anyString(), any());
        lenient().doAnswer(call -> Optional.ofNullable(records.get(call.<String>getArgument(0)))).when(mock).read(anyString());
        lenient().doAnswer(call -> Optional.ofNullable(records.get(call.<String>getArgument(0)))).when(mock).readIfExists(anyString());
        lenient().doAnswer(call -> listed(call.getArgument(0))).when(mock).list(anyMap());
        lenient().doAnswer(call -> records.remove(call.<String>getArgument(0))).when(mock).delete(anyString());
    }

    public void store(String recordId, Map<String, Object> payload) {
        records.put(recordId, JSON.valueToTree(payload));
    }

    /**
     * Waits until this many writes are stored: a timed verification of {@code write} on another thread returns once the call is
     * recorded, before its record is stored.
     */
    public synchronized void awaitStoredWrites(int count, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (storedWrites < count) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new AssertionError("%d writes stored within %s, expected %d".formatted(storedWrites, timeout, count));
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
    }

    private synchronized Object storeWrite(String recordId, Object payload) {
        records.put(recordId, JSON.valueToTree(payload));
        storedWrites++;
        notifyAll();
        return null;
    }

    private List<JsonNode> listed(Map<String, String> fieldValues) {
        return records.values().stream()
                .filter(payload -> fieldValues.entrySet().stream()
                        .allMatch(field -> payload.path(field.getKey()).asText().equals(field.getValue())))
                .toList();
    }
}
