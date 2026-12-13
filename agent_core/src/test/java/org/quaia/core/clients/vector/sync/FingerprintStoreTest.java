// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

class FingerprintStoreTest {
    private static final SyncScope SCOPE = new SyncScope("confluence", "DEV");

    private final InMemoryMetadataRecords metadata = new InMemoryMetadataRecords();
    private final FingerprintStore store = new FingerprintStore(metadata.mock);

    record Fingerprint(int version, String contentHash, List<String> pointIds) {
    }

    @Test
    void save_shouldStoreTheFingerprintUnderTheItemsRecordId_afterItsKindScopeAndItemKey() {
        store.save(SCOPE, "page:42", new Fingerprint(7, "abc", List.of("p1", "p2")));

        var stored = metadata.records.get("sync-fingerprint-confluence:DEV-page:42");
        assertThat(stored.properties()).extracting(Map.Entry::getKey)
                .containsExactly("kind", "scope", "itemKey", "version", "contentHash", "pointIds");
        assertThat(stored.path("kind").asText()).isEqualTo("sync-fingerprint");
        assertThat(stored.path("scope").asText()).isEqualTo("confluence:DEV");
        assertThat(stored.path("itemKey").asText()).isEqualTo("page:42");
    }

    @Test
    void loadScope_shouldReadEveryFingerprintOfTheScope_inOneListing_byItemKey() {
        store.save(SCOPE, "page:42", new Fingerprint(7, "abc", List.of("p1")));
        store.save(SCOPE, "attachment:9", new Fingerprint(2, "def", List.of()));
        store.save(new SyncScope("confluence", "OPS"), "page:1", new Fingerprint(1, "x", List.of()));

        var fingerprints = store.loadScope(SCOPE, Fingerprint.class);

        assertThat(fingerprints).containsExactly(
                entry("page:42", new Fingerprint(7, "abc", List.of("p1"))),
                entry("attachment:9", new Fingerprint(2, "def", List.of())));
        verify(metadata.mock).list(Map.of("kind", "sync-fingerprint", "scope", "confluence:DEV"));
    }

    @Test
    void loadScope_shouldLeaveOutListedRecordsOfAnotherKindOrScope_orWithoutAnItemKey() {
        var json = new ObjectMapper();
        var listed = List.of(
                json.valueToTree(Map.of("kind", "sync-fingerprint", "scope", "confluence:DEV", "itemKey", "page:1", "version", 1)),
                json.valueToTree(Map.of("kind", "sync-state", "scope", "confluence:DEV", "itemKey", "page:2")),
                json.valueToTree(Map.of("kind", "sync-fingerprint", "scope", "confluence:OPS", "itemKey", "page:3")),
                json.valueToTree(Map.of("kind", "sync-fingerprint", "scope", "confluence:DEV", "itemKey", "")),
                json.valueToTree(Map.of("kind", "sync-fingerprint", "scope", "confluence:DEV")));
        doReturn(listed).when(metadata.mock).list(anyMap());

        var fingerprints = store.loadScope(SCOPE, Fingerprint.class);

        assertThat(fingerprints).containsOnlyKeys("page:1");
        assertThat(fingerprints.get("page:1").version()).isEqualTo(1);
    }

    @Test
    void delete_shouldRemoveTheItemsFingerprintOnly() {
        store.save(SCOPE, "page:42", new Fingerprint(7, "abc", List.of()));
        store.save(SCOPE, "page:43", new Fingerprint(1, "def", List.of()));

        store.delete(SCOPE, "page:42");

        assertThat(metadata.records).containsOnlyKeys("sync-fingerprint-confluence:DEV-page:43");
    }
}
