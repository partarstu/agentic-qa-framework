// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import io.avaje.inject.Primary;
import org.a2aproject.sdk.spec.AgentCard;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.PinnedTlsClients;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.orchestrator.a2a.DelegationExecutor;
import org.quaia.orchestrator.reporting.AllureReport;
import org.quaia.orchestrator.reporting.TestReporter;

import java.nio.file.Path;
import java.util.Set;

/** The clients of the external services that the orchestrator shares between its subsystems for the life of the process. */
@Factory
class OrchestratorBeanFactory {

    // One instance for the sync trigger and the dashboard, where agent_core gives each run its own.
    @Bean
    @Primary
    MetadataRecords metadataRecords(OrchestratorConfig config) {
        return MetadataRecords.ofMetadataCollection(config);
    }

    @Bean
    A2aAgentClient a2aAgentClient(OrchestratorConfig config) {
        return new A2aAgentClient(new PinnedTlsClients(config.getAgentTlsPinnedCert(), Set.copyOf(config.getAgentTlsPinnedHosts())));
    }

    @Bean
    AgentCard delegationAgentCard(OrchestratorConfig config) {
        return DelegationExecutor.cardOf(config);
    }

    // The reports are written under the working directory, where the deployment mounts the report directory.
    @Bean
    TestReporter testReporter(OrchestratorConfig config) {
        return new AllureReport(Path.of("").toAbsolutePath(), config.getAllureHome().orElse(null));
    }
}
