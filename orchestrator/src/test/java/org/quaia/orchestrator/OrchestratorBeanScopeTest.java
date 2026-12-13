// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.spec.AgentCard;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.VectorIndex;
import org.quaia.orchestrator.a2a.DelegationExecutor;
import org.quaia.orchestrator.agents.AgentRegistry;
import org.quaia.orchestrator.agents.AgentRouter;
import org.quaia.orchestrator.agents.TaskArtifacts;
import org.quaia.orchestrator.agents.TaskDispatcher;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer;
import org.quaia.orchestrator.dashboard.DashboardLogBuffer.LogEntry;
import org.quaia.orchestrator.dashboard.DashboardStateMaintenance;
import org.quaia.orchestrator.dashboard.DashboardStateStore;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.dashboard.StreamingHub;
import org.quaia.orchestrator.dashboard.TaskHistory;
import org.quaia.orchestrator.reporting.TestReporter;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.orchestrator.TestOrchestratorConfig.startableWith;

class OrchestratorBeanScopeTest {
    private static final Logger LOG = LoggerFactory.getLogger(OrchestratorBeanScopeTest.class);

    @Test
    void scopeBuilds_fromTheModulesConfiguration() {
        try (var scope = scope()) {
            var config = scope.get(OrchestratorConfig.class);

            assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
            assertThat(scope.get(AgentConfig.class)).isSameAs(config);
            assertThat(scope.get(OrchestratorServer.class)).isNotNull();
            assertThat(scope.get(AgentRegistry.class)).isSameAs(scope.get(AgentRegistry.class));
            assertThat(scope.get(ErrorRecorder.class)).isNotNull();
            assertThat(scope.get(ErrorHistory.class)).isSameAs(scope.get(ErrorHistory.class));
        }
    }

    @Test
    void delegation_shouldServeTheDelegationExecutorWithTheDelegationCard_andTheCommandLineBeOneBean() {
        try (var scope = scope()) {
            assertThat(scope.get(AgentExecutor.class)).isInstanceOf(DelegationExecutor.class).isSameAs(scope.get(DelegationExecutor.class));
            assertThat(scope.get(AgentCard.class).name()).isEqualTo("QuAIA Orchestrator");
            assertThat(scope.get(AgentExecutionResource.class).agentCard()).isSameAs(scope.get(AgentCard.class));
        }
    }

    @Test
    void routingAndExtraction_shouldBeOneBeanEach_builtOnTheConfiguredModel() {
        try (var scope = scope()) {
            assertThat(scope.get(AgentRouter.class)).isNotNull().isSameAs(scope.get(AgentRouter.class));
        }
    }

    @Test
    void dispatch_shouldBeOneDispatcherAndOneArtifactReader() {
        try (var scope = scope()) {
            assertThat(scope.get(TaskDispatcher.class)).isNotNull().isSameAs(scope.get(TaskDispatcher.class));
            assertThat(scope.get(TaskArtifacts.class)).isNotNull().isSameAs(scope.get(TaskArtifacts.class));
        }
    }

    @Test
    void dashboardBeans_shouldBeOneEach_andTheLogBufferTakeTheLinesOfTheProcess_untilTheScopeCloses() {
        DashboardLogBuffer logBuffer;
        try (var scope = scope()) {
            logBuffer = scope.get(DashboardLogBuffer.class);
            for (var type : List.of(TaskHistory.class, StreamingHub.class, DashboardStateStore.class, DashboardStateMaintenance.class,
                    DashboardLogBuffer.class)) {
                assertThat(scope.get(type)).as(type.getSimpleName()).isNotNull().isSameAs(scope.get(type));
            }

            LOG.info("Logged while the orchestrator runs");
        }
        LOG.info("Logged after the orchestrator stopped");

        assertThat(logBuffer.page(Integer.MAX_VALUE, 0, null)).extracting(LogEntry::message)
                .contains("Logged while the orchestrator runs")
                .doesNotContain("Logged after the orchestrator stopped");
    }

    @Test
    void testReporter_shouldBeTheAllureReport() {
        try (var scope = scope()) {
            assertThat(scope.get(TestReporter.class).getClass().getSimpleName()).isEqualTo("AllureReport");
        }
    }

    @Test
    void oneMetadataRecordsBean_shouldServeTheWholeProcess_whileEveryVectorIndexStaysPerRun() {
        try (var scope = scope()) {
            assertThat(scope.get(MetadataRecords.class)).isNotNull().isSameAs(scope.get(MetadataRecords.class));
            assertThat(scope.get(VectorIndex.class)).isNotSameAs(scope.get(VectorIndex.class));
        }
    }

    private static BeanScope scope() {
        var config = startableWith(Map.of());
        return BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config).build();
    }
}
