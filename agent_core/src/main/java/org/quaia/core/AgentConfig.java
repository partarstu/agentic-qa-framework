// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.BudgetSettings;
import org.quaia.core.config.ConfigSource;
import org.quaia.core.config.ConfluenceSettings;
import org.quaia.core.config.DocumentRetrievalSettings;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.config.EmbeddingServiceSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.ModelProviderSettings;
import org.quaia.core.config.PromptGuardSettings;
import org.quaia.core.config.QdrantSettings;
import org.quaia.core.config.RagSyncSettings;
import org.quaia.core.config.SharePointSettings;
import org.quaia.core.config.TelemetrySettings;
import org.quaia.core.config.TestManagementSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.model.ModelFactory.ModelSettings;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/** The settings every agent and service reads: its runtime, the execution agents' sub-agents and the setting group of each concern. */
@Singleton
public class AgentConfig extends ConfigSource {
    private static final String ORCHESTRATOR_DELEGATION_PATH = "/a2a";

    // Main Config
    private final ConfigProperty<Integer> startPort;
    private final ConfigProperty<String> host;
    private final ConfigProperty<String> externalUrl;
    private final ConfigProperty<String> agentAuthToken;
    private final ConfigProperty<String> agentTlsCert;
    private final ConfigProperty<String> agentTlsKey;
    private final ConfigProperty<String> agentVersion;
    private final ConfigProperty<String> modelName;
    private final ConfigProperty<String> sourceUrl;
    private final ConfigProperty<String> agentBaseUrl;
    private final ConfigProperty<String> promptOverridesDir;
    private final ConfigProperty<String> internalServiceApiKey;
    private final ConfigProperty<String> orchestratorUrl;

    // Timeout and Retry Config
    private final ConfigProperty<Integer> maxConcurrentTasks;
    private final ConfigProperty<Integer> maxRetries;
    private final ConfigProperty<Integer> testStepExecutionRetryTimeoutMillis;
    private final ConfigProperty<Integer> testStepExecutionRetryIntervalMillis;

    // The QuAIA agent's own settings, absent for an agent without them
    private final @Nullable ModelSettings agentModelSettings;
    private final @Nullable ConfigProperty<String> agentPromptVersion;

    // Precondition Agent
    private final String preconditionAgentModel;
    private final ConfigProperty<String> preconditionAgentPromptVersion;

    // Test Step Action Agent
    private final String testStepActionAgentModel;
    private final ConfigProperty<String> testStepActionAgentPromptVersion;

    // Test Data
    private final ConfigProperty<String> testDataFolder;
    private final ConfigProperty<Pattern> sensitiveDataKeyPattern;

    // Setting groups
    private final ModelProviderSettings models;
    private final PromptGuardSettings promptGuard;
    private final QdrantSettings qdrant;
    private final EmbeddingServiceSettings embeddingService;
    private final DocumentConversionSettings documentConversion;
    private final JiraSettings jira;
    private final ConfluenceSettings confluence;
    private final AtlassianMcpSettings atlassianMcp;
    private final TestManagementSettings testManagement;
    private final SharePointSettings sharePoint;
    private final DocumentRetrievalSettings documentRetrieval;
    private final RagSyncSettings ragSync;
    private final BudgetSettings budgets;
    private final TelemetrySettings telemetry;

    /**
     * The variables a QuAIA agent reads its own settings under.
     *
     * @param variablePrefix        the prefix of its model settings, e.g. {@code INCIDENT_CREATION}; its properties use it in lower
     *                              case with dots
     * @param versionVariable       the variable of its version
     * @param promptVersionKey      the property key of its main prompt's version
     * @param promptVersionVariable the variable of its main prompt's version
     */
    public record AgentVariables(@NotNull String variablePrefix, @NotNull String versionVariable, @NotNull String promptVersionKey,
                                 @NotNull String promptVersionVariable) {

        /** The variables of an agent named by its prefix alone: {@code <prefix>_AGENT_VERSION} and {@code <prefix>_AGENT_PROMPT_VERSION}. */
        public static @NotNull AgentVariables of(@NotNull String variablePrefix) {
            return new AgentVariables(variablePrefix, "%s_AGENT_VERSION".formatted(variablePrefix),
                    "%s.agent.prompt.version".formatted(propertyPrefixOf(variablePrefix)),
                    "%s_AGENT_PROMPT_VERSION".formatted(variablePrefix));
        }
    }

    @Inject
    public AgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from, {@code null} for a variable that is not set */
    public AgentConfig(@NotNull Function<String, String> environment) {
        this(List.of(), environment, null);
    }

    /** @param sharedConfigFiles the shared files whose defaults override those of {@code agent-core.properties}, in their order */
    protected AgentConfig(@NotNull List<String> sharedConfigFiles, @NotNull Function<String, String> environment) {
        this(sharedConfigFiles, environment, null);
    }

    /** A QuAIA agent's configuration, with its version, its main prompt's version and its model settings read under its variables. */
    protected AgentConfig(@NotNull Function<String, String> environment, @NotNull AgentVariables agent) {
        this(List.of(), environment, agent);
    }

    private AgentConfig(List<String> sharedConfigFiles, Function<String, String> environment, @Nullable AgentVariables agent) {
        super(sharedConfigFiles, environment);

        // The port and the base URL must be assigned before EXTERNAL_URL, whose default is the base URL with the external port
        this.startPort = loadPropertyAsInteger("port", "PORT", false);
        requirePositive("PORT", startPort.value());
        this.host = getRequiredProperty("host", "AGENT_HOST", false);
        this.agentBaseUrl = loadPropertyAsString("agent.base.url", "AGENT_BASE_URL", false);
        int externalPort = getProperty("external.port", "EXTERNAL_PORT", false)
                .map(value -> parseNumber("external.port", value, Integer::parseInt))
                .orElse(startPort.value());
        this.externalUrl = new ConfigProperty<>(getProperty("external.url", "EXTERNAL_URL", false)
                .orElseGet(() -> "%s:%d".formatted(agentBaseUrl.value(), externalPort)), false);
        this.agentAuthToken = loadPropertyAsString("agent.auth.token", "AGENT_AUTH_TOKEN", true);
        this.agentTlsCert = loadPropertyAsString("agent.tls.cert", "AGENT_TLS_CERT", true);
        this.agentTlsKey = loadPropertyAsString("agent.tls.key", "AGENT_TLS_KEY", true);
        this.agentVersion = getRequiredProperty("agent.version", agent == null ? "AGENT_VERSION" : agent.versionVariable(), false);
        this.modelName = loadPropertyAsString("model.name", "MODEL_NAME", false);
        this.sourceUrl = loadPropertyAsString("source.url", "SOURCE_URL", false);
        this.promptOverridesDir = loadPropertyAsString("prompt.overrides.dir", "PROMPT_OVERRIDES_DIR", false);
        this.internalServiceApiKey = loadPropertyAsString("internal.service.api.key", "INTERNAL_SERVICE_API_KEY", true);
        this.orchestratorUrl = loadPropertyAsString("orchestrator.url", "ORCHESTRATOR_URL", false);

        this.maxConcurrentTasks = loadPropertyAsInteger("agent.max.concurrent.tasks", "AGENT_MAX_CONCURRENT_TASKS", false);
        requirePositive("AGENT_MAX_CONCURRENT_TASKS", maxConcurrentTasks.value());

        // Timeout and Retry Config
        this.maxRetries = loadPropertyAsInteger("model.max.retries", "MAX_RETRIES", false);
        this.testStepExecutionRetryTimeoutMillis = loadPropertyAsInteger(
                "test.step.execution.retry.timeout.millis", "TEST_STEP_EXECUTION_RETRY_TIMEOUT_MILLIS", false);
        this.testStepExecutionRetryIntervalMillis = loadPropertyAsInteger(
                "test.step.execution.retry.interval.millis", "TEST_STEP_EXECUTION_RETRY_INTERVAL_MILLIS", false);

        this.preconditionAgentPromptVersion = loadPropertyAsString(
                "precondition.agent.prompt.version", "PRECONDITION_AGENT_PROMPT_VERSION", false);
        this.testStepActionAgentPromptVersion = loadPropertyAsString(
                "test.step.action.agent.prompt.version", "TEST_STEP_ACTION_AGENT_PROMPT_VERSION", false);

        // Test data
        this.testDataFolder = loadPropertyAsString("test.data.folder", "TEST_DATA_FOLDER", false);
        this.sensitiveDataKeyPattern = loadProperty("sensitive.data.key.pattern", "SENSITIVE_DATA_KEY_PATTERN", Pattern::compile, false);

        // Setting groups
        this.models = ModelProviderSettings.load(this);
        this.promptGuard = PromptGuardSettings.load(this);
        this.qdrant = QdrantSettings.load(this);
        this.embeddingService = EmbeddingServiceSettings.load(this);
        this.documentConversion = DocumentConversionSettings.load(this);
        this.jira = JiraSettings.load(this);
        this.confluence = ConfluenceSettings.load(this);
        this.atlassianMcp = AtlassianMcpSettings.load(this);
        this.testManagement = TestManagementSettings.load(this);
        this.sharePoint = SharePointSettings.load(this);
        this.documentRetrieval = DocumentRetrievalSettings.load(this);
        this.ragSync = RagSyncSettings.load(this);
        this.budgets = BudgetSettings.load(this);
        this.telemetry = TelemetrySettings.load(this);

        this.preconditionAgentModel = loadSubAgentModel("precondition.agent", "PRECONDITION_AGENT");
        this.testStepActionAgentModel = loadSubAgentModel("test.step.action.agent", "TEST_STEP_ACTION_AGENT");
        if (agent == null) {
            this.agentModelSettings = null;
            this.agentPromptVersion = null;
        } else {
            requirePositive("MAX_OUTPUT_TOKENS", models.maxOutputTokens());
            this.agentModelSettings = modelSettingsOf(agent.variablePrefix());
            this.agentPromptVersion = loadPropertyAsString(agent.promptVersionKey(), agent.promptVersionVariable(), false);
        }
    }

    /**
     * The address of a sub-agent's model, read from {@code <key>.model.name} and {@code <key>.model.provider}
     * ({@code <VARIABLE>_MODEL_NAME} and {@code <VARIABLE>_MODEL_PROVIDER}).
     *
     * @throws IllegalArgumentException naming the variable if the provider is not supported
     */
    protected final @NotNull String loadSubAgentModel(@NotNull String keyPrefix, @NotNull String variablePrefix) {
        var modelName = loadPropertyAsString("%s.model.name".formatted(keyPrefix), "%s_MODEL_NAME".formatted(variablePrefix), false);
        var providerVariable = "%s_MODEL_PROVIDER".formatted(variablePrefix);
        var provider = loadPropertyAsString("%s.model.provider".formatted(keyPrefix), providerVariable, false);
        return models.addressOf(providerVariable, provider.value(), modelName.value());
    }

    /**
     * The thinking effort and the output cap read under a prefix, which an agent's in-process sub-agents may have of their own:
     * {@code <prefix>_THINKING_LEVEL} ({@code none} turns thinking off) and {@code <prefix>_MAX_OUTPUT_TOKENS}, which
     * falls back to the shared {@code MAX_OUTPUT_TOKENS}.
     *
     * @throws IllegalArgumentException naming the variable if the thinking level is unknown or the output cap is not positive
     */
    protected final @NotNull ModelSettings modelSettingsOf(@NotNull String variablePrefix) {
        var propertyPrefix = propertyPrefixOf(variablePrefix);
        var thinkingEffort = loadThinkingEffort("%s.thinking.level".formatted(propertyPrefix),
                "%s_THINKING_LEVEL".formatted(variablePrefix)).value();
        var maxOutputTokens = loadOptionalPositiveInteger("%s.max.output.tokens".formatted(propertyPrefix),
                "%s_MAX_OUTPUT_TOKENS".formatted(variablePrefix)).value();
        return new ModelSettings(thinkingEffort, maxOutputTokens != null ? maxOutputTokens : models.maxOutputTokens());
    }

    private static String propertyPrefixOf(String variablePrefix) {
        return variablePrefix.toLowerCase(Locale.ROOT).replace('_', '.');
    }

    /** The thinking effort and the output cap of a QuAIA agent's main model. */
    public @NotNull ModelSettings getAgentModelSettings() {
        return requireNonNull(agentModelSettings, "The agent reads no model settings of its own");
    }

    /** The version of a QuAIA agent's main prompt, e.g. {@code v1.0.0}. */
    public @NotNull String getAgentPromptVersion() {
        return requireNonNull(agentPromptVersion, "The agent reads no prompt version of its own").value();
    }

    // -----------------------------------------------------
    // Main Config
    public int getStartPort() {
        return startPort.value();
    }

    public String getHost() {
        return host.value();
    }

    public String getExternalUrl() {
        return externalUrl.value();
    }

    public String getAgentVersion() {
        return agentVersion.value();
    }

    /** The prefixed name of the model the agent works with, which its card advertises. */
    public @NotNull String getModelName() {
        return modelName.value();
    }

    /**
     * Shared secret required as a {@code Bearer} token on requests to the main endpoint. An empty value means
     * authentication is disabled (intended only for local/dev runs).
     */
    public Optional<String> getAuthToken() {
        return nonBlank(agentAuthToken);
    }

    /** The PEM certificate the main endpoint serves TLS with, together with {@link #getTlsKey()}; empty for plain HTTP. */
    public Optional<String> getTlsCert() {
        return nonBlank(agentTlsCert);
    }

    /** The PEM private key (PKCS#8) of {@link #getTlsCert()}. */
    public Optional<String> getTlsKey() {
        return nonBlank(agentTlsKey);
    }

    /** The repository URL of the agent's Corresponding Source (AGPL-3.0 section 13); empty when the agent offers none. */
    public Optional<String> getSourceUrl() {
        return nonBlank(sourceUrl);
    }

    /** The scheme and host the agent card of a QuAIA agent advertises, without its port. */
    public @NotNull String getAgentBaseUrl() {
        return agentBaseUrl.value();
    }

    /** The directory whose prompt files replace the bundled ones at the same relative path; empty when overrides are off. */
    public @NotNull Optional<Path> getPromptOverridesDir() {
        return nonBlank(promptOverridesDir).map(Path::of);
    }

    /** The key the internal QuAIA services expect in the {@code X-API-Key} header. */
    public Optional<String> getInternalServiceApiKey() {
        return nonBlank(internalServiceApiKey);
    }

    /** The orchestrator's A2A endpoint, through which an agent delegates a request to another agent. */
    public @NotNull String getOrchestratorDelegationUrl() {
        return orchestratorUrl.value() + ORCHESTRATOR_DELEGATION_PATH;
    }

    /** How many tasks a QuAIA agent that answers a task with one structured result runs at the same time; execution agents run one. */
    public int getMaxConcurrentTasks() {
        return maxConcurrentTasks.value();
    }

    // -----------------------------------------------------
    // Timeout and Retry Config
    public int getMaxRetries() {
        return maxRetries.value();
    }

    public RetryPolicy getActionRetryPolicy() {
        return new RetryPolicy(
                maxRetries.value(),
                testStepExecutionRetryIntervalMillis.value(),
                testStepExecutionRetryTimeoutMillis.value());
    }

    /** How often a failing tool may be called again in a row, without a time limit, before the agent's run ends. */
    public RetryPolicy getToolRetryPolicy() {
        return new RetryPolicy(maxRetries.value(), 0, 0);
    }

    // -----------------------------------------------------
    // Precondition Agent
    /** The address of the precondition action agent's model, its provider prefix and its name. */
    public @NotNull String getPreconditionActionAgentModel() {
        return preconditionAgentModel;
    }

    public String getPreconditionAgentPromptVersion() {
        return preconditionAgentPromptVersion.value();
    }

    // Test Step Action Agent
    /** The address of the test step action agent's model, its provider prefix and its name. */
    public @NotNull String getTestStepActionAgentModel() {
        return testStepActionAgentModel;
    }

    public String getTestStepActionAgentPromptVersion() {
        return testStepActionAgentPromptVersion.value();
    }

    // -----------------------------------------------------
    // Test Data

    /**
     * The only folder the test context data tools may read files from, resolved against the agent's working directory when
     * relative.
     */
    public String getTestDataFolder() {
        return testDataFolder.value();
    }

    /**
     * Data keys whose values are treated as secrets: they are masked everywhere except at the tool boundary that consumes
     * them.
     */
    public Pattern getSensitiveDataKeyPattern() {
        return sensitiveDataKeyPattern.value();
    }

    // -----------------------------------------------------
    // Setting groups
    public @NotNull ModelProviderSettings models() {
        return models;
    }

    public @NotNull PromptGuardSettings promptGuard() {
        return promptGuard;
    }

    public @NotNull QdrantSettings qdrant() {
        return qdrant;
    }

    public @NotNull EmbeddingServiceSettings embeddingService() {
        return embeddingService;
    }

    public @NotNull DocumentConversionSettings documentConversion() {
        return documentConversion;
    }

    public @NotNull JiraSettings jira() {
        return jira;
    }

    public @NotNull ConfluenceSettings confluence() {
        return confluence;
    }

    public @NotNull AtlassianMcpSettings atlassianMcp() {
        return atlassianMcp;
    }

    public @NotNull TestManagementSettings testManagement() {
        return testManagement;
    }

    public @NotNull SharePointSettings sharePoint() {
        return sharePoint;
    }

    public @NotNull DocumentRetrievalSettings documentRetrieval() {
        return documentRetrieval;
    }

    public @NotNull RagSyncSettings ragSync() {
        return ragSync;
    }

    public @NotNull BudgetSettings budgets() {
        return budgets;
    }

    public @NotNull TelemetrySettings telemetry() {
        return telemetry;
    }
}
