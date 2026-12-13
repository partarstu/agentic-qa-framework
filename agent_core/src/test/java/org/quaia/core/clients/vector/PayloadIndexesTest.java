// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.QdrantSettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PayloadIndexesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "jira_issues          | projectKey,issueType,status",
            "rag_metadata         | scope,kind",
            "confluence_documents | source,spaceKey,pageId,attachmentId,documentName,contentKind",
            "sharepoint_documents | source,driveId,folderPath,folderAncestors,attachmentId,documentName,contentKind",
            "test_cases           | projectKey,testCaseKey"})
    void fieldsOf_shouldBeTheFieldsTheQueriesOfTheConfiguredCollectionFilterBy(String collection, String fields) {
        assertThat(indexes(configWith("test_cases")).fieldsOf(collection)).containsExactly(fields.split(","));
    }

    @Test
    void fieldsOf_shouldBeNone_forACollectionThatIsNotConfigured() {
        assertThat(indexes(configWith("test_cases")).fieldsOf("dashboard_history")).isEmpty();
    }

    @Test
    void fieldsOf_shouldTakeTheKindListedFirst_whenTwoKindsShareOneConfiguredName() {
        assertThat(indexes(configWith("jira_issues")).fieldsOf("jira_issues")).containsExactly("projectKey", "issueType", "status");
    }

    private static PayloadIndexes indexes(AgentConfig config) {
        return new PayloadIndexes(mock(QdrantRestClient.class), config.qdrant());
    }

    private static AgentConfig configWith(String testCasesCollection) {
        var config = mock(AgentConfig.class);
        when(config.qdrant()).thenReturn(new QdrantSettings(null,
                Optional.empty(),
                null,
                "jira_issues",
                "rag_metadata",
                "confluence_documents",
                "sharepoint_documents",
                testCasesCollection,
                0));
        return config;
    }
}
