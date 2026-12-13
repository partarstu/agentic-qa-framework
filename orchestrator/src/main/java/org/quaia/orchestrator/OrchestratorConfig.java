// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig.AgentVariables;
import org.quaia.core.AgentConfig;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.javalin.http.Header.AUTHORIZATION;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;

/** The settings only the orchestrator reads: the agents it discovers, the workflows, the dashboard and the RAG sync trigger. */
@Singleton
public class OrchestratorConfig extends AgentConfig {

    private final ConfigProperty<String> testEnvironmentLabel;
    private final ConfigProperty<Double> testCaseDesignTaskTimeoutSeconds;
    private final ConfigProperty<Double> testExecutionTaskTimeoutSeconds;
    private final ConfigProperty<Double> supervisedTestExecutionTaskTimeoutSeconds;
    private final ConfigProperty<String> agentDiscoveryPorts;
    private final ConfigProperty<List<String>> agentDiscoveryHosts;
    private final ConfigProperty<List<String>> agentTlsPinnedHosts;
    private final ConfigProperty<String> agentTlsPinnedCert;
    private final ConfigProperty<String> orchestratorApiKey;
    private final ConfigProperty<String> issuePriorityFieldId;
    private final ConfigProperty<String> allureHome;
    private final ConfigProperty<String> dashboardUsername;
    private final ConfigProperty<String> dashboardPasswordHash;
    private final ConfigProperty<String> dashboardJwtSecret;
    private final ConfigProperty<Integer> dashboardJwtExpireHours;
    private final ConfigProperty<Integer> loginRateLimitAttempts;
    private final ConfigProperty<Integer> loginRateLimitWindowSeconds;
    private final ConfigProperty<Integer> loginRateLimitTrustedProxyHops;
    private final ConfigProperty<Boolean> dashboardPersistenceEnabled;
    private final ConfigProperty<String> dashboardCollectionName;
    private final ConfigProperty<Integer> dashboardLogRetentionDays;
    private final ConfigProperty<Integer> dashboardHistoryRetentionDays;
    private final ConfigProperty<Integer> dashboardMaintenanceIntervalSeconds;
    private final ConfigProperty<String> ragSyncJobName;
    private final ConfigProperty<String> ragSyncJobRegion;
    private final ConfigProperty<String> ragSyncServiceUrl;
    private final ConfigProperty<String> multiRoutingAgentPromptVersion;

    @Inject
    public OrchestratorConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public OrchestratorConfig(@NotNull Function<String, String> environment) {
        super(environment, new AgentVariables("ORCHESTRATOR", "ORCHESTRATOR_VERSION", "orchestrator.routing.agent.prompt.version",
                "ORCHESTRATOR_ROUTING_AGENT_PROMPT_VERSION"));
        this.testEnvironmentLabel = loadPropertyKeepingBlank("test.environment.label", "TEST_ENVIRONMENT_LABEL");
        this.testCaseDesignTaskTimeoutSeconds = loadPropertyAsDouble("test.case.design.task.timeout.seconds",
                "TEST_CASE_DESIGN_TASK_TIMEOUT_SECONDS", false);
        this.testExecutionTaskTimeoutSeconds = loadPropertyAsDouble("test.execution.task.timeout.seconds",
                "TEST_EXECUTION_TASK_TIMEOUT_SECONDS", false);
        this.supervisedTestExecutionTaskTimeoutSeconds = loadPropertyAsDouble("supervised.test.execution.task.timeout.seconds",
                "SUPERVISED_TEST_EXECUTION_TASK_TIMEOUT_SECONDS", false);
        this.agentDiscoveryPorts = loadPropertyKeepingBlank("agent.discovery.ports", "AGENT_DISCOVERY_PORTS");
        this.agentDiscoveryHosts = new ConfigProperty<>(parseList(getPropertyKeepingBlank("agent.discovery.hosts",
                "AGENT_DISCOVERY_HOSTS").orElseGet(this::getAgentBaseUrl)), false);
        this.agentTlsPinnedHosts = new ConfigProperty<>(parseList(getPropertyKeepingBlank("agent.tls.pinned.hosts",
                "AGENT_TLS_PINNED_HOSTS").orElse("")), false);
        this.agentTlsPinnedCert = loadPropertyKeepingBlank("agent.tls.pinned.cert", "AGENT_TLS_PINNED_CERT");
        this.orchestratorApiKey = loadPropertyAsString("orchestrator.api.key", "ORCHESTRATOR_API_KEY", true);
        this.issuePriorityFieldId = loadPropertyKeepingBlank("issue.priority.field.id", "ISSUE_PRIORITY_FIELD_ID");
        this.allureHome = loadPropertyAsString("allure.home", "ALLURE_HOME", false);
        this.dashboardUsername = loadPropertyAsString("dashboard.username", "DASHBOARD_USERNAME", false);
        this.dashboardPasswordHash = loadPropertyAsString("dashboard.password.hash", "DASHBOARD_PASSWORD_HASH", true);
        this.dashboardJwtSecret = loadPropertyAsString("dashboard.jwt.secret", "DASHBOARD_JWT_SECRET", true);
        this.dashboardJwtExpireHours = loadPropertyAsInteger("dashboard.jwt.expire.hours", "DASHBOARD_JWT_EXPIRE_HOURS", false);
        this.loginRateLimitAttempts = loadPropertyAsInteger("login.rate.limit.attempts", "LOGIN_RATE_LIMIT_ATTEMPTS", false);
        this.loginRateLimitWindowSeconds = loadPropertyAsInteger("login.rate.limit.window.seconds", "LOGIN_RATE_LIMIT_WINDOW_SECONDS",
                false);
        this.loginRateLimitTrustedProxyHops = loadPropertyAsInteger("login.rate.limit.trusted.proxy.hops",
                "LOGIN_RATE_LIMIT_TRUSTED_PROXY_HOPS", false);
        this.dashboardPersistenceEnabled = loadFlagKeepingBlank("dashboard.persistence.enabled", "DASHBOARD_PERSISTENCE_ENABLED");
        this.dashboardCollectionName = loadPropertyKeepingBlank("qdrant.dashboard.collection.name", "QDRANT_DASHBOARD_COLLECTION_NAME");
        this.dashboardLogRetentionDays = loadPropertyAsInteger("dashboard.log.retention.days", "DASHBOARD_LOG_RETENTION_DAYS", false);
        this.dashboardHistoryRetentionDays = loadPropertyAsInteger("dashboard.history.retention.days",
                "DASHBOARD_HISTORY_RETENTION_DAYS", false);
        this.dashboardMaintenanceIntervalSeconds = loadPropertyAsInteger("dashboard.maintenance.interval.seconds",
                "DASHBOARD_MAINTENANCE_INTERVAL_SECONDS", false);
        this.ragSyncJobName = loadPropertyAsString("rag.sync.job.name", "RAG_SYNC_JOB_NAME", false);
        this.ragSyncJobRegion = loadPropertyKeepingBlank("rag.sync.job.region", "RAG_SYNC_JOB_REGION");
        this.ragSyncServiceUrl = loadPropertyAsString("rag.sync.service.url", "RAG_SYNC_SERVICE_URL", false);
        this.multiRoutingAgentPromptVersion = loadPropertyAsString("orchestrator.multi.routing.agent.prompt.version",
                "ORCHESTRATOR_MULTI_ROUTING_AGENT_PROMPT_VERSION", false);
    }

    /** The environment the execution agents run their test cases against, reported with every test execution result. */
    public @NotNull String getTestEnvironmentLabel() {
        return testEnvironmentLabel.value();
    }

    /** The longest the test case design of a story may take, within the orchestrator's own request timeout. */
    public @NotNull Duration getTestCaseDesignTaskTimeout() {
        return secondsToDuration(testCaseDesignTaskTimeoutSeconds.value());
    }

    /** The longest a task without a limit of its own may run on an agent, e.g. an unattended test execution or an incident creation. */
    public @NotNull Duration getTestExecutionTaskTimeout() {
        return secondsToDuration(testExecutionTaskTimeoutSeconds.value());
    }

    /**
     * The longest a task without a limit of its own may run on a supervised agent, whose operator may take long to answer, within the
     * orchestrator's own request timeout.
     */
    public @NotNull Duration getSupervisedTestExecutionTaskTimeout() {
        return secondsToDuration(supervisedTestExecutionTaskTimeoutSeconds.value());
    }

    /** The port range of the discovery candidates, as {@code <start>-<end>}; blank when the discovery is not configured. */
    public @NotNull String getAgentDiscoveryPorts() {
        return agentDiscoveryPorts.value();
    }

    /** The base URLs of the hosts the discovery probes; empty when the discovery is not configured. */
    public @NotNull List<String> getAgentDiscoveryHosts() {
        return agentDiscoveryHosts.value();
    }

    /** The agent hosts reached only over TLS 1.3 with the certificate of {@link #getAgentTlsPinnedCert()}. */
    public @NotNull List<String> getAgentTlsPinnedHosts() {
        return agentTlsPinnedHosts.value();
    }

    /** The PEM certificate the pinned hosts must present; blank when no host is pinned. */
    public @NotNull String getAgentTlsPinnedCert() {
        return agentTlsPinnedCert.value();
    }

    /** The headers of every message and cancel sent to an agent: the agents' bearer token when one is configured, none otherwise. */
    public @NotNull Map<String, String> getAgentAuthHeaders() {
        return getAuthToken()
                .map(token -> Map.of(AUTHORIZATION, bearerAuthorization(token)))
                .orElse(Map.of());
    }

    /** The key the workflow routes expect in {@code X-API-Key}; empty while it is not configured. */
    public @NotNull Optional<String> getOrchestratorApiKey() {
        return nonBlank(orchestratorApiKey);
    }

    /** The Jira field that carries an incident's priority. */
    public @NotNull String getIssuePriorityFieldId() {
        return issuePriorityFieldId.value();
    }

    /** The installation directory of the Allure command line; empty when {@code allure} is on the path. */
    public @NotNull Optional<String> getAllureHome() {
        return nonBlank(allureHome);
    }

    /** The dashboard's user; empty when the dashboard login is not configured. */
    public @NotNull String getDashboardUsername() {
        return dashboardUsername.value();
    }

    /** The bcrypt hash of the dashboard user's password; empty when it is not configured. */
    public @NotNull String getDashboardPasswordHash() {
        return dashboardPasswordHash.value();
    }

    /** The secret the dashboard's tokens are signed with; empty when it is not configured. */
    public @NotNull String getDashboardJwtSecret() {
        return dashboardJwtSecret.value();
    }

    /** How long a dashboard login token stays valid. */
    public @NotNull Duration getDashboardJwtExpiry() {
        return Duration.ofHours(dashboardJwtExpireHours.value());
    }

    /** The failed logins of one client the window allows. */
    public int getLoginRateLimitAttempts() {
        return loginRateLimitAttempts.value();
    }

    /** The window over which a client's failed logins are counted. */
    public @NotNull Duration getLoginRateLimitWindow() {
        return Duration.ofSeconds(loginRateLimitWindowSeconds.value());
    }

    /** The trusted proxies in front of the orchestrator, whose entries of {@code X-Forwarded-For} are skipped to find the client. */
    public int getLoginRateLimitTrustedProxyHops() {
        return loginRateLimitTrustedProxyHops.value();
    }

    /** Whether the dashboard's history is kept in the vector database across restarts. */
    public boolean isDashboardPersistenceEnabled() {
        return dashboardPersistenceEnabled.value();
    }

    /** The collection of the persisted dashboard history. */
    public @NotNull String getDashboardCollectionName() {
        return dashboardCollectionName.value();
    }

    /** How long persisted log lines are kept. */
    public @NotNull Duration getDashboardLogRetention() {
        return Duration.ofDays(dashboardLogRetentionDays.value());
    }

    /** How long persisted task and error records are kept. */
    public @NotNull Duration getDashboardHistoryRetention() {
        return Duration.ofDays(dashboardHistoryRetentionDays.value());
    }

    /** How often the expired persisted records are removed. */
    public @NotNull Duration getDashboardMaintenanceInterval() {
        return Duration.ofSeconds(requirePositive("DASHBOARD_MAINTENANCE_INTERVAL_SECONDS", dashboardMaintenanceIntervalSeconds.value()));
    }

    /** The Cloud Run job of the RAG sync, {@code projects/<p>/locations/<region>/jobs/<job>}; empty when the job mode is off. */
    public @NotNull Optional<String> getRagSyncJobName() {
        return nonBlank(ragSyncJobName);
    }

    /** The region of the RAG sync job. */
    public @NotNull String getRagSyncJobRegion() {
        return ragSyncJobRegion.value();
    }

    /** The local RAG sync service the sync requests are forwarded to; empty when the local mode is off. */
    public @NotNull Optional<String> getRagSyncServiceUrl() {
        return nonBlank(ragSyncServiceUrl);
    }

    public @NotNull String getMultiRoutingAgentPromptVersion() {
        return multiRoutingAgentPromptVersion.value();
    }
}
