// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.TestAgentConfigs.environment;

class OrchestratorConfigTest {

    @Test
    void defaults_shouldBeTheSettingsDefaults_whenNothingIsConfigured() {
        var config = new OrchestratorConfig(environment(Map.of()));

        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
        assertThat(config.getAgentModelSettings()).isEqualTo(new ModelSettings(ThinkingEffort.MEDIUM, config.models().maxOutputTokens()));
        assertThat(config.getAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getMultiRoutingAgentPromptVersion()).isEqualTo("v1.0.0");
        assertThat(config.getTestEnvironmentLabel()).isEqualTo("Standard Test Environment");
        assertThat(config.getTestCaseDesignTaskTimeout()).isEqualTo(Duration.ofSeconds(3300));
        assertThat(config.getTestExecutionTaskTimeout()).isEqualTo(Duration.ofSeconds(500));
        assertThat(config.getSupervisedTestExecutionTaskTimeout()).isEqualTo(Duration.ofSeconds(3300));
        assertThat(config.getAgentDiscoveryPorts()).isEqualTo("8001-8007");
        assertThat(config.getAgentDiscoveryHosts()).containsExactly("http://localhost");
        assertThat(config.getAuthToken()).isEmpty();
        assertThat(config.getAgentTlsPinnedHosts()).isEmpty();
        assertThat(config.getAgentTlsPinnedCert()).isBlank();
        assertThat(config.getIssuePriorityFieldId()).isEqualTo("priority");
        assertThat(config.getAllureHome()).isEmpty();
        assertThat(config.getDashboardUsername()).isEmpty();
        assertThat(config.getDashboardPasswordHash()).isEmpty();
        assertThat(config.getDashboardJwtSecret()).isEmpty();
        assertThat(config.getDashboardJwtExpiry()).isEqualTo(Duration.ofHours(24));
        assertThat(config.getLoginRateLimitAttempts()).isEqualTo(5);
        assertThat(config.getLoginRateLimitWindow()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.getLoginRateLimitTrustedProxyHops()).isZero();
        assertThat(config.isDashboardPersistenceEnabled()).isFalse();
        assertThat(config.getDashboardCollectionName()).isEqualTo("dashboard_state");
        assertThat(config.getDashboardLogRetention()).isEqualTo(Duration.ofDays(1));
        assertThat(config.getDashboardHistoryRetention()).isEqualTo(Duration.ofDays(7));
        assertThat(config.getDashboardMaintenanceInterval()).isEqualTo(Duration.ofSeconds(3600));
        assertThat(config.getRagSyncJobName()).isEmpty();
        assertThat(config.getRagSyncJobRegion()).isEqualTo("us-central1");
        assertThat(config.getRagSyncServiceUrl()).isEmpty();
        assertThat(config.getOrchestratorApiKey()).isEmpty();
        assertThat(config.ragSync().jobTaskTimeout()).isEqualTo(Duration.ofSeconds(3600));
        assertThat(config.ragSync().lockTtl()).isEqualTo(Duration.ofSeconds(3900));
        assertThat(config.ragSync().startAllowance()).isEqualTo(Duration.ofSeconds(300));
    }

    @Test
    void configuredValues_shouldBeReadUnderTheVariablesOfTheTwin() {
        var config = new OrchestratorConfig(environment(Map.ofEntries(
                Map.entry("ORCHESTRATOR_VERSION", "8.8-smoke"),
                Map.entry("ORCHESTRATOR_THINKING_LEVEL", "none"),
                Map.entry("ORCHESTRATOR_MAX_OUTPUT_TOKENS", "2048"),
                Map.entry("ORCHESTRATOR_ROUTING_AGENT_PROMPT_VERSION", "v2.0.0"),
                Map.entry("ORCHESTRATOR_MULTI_ROUTING_AGENT_PROMPT_VERSION", "v2.1.0"),
                Map.entry("TEST_ENVIRONMENT_LABEL", "Smoke Test Environment"),
                Map.entry("TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS", "12.5"),
                Map.entry("AGENT_DISCOVERY_PORTS", "8001-8001"),
                Map.entry("AGENT_DISCOVERY_HOSTS", "http://requirements_review,http://execution_agent"),
                Map.entry("AGENT_AUTH_TOKEN", "agent-token"),
                Map.entry("AGENT_TLS_PINNED_HOSTS", "10.0.0.5, ui-agent"),
                Map.entry("AGENT_TLS_PINNED_CERT", "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"),
                Map.entry("ISSUE_PRIORITY_FIELD_ID", "customfield_10001"),
                Map.entry("ALLURE_HOME", "/opt/allure-2.34.1"),
                Map.entry("DASHBOARD_USERNAME", "smoke"),
                Map.entry("DASHBOARD_PASSWORD_HASH", "$2b$12$hash"),
                Map.entry("DASHBOARD_JWT_SECRET", "jwt-secret"),
                Map.entry("DASHBOARD_JWT_EXPIRE_HOURS", "2"),
                Map.entry("LOGIN_RATE_LIMIT_ATTEMPTS", "3"),
                Map.entry("LOGIN_RATE_LIMIT_WINDOW_SECONDS", "30"),
                Map.entry("LOGIN_RATE_LIMIT_TRUSTED_PROXY_HOPS", "1"),
                Map.entry("DASHBOARD_PERSISTENCE_ENABLED", "True"),
                Map.entry("QDRANT_DASHBOARD_COLLECTION_NAME", "smoke_dashboard"),
                Map.entry("DASHBOARD_LOG_RETENTION_DAYS", "2"),
                Map.entry("DASHBOARD_HISTORY_RETENTION_DAYS", "14"),
                Map.entry("DASHBOARD_MAINTENANCE_INTERVAL_SECONDS", "60"),
                Map.entry("RAG_SYNC_JOB_NAME", "projects/p/locations/europe-west1/jobs/rag-sync"),
                Map.entry("RAG_SYNC_JOB_REGION", "europe-west1"),
                Map.entry("RAG_SYNC_SERVICE_URL", "http://rag-sync-local:8085"),
                Map.entry("TEST_EXECUTION_TASK_TIMEOUT_SECONDS", "90"),
                Map.entry("SUPERVISED_TEST_EXECUTION_TASK_TIMEOUT_SECONDS", "1800"),
                Map.entry("ORCHESTRATOR_API_KEY", "smoke-api-key"))));

        assertThat(config.getAgentVersion()).isEqualTo("8.8-smoke");
        assertThat(config.getAgentModelSettings()).isEqualTo(new ModelSettings(ThinkingEffort.NONE, 2048));
        assertThat(config.getAgentPromptVersion()).isEqualTo("v2.0.0");
        assertThat(config.getMultiRoutingAgentPromptVersion()).isEqualTo("v2.1.0");
        assertThat(config.getTestEnvironmentLabel()).isEqualTo("Smoke Test Environment");
        assertThat(config.getTestCaseDesignTaskTimeout()).isEqualTo(Duration.ofMillis(12_500));
        assertThat(config.getTestExecutionTaskTimeout()).isEqualTo(Duration.ofSeconds(90));
        assertThat(config.getSupervisedTestExecutionTaskTimeout()).isEqualTo(Duration.ofSeconds(1800));
        assertThat(config.getAgentDiscoveryPorts()).isEqualTo("8001-8001");
        assertThat(config.getAgentDiscoveryHosts()).containsExactly("http://requirements_review", "http://execution_agent");
        assertThat(config.getAuthToken()).contains("agent-token");
        assertThat(config.getAgentTlsPinnedHosts()).containsExactly("10.0.0.5", "ui-agent");
        assertThat(config.getAgentTlsPinnedCert()).isEqualTo("-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----");
        assertThat(config.getIssuePriorityFieldId()).isEqualTo("customfield_10001");
        assertThat(config.getAllureHome()).contains("/opt/allure-2.34.1");
        assertThat(config.getDashboardUsername()).isEqualTo("smoke");
        assertThat(config.getDashboardPasswordHash()).isEqualTo("$2b$12$hash");
        assertThat(config.getDashboardJwtSecret()).isEqualTo("jwt-secret");
        assertThat(config.getDashboardJwtExpiry()).isEqualTo(Duration.ofHours(2));
        assertThat(config.getLoginRateLimitAttempts()).isEqualTo(3);
        assertThat(config.getLoginRateLimitWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.getLoginRateLimitTrustedProxyHops()).isEqualTo(1);
        assertThat(config.isDashboardPersistenceEnabled()).isTrue();
        assertThat(config.getDashboardCollectionName()).isEqualTo("smoke_dashboard");
        assertThat(config.getDashboardLogRetention()).isEqualTo(Duration.ofDays(2));
        assertThat(config.getDashboardHistoryRetention()).isEqualTo(Duration.ofDays(14));
        assertThat(config.getDashboardMaintenanceInterval()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.getRagSyncJobName()).contains("projects/p/locations/europe-west1/jobs/rag-sync");
        assertThat(config.getRagSyncJobRegion()).isEqualTo("europe-west1");
        assertThat(config.getRagSyncServiceUrl()).contains("http://rag-sync-local:8085");
        assertThat(config.getOrchestratorApiKey()).contains("smoke-api-key");
    }

    @Test
    void getOrchestratorApiKey_shouldBeEmpty_whenTheVariableIsSetBlank() {
        assertThat(new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_API_KEY", " "))).getOrchestratorApiKey()).isEmpty();
    }

    @Test
    void agentDiscoveryHosts_shouldDefaultToTheAgentBaseUrl() {
        assertThat(new OrchestratorConfig(environment(Map.of("AGENT_BASE_URL", "http://agents.example"))).getAgentDiscoveryHosts())
                .containsExactly("http://agents.example");
    }

    @Test
    void blankValues_shouldBeKept_whereTheTwinKeepsAnEmptyValue() {
        var config = new OrchestratorConfig(environment(Map.ofEntries(
                Map.entry("TEST_ENVIRONMENT_LABEL", ""),
                Map.entry("AGENT_DISCOVERY_PORTS", ""),
                Map.entry("AGENT_DISCOVERY_HOSTS", " "),
                Map.entry("ISSUE_PRIORITY_FIELD_ID", ""),
                Map.entry("ALLURE_HOME", " "),
                Map.entry("QDRANT_DASHBOARD_COLLECTION_NAME", ""),
                Map.entry("RAG_SYNC_JOB_REGION", ""),
                Map.entry("DASHBOARD_PERSISTENCE_ENABLED", ""),
                Map.entry("AGENT_AUTH_TOKEN", " "),
                Map.entry("RAG_SYNC_JOB_NAME", " "),
                Map.entry("RAG_SYNC_SERVICE_URL", ""))));

        assertThat(config.getTestEnvironmentLabel()).isEmpty();
        assertThat(config.getAgentDiscoveryPorts()).isEmpty();
        assertThat(config.getAgentDiscoveryHosts()).isEmpty();
        assertThat(config.getIssuePriorityFieldId()).isEmpty();
        assertThat(config.getAllureHome()).isEmpty();
        assertThat(config.getDashboardCollectionName()).isEmpty();
        assertThat(config.getRagSyncJobRegion()).isEmpty();
        assertThat(config.isDashboardPersistenceEnabled()).isFalse();
        assertThat(config.getAuthToken()).isEmpty();
        assertThat(config.getRagSyncJobName()).isEmpty();
        assertThat(config.getRagSyncServiceUrl()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "1", "t", "T"})
    void dashboardPersistence_shouldBeOn_forTheSharedFlagValues(String value) {
        assertThat(new OrchestratorConfig(environment(Map.of("DASHBOARD_PERSISTENCE_ENABLED", value))).isDashboardPersistenceEnabled()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS", "DASHBOARD_JWT_EXPIRE_HOURS", "LOGIN_RATE_LIMIT_ATTEMPTS",
            "LOGIN_RATE_LIMIT_WINDOW_SECONDS", "LOGIN_RATE_LIMIT_TRUSTED_PROXY_HOPS", "DASHBOARD_LOG_RETENTION_DAYS",
            "DASHBOARD_HISTORY_RETENTION_DAYS", "DASHBOARD_MAINTENANCE_INTERVAL_SECONDS"})
    void invalidNumber_shouldFailTheStart_whenSetBlankOrNoNumber(String variable) {
        assertThatThrownBy(() -> new OrchestratorConfig(environment(Map.of(variable, "")))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a correct number");
        assertThatThrownBy(() -> new OrchestratorConfig(environment(Map.of(variable, "ten")))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a correct number");
    }

    @Test
    void version_shouldBeReadFromTheTwinsVariable_notFromAnAgentVariable() {
        assertThat(new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_AGENT_VERSION", "9.9.9"))).getAgentVersion()).isEqualTo("1.0.0");
        assertThat(new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_VERSION", "5.9.9"))).getAgentVersion()).isEqualTo("5.9.9");
    }

    @Test
    void promptVersion_shouldBeTheRoutingPromptsVersion_withoutAnAgentPromptVersionSetting() {
        assertThat(new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_AGENT_PROMPT_VERSION", "v9.9.9"))).getAgentPromptVersion()).isEqualTo("v1.0.0");
    }

    @Test
    void bind_shouldBeTheSharedHostAndPort_localhost8000ByDefault_andNotTheOrchestratorsOwnVariables() {
        var defaults = new OrchestratorConfig(environment(Map.of("ORCHESTRATOR_HOST", "0.0.0.0", "ORCHESTRATOR_PORT", "9000")));
        var configured = new OrchestratorConfig(environment(Map.of("AGENT_HOST", "0.0.0.0", "PORT", "8080")));

        assertThat(defaults.getHost()).isEqualTo("localhost");
        assertThat(defaults.getStartPort()).isEqualTo(8000);
        assertThat(configured.getHost()).isEqualTo("0.0.0.0");
        assertThat(configured.getStartPort()).isEqualTo(8080);
    }

    @Test
    void getAgentAuthHeaders_shouldCarryTheAgentsTokenAsABearerAuthorization_whenATokenIsConfigured() {
        var config = new OrchestratorConfig(environment(Map.of("AGENT_AUTH_TOKEN", "secret-token")));

        assertThat(config.getAgentAuthHeaders()).isEqualTo(Map.of("Authorization", "Bearer secret-token"));
    }

    @Test
    void getAgentAuthHeaders_shouldBeEmpty_whenNoTokenIsConfigured() {
        assertThat(new OrchestratorConfig(environment(Map.of())).getAgentAuthHeaders()).isEmpty();
        assertThat(new OrchestratorConfig(environment(Map.of("AGENT_AUTH_TOKEN", ""))).getAgentAuthHeaders()).isEmpty();
    }

    @Test
    void getSourceUrl_shouldDefaultToTheTwinsRepository() {
        assertThat(new OrchestratorConfig(environment(Map.of())).getSourceUrl()).contains("https://github.com/partarstu/agentic-qa-framework");
        assertThat(new OrchestratorConfig(environment(Map.of("SOURCE_URL", "https://source.example"))).getSourceUrl()).contains("https://source.example");
    }
}
