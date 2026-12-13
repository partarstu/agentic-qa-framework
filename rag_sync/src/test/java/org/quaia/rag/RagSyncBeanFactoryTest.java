// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.BeanScope;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.EmbeddingServiceModel;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.rag.extraction.DocumentExtractor;
import org.quaia.rag.sync.ConfluenceSync;
import org.quaia.rag.sync.JiraSync;
import org.quaia.rag.sync.RagSyncRoutes;
import org.quaia.rag.sync.SyncRun;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;

class RagSyncBeanFactoryTest {

    @Test
    void beanScope_shouldHoldTheRoutesTheRunnerTheSyncsAndTheClients_onTheSyncConfiguration() {
        var config = new RagSyncConfig(environment(Map.of("INTERNAL_SERVICE_API_KEY", "internal-key")));

        try (var scope = BeanScope.builder().bean(RagSyncConfig.class, config).bean(AgentConfig.class, config).build()) {
            assertThat(scope.get(RagSyncRoutes.class)).isNotNull();
            assertThat(scope.get(RagSyncCli.class)).isNotNull();
            assertThat(scope.get(SyncRun.class)).isNotNull();
            assertThat(scope.get(JiraSync.class).source()).isEqualTo(SyncSource.JIRA);
            assertThat(scope.get(ConfluenceSync.class).source()).isEqualTo(SyncSource.CONFLUENCE);
            assertThat(scope.get(JiraRestClient.class)).isNotNull();
            assertThat(scope.get(EmbeddingServiceModel.class)).isNotNull();
            assertThat(scope.get(DocumentExtractor.class)).isNotNull();
            assertThat(scope.get(AgentConfig.class)).isSameAs(config);
        }
    }

    @Test
    void beanScope_shouldGiveEveryRunItsOwnVectorIndexAndMetadataRecords() {
        var config = new RagSyncConfig(environment(Map.of()));

        try (var scope = BeanScope.builder().bean(RagSyncConfig.class, config).bean(AgentConfig.class, config).build()) {
            assertThat(scope.get(VectorIndex.class)).isNotNull().isNotSameAs(scope.get(VectorIndex.class));
            assertThat(scope.get(MetadataRecords.class)).isNotNull().isNotSameAs(scope.get(MetadataRecords.class));
        }
    }

    @Test
    void beanScope_shouldBuild_fromTheModulesConfigurationAlone() {
        try (var scope = BeanScope.builder().build()) {
            assertThat(scope.get(RagSyncConfig.class).getAgentVersion()).isEqualTo("1.0.0");
            assertThat(scope.get(AgentConfig.class)).isSameAs(scope.get(RagSyncConfig.class));
            assertThat(scope.get(RagSyncRoutes.class)).isNotNull();
        }
    }
}
