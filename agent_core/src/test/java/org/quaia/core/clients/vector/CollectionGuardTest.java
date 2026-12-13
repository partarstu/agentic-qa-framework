// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.quaia.core.clients.vector.QdrantRestClient.CollectionVectors;
import org.quaia.core.clients.vector.QdrantRestClient.VectorParams;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CollectionGuardTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IDENTITY_ID = "29bb2c05-8f4a-5367-bf92-e1b37d7d37c9";
    private static final String IDENTITY_PAYLOAD = """
            {"kind": "model-identity", "collection": "jira_issues", "model": "test-model"}""";
    private static final CollectionVectors FITTING =new CollectionVectors(Map.of("dense", new VectorParams(3, "Cosine")), Set.of());

    private QdrantRestClient qdrant;
    private CollectionGuard guard;

    @BeforeEach
    void setUp() {
        qdrant = mock(QdrantRestClient.class);
        guard = new CollectionGuard(qdrant, "rag_metadata");
    }

    @Test
    void checkSchema_shouldReadTheSchemaOnlyTheFirstTimeTheGuardSeesAFittingCollection() {
        when(qdrant.collectionVectors("jira_issues")).thenReturn(FITTING);

        guard.checkSchema("jira_issues", 3);
        guard.checkSchema("jira_issues", 3);

        verify(qdrant, times(1)).collectionVectors("jira_issues");
    }

    @Test
    void checkSchema_shouldReportEveryProblem_andCheckAgainNextTime() {
        when(qdrant.collectionVectors("jira_issues")).thenReturn(
                new CollectionVectors(Map.of("dense", new VectorParams(768, "Dot")), Set.of("sparse", "bm25")));

        assertThatThrownBy(() -> guard.checkSchema("jira_issues", 3)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("""
                        the dense vector has size 768 instead of 3; the dense vector uses Dot distance instead of cosine; \
                        it still has the sparse vector(s) ['bm25', 'sparse'] of the former hybrid mode""");
        assertThatThrownBy(() -> guard.checkSchema("jira_issues", 3)).isInstanceOf(IllegalStateException.class);
        verify(qdrant, times(2)).collectionVectors("jira_issues");
    }

    @Test
    void checkSchema_shouldReportAMissingNamedDenseVector() {
        when(qdrant.collectionVectors("jira_issues")).thenReturn(new CollectionVectors(Map.of(), Set.of()));

        assertThatThrownBy(() -> guard.checkSchema("jira_issues", 3))
                .hasMessageEndingWith("""
                        cosine distance only): the named dense vector 'dense' is missing. Recreate the collection and resync its \
                        source to migrate.""");
    }

    @Test
    void recordModelIdentity_shouldWriteTheModelUnderTheNameBasedPointIdOfTheCollection() throws Exception {
        guard.recordModelIdentity("jira_issues", "test-model");

        assertThat(writtenIdentity()).isEqualTo(JSON.readTree(IDENTITY_PAYLOAD));
    }

    @Test
    void verifyModelIdentity_shouldClaimACollectionWithoutARecordedModel() throws Exception {
        when(qdrant.retrievePayload("rag_metadata", IDENTITY_ID)).thenReturn(Optional.empty());

        guard.verifyModelIdentity("jira_issues", "test-model");

        assertThat(writtenIdentity()).isEqualTo(JSON.readTree(IDENTITY_PAYLOAD));
    }

    @Test
    void verifyModelIdentity_shouldWriteNothing_whenTheSameModelIsRecorded() throws Exception {
        when(qdrant.retrievePayload("rag_metadata", IDENTITY_ID)).thenReturn(Optional.of(JSON.readTree("{\"model\": \"test-model\"}")));

        guard.verifyModelIdentity("jira_issues", "test-model");

        verify(qdrant, never()).upsertPayload(anyString(), anyString(), any());
    }

    @Test
    void verifyModelIdentity_shouldRefuse_whenAnotherModelIsRecorded() throws Exception {
        when(qdrant.retrievePayload("rag_metadata", IDENTITY_ID)).thenReturn(Optional.of(JSON.readTree("{\"model\": \"old-model\"}")));

        assertThatThrownBy(() -> guard.verifyModelIdentity("jira_issues", "test-model")).isInstanceOf(IllegalStateException.class)
                .hasMessage("""
                        Collection 'jira_issues' holds vectors from model 'old-model', but the embedding service now uses \
                        'test-model'. Recreate the collection and reset its sync state to re-ingest.""");
    }

    @Test
    void identity_shouldNeitherBeCheckedNorRecorded_forTheMetadataCollectionItself() {
        guard.verifyModelIdentity("rag_metadata", "test-model");
        guard.recordModelIdentity("rag_metadata", "test-model");

        verifyNoInteractions(qdrant);
    }

    private JsonNode writtenIdentity() {
        var payload = ArgumentCaptor.forClass(Object.class);
        verify(qdrant).upsertPayload(eq("rag_metadata"), eq(IDENTITY_ID), payload.capture());
        return JSON.valueToTree(payload.getValue());
    }
}
