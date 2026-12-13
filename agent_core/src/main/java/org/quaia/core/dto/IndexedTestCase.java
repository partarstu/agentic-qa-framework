// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.vector.PointId;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;
import org.quaia.core.clients.vector.sync.ContentHash;
import org.quaia.core.utils.IsoTimestamps;

import java.time.Instant;
import java.util.List;

import static java.util.Objects.requireNonNullElse;

/**
 * A test case as the test case collection stores it, the payload of its point: its compact text, the SHA-256 of that text, which
 * tells a changed test case from an unchanged one, and when it was indexed.
 */
public record IndexedTestCase(@NotNull String source, @NotNull String projectKey, @NotNull String testCaseKey, @NotNull String text,
                              @NotNull String contentHash, @NotNull String indexedAt) {
    /** The {@code source} of every stored test case. */
    public static final String SOURCE = "test_case";
    public static final String SOURCE_FIELD = "source";
    public static final String PROJECT_KEY_FIELD = "projectKey";
    public static final String TEST_CASE_KEY_FIELD = "testCaseKey";
    public static final String TEXT_FIELD = "text";
    public static final String CONTENT_HASH_FIELD = "contentHash";
    public static final String INDEXED_AT_FIELD = "indexedAt";
    private static final String POINT_ID_NAME = "quaia:test-case:%s";

    /** The test case of the project as indexed at the given time; a test case without a key is stored under the empty key. */
    public static @NotNull IndexedTestCase of(@NotNull String projectKey, @NotNull StoredTestCase testCase, @NotNull Instant indexedAt) {
        var text = testCase.plainText();
        return new IndexedTestCase(SOURCE, projectKey, requireNonNullElse(testCase.key(), ""), text, ContentHash.of(text),
                IsoTimestamps.isoUtc(indexedAt));
    }

    /** The filter of the stored test cases of the project. */
    public static @NotNull VectorFilter projectFilter(@NotNull String projectKey) {
        return new VectorFilter(List.of(new FieldCondition(SOURCE_FIELD, new MatchValue(SOURCE)),
                new FieldCondition(PROJECT_KEY_FIELD, new MatchValue(projectKey))), List.of());
    }

    /** The id of the test case's point: the name-based UUID of {@code quaia:test-case:<test case key>}, whatever the project. */
    public @NotNull PointId pointId() {
        return PointId.nameBased(POINT_ID_NAME.formatted(testCaseKey));
    }

    /** The test case as the point to index: its id, its text to embed and itself as the payload. */
    public @NotNull IndexedRecord toIndexedRecord() {
        return new IndexedRecord(pointId(), text, this);
    }
}
