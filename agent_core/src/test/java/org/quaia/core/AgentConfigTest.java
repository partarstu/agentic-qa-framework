// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig.AgentVariables;
import org.quaia.core.config.ModelProviderSettings;
import org.quaia.core.config.TestManagementSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

class AgentConfigTest {
    private static final String THINKING_KEY = "some.agent.thinking.level";
    private static final String THINKING_VARIABLE = "SOME_AGENT_THINKING_LEVEL";

    private final AgentConfig config = new AgentConfig();

    @Test
    void testMainConfig() {
        assertThat(config.getStartPort()).isEqualTo(7070);
        assertThat(config.getHost()).isEqualTo("localhost");
        assertThat(config.getExternalUrl()).isEqualTo("http://localhost:7070");
        assertThat(config.getAgentVersion()).isEqualTo("1.0.0");
    }

    @Test
    void sharedConfigFilesConstructor_shouldReadTheCoreDefaults_whenNoSharedFileIsGiven() {
        var defaults = new AgentConfig(List.of(), variable -> null);

        assertThat(defaults.getAuthToken()).isEmpty();
        assertThat(defaults.getTestDataFolder()).isEqualTo("test-data");
    }

    @Test
    void getTlsCertAndKey_shouldBeEmpty_byDefault_andTheConfiguredPems_whenSet() {
        assertThat(config.getTlsCert()).isEmpty();
        assertThat(config.getTlsKey()).isEmpty();

        var configured = withEnvironment(Map.of("AGENT_TLS_CERT", "certificate PEM", "AGENT_TLS_KEY", "key PEM"));

        assertThat(configured.getTlsCert()).contains("certificate PEM");
        assertThat(configured.getTlsKey()).contains("key PEM");
    }

    @Test
    void getExternalUrl_shouldJoinTheAgentBaseUrlAndTheExternalPort_whenNoExternalUrlIsConfigured() {
        var configured = withEnvironment(Map.of("AGENT_BASE_URL", "https://agent.example", "EXTERNAL_PORT", "443"));

        assertThat(configured.getExternalUrl()).isEqualTo("https://agent.example:443");
    }

    @Test
    void getExternalUrl_shouldJoinTheAgentBaseUrlAndTheServerPort_whenNoExternalPortIsConfigured() {
        assertThat(withEnvironment(Map.of("AGENT_BASE_URL", "https://agent.example")).getExternalUrl())
                .isEqualTo("https://agent.example:7070");
    }

    @Test
    void getExternalUrl_shouldBeTheConfiguredExternalUrl_whenOneIsConfigured() {
        var configured = withEnvironment(Map.of("EXTERNAL_URL", "https://card.example/agent", "AGENT_BASE_URL", "https://agent.example",
                "EXTERNAL_PORT", "443"));

        assertThat(configured.getExternalUrl()).isEqualTo("https://card.example/agent");
    }

    @Test
    void getAgentToolCallsLimitPerTask_shouldBeTheConfiguredLimit_withoutAnAllowanceForActivityReports() {
        var configured = withEnvironment(Map.of("AGENT_TOOL_CALLS_LIMIT_PER_TASK", "30"));

        assertThat(configured.budgets().toolCallsLimitPerTask()).hasValue(30);
    }

    @Test
    void getToolRetryPolicy_shouldAllowTheConfiguredRetriesWithoutADelayOrATimeLimit() {
        var policy = withEnvironment(Map.of("MAX_RETRIES", "3")).getToolRetryPolicy();

        assertThat(policy.maxRetries()).isEqualTo(3);
        assertThat(policy.delayMillis()).isZero();
        assertThat(policy.timeoutMillis()).isZero();
    }

    @Test
    void constructor_shouldLimitNoTaskAndPriceTheModelsOfThePriceTableAndRecordTheMetricsUnderTheMeterOfEveryAgent_byDefault() {
        assertThat(config.budgets().requestLimitPerTask()).isEmpty();
        assertThat(config.budgets().toolCallsLimitPerTask()).isEmpty();
        assertThat(config.telemetry().meterName()).isEqualTo("quaia.gen_ai");
        assertThat(config.telemetry().serviceName()).isEqualTo("agent-core");
        assertThat(config.telemetry().modelPricing().costUsd("anthropic:claude-haiku-5-5", 1_000, 0, 0, 1_000))
                .hasValueCloseTo(0.0006, within(1e-12));
        assertThat(config.telemetry().modelPricing().costUsd("gemini-3.8-flash", 0, 1_000_000, 0, 0)).hasValueCloseTo(0.075, within(1e-12));
        assertThat(config.telemetry().modelPricing().costUsd("unpriced-model", 1_000, 0, 0, 1_000)).isEmpty();
    }

    @Test
    void getSourceUrl_shouldBeEmpty_whenNoSourceUrlIsConfigured() {
        assertThat(config.getSourceUrl()).isEmpty();
    }

    @Test
    void testRagConfig() {
        assertThat(config.qdrant().url()).isEqualTo("http://localhost:6333");
    }

    @Test
    void testModelConfig() {
        assertThat(config.models().maxOutputTokens()).isEqualTo(5000);
        assertThat(config.models().temperature()).isEqualTo(0.0);
        assertThat(config.models().topP()).isEqualTo(1.0);
        assertThat(config.models().modelLoggingEnabled()).isFalse();
        assertThat(config.models().thinkingOutputEnabled()).isFalse();
        assertThat(config.getMaxRetries()).isEqualTo(10);
        assertThat(config.models().geminiThinkingLevel()).isEqualTo("MINIMAL");
    }

    @Test
    void testGoogleConfig() {
        assertThat(config.models().google().provider()).isEqualTo(ModelProviderSettings.GoogleApiProvider.STUDIO_AI);
        assertThat(config.models().google().apiToken()).isEqualTo("dummy_token");
        assertThat(config.models().google().project()).isEqualTo("dummy_project");
        assertThat(config.models().google().location()).isEqualTo("dummy_location");
    }

    @Test
    void testOpenAiConfig() {
        assertThat(config.models().openAi().apiKey()).isEqualTo("dummy_direct_openai_key");
        assertThat(config.models().openAi().endpoint()).isEqualTo("https://api.openai.com/v1/");
    }

    @Test
    void testGroqConfig() {
        assertThat(config.models().groq().apiKey()).isEqualTo("dummy_groq_key");
        assertThat(config.models().groq().endpoint()).isEqualTo("http://dummy-groq-endpoint");
    }

    @Test
    void testAnthropicConfig() {
        assertThat(config.models().anthropic().provider()).isEqualTo(ModelProviderSettings.AnthropicApiProvider.ANTHROPIC_API);
        assertThat(config.models().anthropic().apiKey()).isEqualTo("dummy_anthropic_key");
        assertThat(config.models().anthropic().endpoint()).isEqualTo("https://api.anthropic.com/v1/");
    }

    @Test
    void testRetryConfig() {
        RetryPolicy actionPolicy = config.getActionRetryPolicy();
        assertThat(actionPolicy.maxRetries()).isEqualTo(10);
        assertThat(actionPolicy.delayMillis()).isEqualTo(1000);
        assertThat(actionPolicy.timeoutMillis()).isEqualTo(10000);
    }

    @Test
    void testBudgets() {
        assertThat(config.budgets().tokenBudget()).isEqualTo(1000000);
        assertThat(config.budgets().toolCallsBudget()).isEqualTo(5);
        assertThat(config.budgets().executionTimeBudgetSeconds()).isEqualTo(3000);
    }

    @Test
    void testAgentSpecificConfigs() {
        assertThat(config.getPreconditionActionAgentModel()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.getPreconditionAgentPromptVersion()).isEqualTo("v1.0.0");

        assertThat(config.getTestStepActionAgentModel()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.getTestStepActionAgentPromptVersion()).isEqualTo("v1.0.0");
    }

    @ParameterizedTest
    @CsvSource({"google, google-gla:", "GOOGLE, google-gla:", "openai, openai:", "groq, groq:", "hcompany, hcompany:",
            "HCompany, hcompany:", "qwen, qwen:"})
    void loadSubAgentModel_shouldAddressTheModelByItsProvider_namedInAnyCase(String provider, String prefix) {
        var configured = withEnvironment(Map.of("PRECONDITION_AGENT_MODEL_PROVIDER", provider, "PRECONDITION_AGENT_MODEL_NAME", "gemini-3.5-flash"));

        assertThat(configured.getPreconditionActionAgentModel()).isEqualTo("%sgemini-3.5-flash".formatted(prefix));
    }

    @Test
    void loadSubAgentModel_shouldAddressAGoogleModelThroughVertexAi_whenTheGoogleApiIsVertexAi() {
        var configured = withEnvironment(Map.of("GOOGLE_API_PROVIDER", "vertex_ai", "TEST_STEP_ACTION_AGENT_MODEL_PROVIDER", "google",
                "TEST_STEP_ACTION_AGENT_MODEL_NAME", "gemini-3.5-flash"));

        assertThat(configured.getTestStepActionAgentModel()).isEqualTo("google-vertex:gemini-3.5-flash");
    }

    @Test
    void loadSubAgentModel_shouldAddressAClaudeModel_andFailNamingTheVariable_forAnUnknownProvider() {
        assertThat(withEnvironment(Map.of("PRECONDITION_AGENT_MODEL_PROVIDER", "anthropic", "PRECONDITION_AGENT_MODEL_NAME",
                "claude-haiku-5-5")).getPreconditionActionAgentModel()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThatThrownBy(() -> withEnvironment(Map.of("PRECONDITION_AGENT_MODEL_PROVIDER", "mistral")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported model provider 'mistral' of PRECONDITION_AGENT_MODEL_PROVIDER");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MAX_RETRIES", "MAX_OUTPUT_TOKENS", "TEMPERATURE", "RAG_MAX_RESULTS"})
    void constructor_shouldFailNamingTheProperty_whenAnyNumberSettingIsSetBlank(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, " ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageEndingWith("is not a correct number:");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1"})
    void constructor_shouldFailNamingPort_whenPortIsNotPositive(String port) {
        assertThatThrownBy(() -> withEnvironment(Map.of("PORT", port)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("PORT must be a positive integer, but is %s".formatted(port));
    }

    @ParameterizedTest
    @CsvSource({"1, true", "t, true", "TRUE, true", "yes, false", "0, false"})
    void executionAgentFlags_shouldBeReadLikeEveryOtherFlag(String raw, boolean expected) {
        var configured = withEnvironment(Map.of("LOG_MODEL_OUTPUT", raw, "OUTPUT_THINKING", raw));

        assertThat(configured.models().modelLoggingEnabled()).isEqualTo(expected);
        assertThat(configured.models().thinkingOutputEnabled()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void constructor_shouldFailNamingThePortSetting_whenPortIsSetBlank(String blank) {
        assertThatThrownBy(() -> withEnvironment(Map.of("PORT", blank)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The value of property 'port' is not a correct number:");
    }

    @Test
    void getMaxConcurrentTasks_shouldBeOne_byDefault() {
        assertThat(withEnvironment(Map.of()).getMaxConcurrentTasks()).isEqualTo(1);
    }

    @Test
    void getMaxConcurrentTasks_shouldTakeTheConfiguredLimit() {
        assertThat(withEnvironment(Map.of("AGENT_MAX_CONCURRENT_TASKS", "4")).getMaxConcurrentTasks()).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-2"})
    void constructor_shouldFailNamingTheConcurrentTaskLimit_whenItIsNotPositive(String limit) {
        assertThatThrownBy(() -> withEnvironment(Map.of("AGENT_MAX_CONCURRENT_TASKS", limit)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("AGENT_MAX_CONCURRENT_TASKS must be a positive integer, but is %s".formatted(limit));
    }

    @Test
    void constructor_shouldFailNamingTheConcurrentTaskLimit_whenItIsNoNumber() {
        assertThatThrownBy(() -> withEnvironment(Map.of("AGENT_MAX_CONCURRENT_TASKS", "many")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("agent.max.concurrent.tasks");
    }

    @Test
    void getStartPort_shouldTakeThePortVariable() {
        assertThat(withEnvironment(Map.of("PORT", "9123")).getStartPort()).isEqualTo(9123);
    }

    @Test
    void testHCompanyConfig() {
        assertThat(config.models().hCompany().apiKey()).isEqualTo("dummy_hcompany_key");
        assertThat(config.models().hCompany().endpoint()).isEqualTo("https://api.hcompany.ai/v1/");
    }

    @Test
    void testQwenConfig() {
        assertThat(config.models().qwen().apiKey()).isEqualTo("dummy_qwen_key");
        assertThat(config.models().qwen().endpoint()).isEqualTo("https://dummy-qwen-endpoint/v1/");
        assertThat(config.models().qwen().agentThinkingEnabled()).isTrue();
        assertThat(config.models().qwen().thinkingPresencePenalty()).isEqualTo(0.5);
        assertThat(config.models().qwen().nonThinkingPresencePenalty()).isEqualTo(0.0);
    }

    @Test
    void promptGuardConfig_shouldKeepTheCheckOff_andUseTheDefaults_whenNothingIsSet() {
        assertThat(config.promptGuard().checkEnabled()).isFalse();
        assertThat(config.promptGuard().minScore()).isEqualTo(0.8);
        assertThat(config.promptGuard().serviceUrl()).isEmpty();
        assertThat(config.getInternalServiceApiKey()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"true, true", "TRUE, true", "True, true", "1, true", "t, true", "T, true",
            "false, false", "0, false", "yes, false", "on, false", "f, false"})
    void isPromptInjectionCheckEnabled_shouldAcceptTheValuesTheQuaiaServicesAccept(String value, boolean expected) {
        var configured = withEnvironment(Map.of("PROMPT_INJECTION_CHECK_ENABLED", value));

        assertThat(configured.promptGuard().checkEnabled()).isEqualTo(expected);
    }

    @Test
    void promptGuardConfig_shouldTakeTheConfiguredValues() {
        var configured = withEnvironment(Map.of(
                "PROMPT_INJECTION_MIN_SCORE", "0.65",
                "PROMPT_GUARD_SERVICE_URL", "http://prompt-guard:8080",
                "INTERNAL_SERVICE_API_KEY", "internal-key"));

        assertThat(configured.promptGuard().minScore()).isEqualTo(0.65);
        assertThat(configured.promptGuard().serviceUrl()).contains("http://prompt-guard:8080");
        assertThat(configured.getInternalServiceApiKey()).contains("internal-key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void constructor_shouldNotReadThePromptGuardProviderOrTheVectorDbProvider_whetherTheCheckIsOnOrOff(String checkEnabled) {
        var configured = withEnvironment(Map.of("PROMPT_INJECTION_CHECK_ENABLED", checkEnabled, "PROMPT_GUARD_PROVIDER", "lakera",
                "VECTOR_DB_PROVIDER", "chroma"));

        assertThat(configured.promptGuard().checkEnabled()).isEqualTo(Boolean.parseBoolean(checkEnabled));
    }

    @Test
    void constructor_shouldStartWithoutTheGoogleAndGroqSettings_andReportThemAsBlank() {
        var configured = withoutSettings("google.api.token", "google.project", "google.location", "groq.api.key", "groq.endpoint");

        assertThat(configured.models().google().apiToken()).isEmpty();
        assertThat(configured.models().google().project()).isEmpty();
        assertThat(configured.models().google().location()).isEmpty();
        assertThat(configured.models().groq().apiKey()).isEmpty();
        assertThat(configured.models().groq().endpoint()).isEmpty();
    }

    @Test
    void constructor_shouldRejectANonNumericMinScore() {
        assertThatThrownBy(() -> withEnvironment(Map.of("PROMPT_INJECTION_MIN_SCORE", "high")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("prompt.injection.min.score");
    }

    @Test
    void quaiaSettings_shouldTakeTheDefaultsOfTheQuaiaServices_whenNothingIsConfigured() {
        assertThat(config.getAgentBaseUrl()).isEqualTo("http://localhost");
        assertThat(config.budgets().tokenBudget()).isEqualTo(1_000_000);
        assertThat(config.models().qwen().contextWindow()).isEmpty();
        assertThat(config.getPromptOverridesDir()).isEmpty();
        assertThat(config.qdrant().url()).isEqualTo("http://localhost:6333");
        assertThat(config.qdrant().apiKey()).isEmpty();
        assertThat(config.qdrant().timeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.qdrant().ticketsCollectionName()).isEqualTo("jira_issues");
        assertThat(config.qdrant().metadataCollectionName()).isEqualTo("rag_metadata");
        assertThat(config.qdrant().confluenceCollectionName()).isEqualTo("confluence_documents");
        assertThat(config.qdrant().sharepointCollectionName()).isEqualTo("sharepoint_documents");
        assertThat(config.documentRetrieval().confluenceEnabled()).isFalse();
        assertThat(config.documentRetrieval().sharepointEnabled()).isFalse();
        assertThat(config.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(config.documentRetrieval().maxResults()).isEqualTo(5);
        assertThat(config.documentRetrieval().minSimilarityScore()).isEqualTo(0.64);
        assertThat(config.documentRetrieval().maxRetrievedPagesPerDocument()).isEqualTo(5);
        assertThat(config.embeddingService().url()).isEmpty();
        assertThat(config.embeddingService().timeout()).isEqualTo(Duration.ofSeconds(120));
        assertThat(config.embeddingService().maxRetries()).isEqualTo(6);
        assertThat(config.embeddingService().retryBackoffCap()).isEqualTo(Duration.ofSeconds(32));
        assertThat(config.embeddingService().maxBatchSize()).isEqualTo(32);
        assertThat(config.documentConversion().url()).isEmpty();
        assertThat(config.documentConversion().timeout()).isEqualTo(Duration.ofSeconds(300));
        assertThat(config.documentConversion().maxRetries()).isEqualTo(3);
        assertThat(config.documentConversion().maxSheets()).isEqualTo(50);
        assertThat(config.atlassianMcp().serverUrl()).isEqualTo("http://localhost:9000/mcp");
        assertThat(config.atlassianMcp().serverTimeout()).isEqualTo(Duration.ofSeconds(120));
        assertThat(config.atlassianMcp().sessionLifecycleTimeout()).isEqualTo(Duration.ofSeconds(150));
        assertThat(config.testManagement().system()).isEqualTo(TestManagementSettings.TestManagementSystem.ZEPHYR);
        assertThat(config.testManagement().zephyrBaseUrl()).isEmpty();
        assertThat(config.testManagement().zephyrApiToken()).isEmpty();
        assertThat(config.testManagement().xrayBaseUrl()).isEmpty();
        assertThat(config.testManagement().xrayClientId()).isEmpty();
        assertThat(config.testManagement().xrayClientSecret()).isEmpty();
        assertThat(config.jira().url()).isEmpty();
        assertThat(config.jira().username()).isEmpty();
        assertThat(config.jira().apiToken()).isEmpty();
        assertThat(config.jira().attachmentSkipPostfix()).isEqualTo("_SKIP");
        assertThat(config.jira().attachmentMaxBytes()).isEqualTo(100 * 1024 * 1024);
        assertThat(config.jira().attachmentDownloadTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(config.jira().additionalFieldIds()).isEmpty();
        assertThat(config.qdrant().testCasesCollectionName()).isEqualTo("test_cases");
        assertThat(config.getOrchestratorDelegationUrl()).isEqualTo("http://localhost:8000/a2a");
    }

    @Test
    void documentConversion_shouldTakeTheConfiguredValues() {
        var configured = withEnvironment(Map.of("DOCUMENT_CONVERSION_SERVICE_URL", "http://conversion:8080",
                "DOCUMENT_CONVERSION_SERVICE_TIMEOUT_SECONDS", "30", "DOCUMENT_CONVERSION_SERVICE_MAX_RETRIES", "1",
                "DOCUMENT_CONVERSION_MAX_SHEETS", "7"));

        assertThat(configured.documentConversion().url()).contains("http://conversion:8080");
        assertThat(configured.documentConversion().timeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(configured.documentConversion().maxRetries()).isEqualTo(1);
        assertThat(configured.documentConversion().maxSheets()).isEqualTo(7);
    }

    @Test
    void testCaseDesignSettings_shouldTakeTheConfiguredValues_underTheVariablesOfTheQuaiaServices() {
        var configured = withEnvironment(Map.of(
                "QDRANT_TEST_CASES_COLLECTION_NAME", "saved_cases",
                "ORCHESTRATOR_URL", "https://orchestrator.example"));

        assertThat(configured.qdrant().testCasesCollectionName()).isEqualTo("saved_cases");
        assertThat(configured.getOrchestratorDelegationUrl()).isEqualTo("https://orchestrator.example/a2a");
    }

    @Test
    void getOrchestratorDelegationUrl_shouldComeFromTheOrchestratorUrlOnly_andNotReadTheOrchestratorsHostOrPort() {
        var configured = withEnvironment(Map.of("ORCHESTRATOR_HOST", "orchestrator", "ORCHESTRATOR_PORT", "eight"));

        assertThat(configured.getOrchestratorDelegationUrl()).isEqualTo("http://localhost:8000/a2a");
    }

    @Test
    void syncLockSettings_shouldHaveTheirDefaults_andTakeTheConfiguredValues() {
        var defaults = withEnvironment(Map.of());
        var configured = withEnvironment(Map.of("RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "600", "RAG_SYNC_LOCK_TTL_SECONDS", "700",
                "RAG_SYNC_START_ALLOWANCE_SECONDS", "60"));

        assertThat(defaults.ragSync().jobTaskTimeout()).isEqualTo(Duration.ofSeconds(3600));
        assertThat(defaults.ragSync().lockTtl()).isEqualTo(Duration.ofSeconds(3900));
        assertThat(defaults.ragSync().startAllowance()).isEqualTo(Duration.ofSeconds(300));
        assertThat(configured.ragSync().jobTaskTimeout()).isEqualTo(Duration.ofSeconds(600));
        assertThat(configured.ragSync().lockTtl()).isEqualTo(Duration.ofSeconds(700));
        assertThat(configured.ragSync().startAllowance()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void getRagSyncLockTtl_shouldFollowTheConfiguredTaskTimeout_whenItIsNotSetItself() {
        assertThat(withEnvironment(Map.of("RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "100")).ragSync().lockTtl())
                .isEqualTo(Duration.ofSeconds(400));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "RAG_SYNC_LOCK_TTL_SECONDS", "RAG_SYNC_START_ALLOWANCE_SECONDS"})
    void syncLockSettings_shouldFailTheStart_whenSetBlank(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, "")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a correct number");
    }

    @Test
    void jiraAttachmentSettings_shouldTakeTheConfiguredValues_underTheVariablesOfTheQuaiaServices() {
        var configured = withEnvironment(Map.of(
                "JIRA_ATTACHMENT_SKIP_POSTFIX", " _IGNORE ",
                "JIRA_ATTACHMENT_MAX_BYTES", "2048",
                "JIRA_ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS", "2.5"));

        assertThat(configured.jira().attachmentSkipPostfix()).isEqualTo("_IGNORE");
        assertThat(configured.jira().attachmentMaxBytes()).isEqualTo(2048);
        assertThat(configured.jira().attachmentDownloadTimeout()).isEqualTo(Duration.ofMillis(2500));
    }

    @Test
    void documentRetrievalSettings_shouldTakeTheConfiguredValues_underTheVariablesOfTheQuaiaServices() {
        var configured = withEnvironment(Map.of(
                "QDRANT_SHAREPOINT_COLLECTION_NAME", "sp_files",
                "CONFLUENCE_RETRIEVAL_ENABLED", "T",
                "SHAREPOINT_RETRIEVAL_ENABLED", "1",
                "RAG_MAX_RESULTS", "3",
                "RAG_MIN_SIMILARITY_SCORE", "0.7",
                "RAG_MAX_RETRIEVED_PAGES_PER_DOCUMENT", "2"));

        assertThat(configured.qdrant().sharepointCollectionName()).isEqualTo("sp_files");
        assertThat(configured.documentRetrieval().confluenceEnabled()).isTrue();
        assertThat(configured.documentRetrieval().sharepointEnabled()).isTrue();
        assertThat(configured.documentRetrieval().maxResults()).isEqualTo(3);
        assertThat(configured.documentRetrieval().minSimilarityScore()).isEqualTo(0.7);
        assertThat(configured.documentRetrieval().maxRetrievedPagesPerDocument()).isEqualTo(2);
    }

    @Test
    void retrievalSwitches_shouldBeOff_forAValueThatIsNoEnabledFlag() {
        var configured = withEnvironment(Map.of("CONFLUENCE_RETRIEVAL_ENABLED", "yes", "SHAREPOINT_RETRIEVAL_ENABLED", "false"));

        assertThat(configured.documentRetrieval().confluenceEnabled()).isFalse();
        assertThat(configured.documentRetrieval().sharepointEnabled()).isFalse();
    }

    @Test
    void getJiraAdditionalFieldIds_shouldTrimTheEntriesInTheirOrder_droppingBlankAndRepeatedOnes() {
        var fieldIds = " customfield_10202 ,, customfield_10101,customfield_10202, ";
        var configured = withEnvironment(Map.of("JIRA_ADDITIONAL_FIELD_IDS", fieldIds));

        assertThat(configured.jira().additionalFieldIds()).containsExactly("customfield_10202", "customfield_10101");
    }

    @Test
    void getJiraAdditionalFieldIds_shouldBeEmpty_whenTheVariableHoldsOnlySeparators() {
        assertThat(withEnvironment(Map.of("JIRA_ADDITIONAL_FIELD_IDS", " , ,")).jira().additionalFieldIds()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"summary", "customfield_", "customfield_12a", "CUSTOMFIELD_1", "customfield_1 customfield_2"})
    void constructor_shouldRejectAnAdditionalFieldIdThatIsNoCustomFieldId_namingTheEntry(String entry) {
        assertThatThrownBy(() -> withEnvironment(Map.of("JIRA_ADDITIONAL_FIELD_IDS", "customfield_1," + entry)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("JIRA_ADDITIONAL_FIELD_IDS entry '%s' is not a valid Jira custom field ID ".formatted(entry)
                        + "(expected 'customfield_' followed by digits).");
    }

    @Test
    void getJiraAdditionalFieldIds_shouldAcceptEveryDecimalDigit_asTheQuaiaServicesDo() {
        var configured = withEnvironment(Map.of("JIRA_ADDITIONAL_FIELD_IDS", "customfield_\u0661\u0662"));

        assertThat(configured.jira().additionalFieldIds()).containsExactly("customfield_\u0661\u0662");
    }

    @Test
    void getJiraAttachmentSkipPostfix_shouldBeEmpty_whenTheVariableIsSetBlank() {
        assertThat(withEnvironment(Map.of("JIRA_ATTACHMENT_SKIP_POSTFIX", "")).jira().attachmentSkipPostfix()).isEmpty();
    }

    @Test
    void constructor_shouldRejectANonNumericAttachmentSizeLimit() {
        assertThatThrownBy(() -> withEnvironment(Map.of("JIRA_ATTACHMENT_MAX_BYTES", "100MB")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("jira.attachment.max.bytes");
    }

    @Test
    void quaiaSettings_shouldTakeTheConfiguredValues_underTheVariablesOfTheQuaiaServices() {
        var configured = withEnvironment(Map.ofEntries(
                Map.entry("AGENT_BASE_URL", "https://agent.example"),
                Map.entry("AGENT_TOKEN_BUDGET", "250000"),
                Map.entry("QWEN_CONTEXT_WINDOW", "131072"),
                Map.entry("QDRANT_URL", "http://qdrant:6333"),
                Map.entry("QDRANT_API_KEY", "qdrant-key"),
                Map.entry("QDRANT_TICKETS_COLLECTION_NAME", "tickets"),
                Map.entry("QDRANT_CONFLUENCE_COLLECTION_NAME", "wiki_pages"),
                Map.entry("MODEL_NAME", "anthropic:claude-haiku-5-5"),
                Map.entry("EMBEDDING_SERVICE_URL", "http://embedding:8080"),
                Map.entry("EMBEDDING_SERVICE_TIMEOUT_SECONDS", "2.5"),
                Map.entry("TEST_MANAGEMENT_SYSTEM", "XRAY"),
                Map.entry("ZEPHYR_API_TOKEN", "zephyr-token"),
                Map.entry("JIRA_URL", "https://jira.example")));

        assertThat(configured.getAgentBaseUrl()).isEqualTo("https://agent.example");
        assertThat(configured.budgets().tokenBudget()).isEqualTo(250_000);
        assertThat(configured.models().qwen().contextWindow()).hasValue(131_072);
        assertThat(configured.qdrant().url()).isEqualTo("http://qdrant:6333");
        assertThat(configured.qdrant().apiKey()).contains("qdrant-key");
        assertThat(configured.qdrant().ticketsCollectionName()).isEqualTo("tickets");
        assertThat(configured.qdrant().confluenceCollectionName()).isEqualTo("wiki_pages");
        assertThat(configured.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
        assertThat(configured.embeddingService().url()).contains("http://embedding:8080");
        assertThat(configured.embeddingService().timeout()).isEqualTo(Duration.ofMillis(2500));
        assertThat(configured.testManagement().system()).isEqualTo(TestManagementSettings.TestManagementSystem.XRAY);
        assertThat(configured.testManagement().zephyrApiToken()).contains("zephyr-token");
        assertThat(configured.jira().url()).contains("https://jira.example");
    }

    @Test
    void getPromptOverridesDir_shouldBeTheConfiguredDirectory() {
        assertThat(withEnvironment(Map.of("PROMPT_OVERRIDES_DIR", "/prompts")).getPromptOverridesDir()).contains(Path.of("/prompts"));
    }

    @Test
    void constructor_shouldRejectAnUnknownTestManagementSystem() {
        assertThatThrownBy(() -> withEnvironment(Map.of("TEST_MANAGEMENT_SYSTEM", "testrail")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("testrail");
    }

    @ParameterizedTest
    @CsvSource({"true, true", "TRUE, true", "1, true", "t, true", "T, true", "false, false", "0, false", "yes, false", "' true', false"})
    void isEnabledFlag_shouldAcceptOnlyTrueOneOrTInAnyCase(String value, boolean enabled) {
        assertThat(AgentConfig.isEnabledFlag(value)).isEqualTo(enabled);
    }

    @Test
    void constructor_shouldTakeTheModuleFilesValueOverTheSharedDefault_andTheSharedDefaultWhereTheModuleSetsNone() {
        assertThat(config.getStartPort()).isEqualTo(7070);
        assertThat(config.getModelName()).isEqualTo("anthropic:claude-haiku-5-5");
    }

    @Test
    void getProperty_shouldFallThroughToTheSharedDefault_whenTheModuleFileSetsTheKeyBlank() {
        assertThat(config.qdrant().url()).isEqualTo("http://localhost:6333");
    }

    @Test
    void getAgentTokenBudget_shouldTakeTheFilesValue_whenNeitherVariableIsSet() {
        assertThat(config.budgets().tokenBudget()).isEqualTo(1_000_000);
    }

    @Test
    void getAgentTokenBudget_shouldTakeThePrimaryVariable_andIgnoreTheFormerAlias() {
        assertThat(withEnvironment(Map.of("AGENT_TOKEN_BUDGET", "300000")).budgets().tokenBudget()).isEqualTo(300_000);
        assertThat(withEnvironment(Map.of("TOTAL_TOKENS_LIMIT_PER_TASK", "250000")).budgets().tokenBudget()).isEqualTo(1_000_000);
    }

    @Test
    void getAgentTokenBudget_shouldFailNamingTheKey_whenTheValueIsNoInteger() {
        assertThatThrownBy(() -> withEnvironment(Map.of("AGENT_TOKEN_BUDGET", "lots")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The value of property 'agent.token.budget' is not a correct number:lots");
    }

    @Test
    void ragSyncSettings_shouldHaveTheirDefaults_whenNothingIsConfigured() {
        assertThat(config.qdrant().upsertBatchSize()).isEqualTo(64);
        assertThat(config.testManagement().xrayPreconditionsFieldId()).isEqualTo("Pre-conditions");
        assertThat(config.confluence().url()).isEmpty();
        assertThat(config.confluence().username()).isEmpty();
        assertThat(config.confluence().apiToken()).isEmpty();
        assertThat(config.confluence().listPageSize()).isEqualTo(50);
        assertThat(config.confluence().maxRetries()).isEqualTo(5);
        assertThat(config.confluence().timeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(config.sharePoint().tenantId()).isEmpty();
        assertThat(config.sharePoint().clientId()).isEmpty();
        assertThat(config.sharePoint().clientSecret()).isEmpty();
        assertThat(config.sharePoint().authorityUrl()).isEqualTo("https://login.microsoftonline.com");
        assertThat(config.sharePoint().graphBaseUrl()).isEqualTo("https://graph.microsoft.com/v1.0");
    }

    @Test
    void ragSyncSettings_shouldTakeTheConfiguredValues_underTheVariablesOfTheQuaiaServices() {
        var configured = withEnvironment(Map.ofEntries(
                Map.entry("QDRANT_UPSERT_BATCH_SIZE", "16"),
                Map.entry("XRAY_PRECONDITIONS_FIELD_ID", "customfield_10042"),
                Map.entry("CONFLUENCE_URL", "https://wiki.example"),
                Map.entry("CONFLUENCE_USERNAME", "sync-user"),
                Map.entry("CONFLUENCE_API_TOKEN", "confluence-token"),
                Map.entry("RAG_CONFLUENCE_LIST_PAGE_SIZE", "25"),
                Map.entry("RAG_CONFLUENCE_MAX_RETRIES", "2"),
                Map.entry("RAG_CONFLUENCE_TIMEOUT_SECONDS", "2.5"),
                Map.entry("SHAREPOINT_TENANT_ID", "tenant"),
                Map.entry("SHAREPOINT_CLIENT_ID", "client"),
                Map.entry("SHAREPOINT_CLIENT_SECRET", "client-secret"),
                Map.entry("SHAREPOINT_AUTHORITY_URL", "http://graph-double:8097"),
                Map.entry("SHAREPOINT_GRAPH_BASE_URL", "http://graph-double:8097/v1.0")));

        assertThat(configured.qdrant().upsertBatchSize()).isEqualTo(16);
        assertThat(configured.testManagement().xrayPreconditionsFieldId()).isEqualTo("customfield_10042");
        assertThat(configured.confluence().url()).contains("https://wiki.example");
        assertThat(configured.confluence().username()).contains("sync-user");
        assertThat(configured.confluence().apiToken()).contains("confluence-token");
        assertThat(configured.confluence().listPageSize()).isEqualTo(25);
        assertThat(configured.confluence().maxRetries()).isEqualTo(2);
        assertThat(configured.confluence().timeout()).isEqualTo(Duration.ofMillis(2500));
        assertThat(configured.sharePoint().tenantId()).contains("tenant");
        assertThat(configured.sharePoint().clientId()).contains("client");
        assertThat(configured.sharePoint().clientSecret()).contains("client-secret");
        assertThat(configured.sharePoint().authorityUrl()).isEqualTo("http://graph-double:8097");
        assertThat(configured.sharePoint().graphBaseUrl()).isEqualTo("http://graph-double:8097/v1.0");
    }

    @Test
    void sharepointUrls_shouldStayBlank_whenTheVariablesAreSetBlank() {
        var configured = withEnvironment(Map.of("SHAREPOINT_AUTHORITY_URL", "", "SHAREPOINT_GRAPH_BASE_URL", " "));

        assertThat(configured.sharePoint().authorityUrl()).isEmpty();
        assertThat(configured.sharePoint().graphBaseUrl()).isEmpty();
    }

    @Test
    void getXrayPreconditionsFieldId_shouldBeEmpty_whenTheVariableIsSetBlank() {
        assertThat(withEnvironment(Map.of("XRAY_PRECONDITIONS_FIELD_ID", "")).testManagement().xrayPreconditionsFieldId()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"QDRANT_UPSERT_BATCH_SIZE", "RAG_CONFLUENCE_LIST_PAGE_SIZE", "RAG_CONFLUENCE_MAX_RETRIES",
            "RAG_CONFLUENCE_TIMEOUT_SECONDS"})
    void constructor_shouldFail_whenANumericRagSyncSettingIsSetBlank(String variable) {
        assertThatThrownBy(() -> withEnvironment(Map.of(variable, "")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(variable.toLowerCase(Locale.ROOT).replace('_', '.'));
    }

    @Test
    void constructor_shouldFail_whenTheUpsertBatchSizeIsNoInteger() {
        assertThatThrownBy(() -> withEnvironment(Map.of("QDRANT_UPSERT_BATCH_SIZE", "64.5")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("qdrant.upsert.batch.size");
    }

    private static AgentConfig withoutSettings(String... keys) {
        var unsetKeys = Set.of(keys);
        return new AgentConfig() {
            @Override
            protected Optional<String> getProperty(String key, String envVar, boolean isSecret) {
                return unsetKeys.contains(key) ? Optional.empty() : super.getProperty(key, envVar, isSecret);
            }
        };
    }

    @Nested
    class AgentVariablesTests {
        private static final String PREFIX = "TEST_REVIEW";

        private static AgentConfig agentWith(Map<String, String> variables) {
            return new AgentConfig(TestAgentConfigs.environment(variables), AgentVariables.of(PREFIX));
        }

        @Test
        void constructor_shouldTakeTheDefaults_whenTheAgentSetsNothingOfItsOwn() {
            var agent = agentWith(Map.of());

            assertThat(agent.getAgentVersion()).isEqualTo("1.0.0");
            assertThat(agent.getAgentModelSettings()).isEqualTo(new ModelSettings(ThinkingEffort.MEDIUM, agent.models().maxOutputTokens()));
            assertThat(agent.budgets().tokenBudget()).isEqualTo(1_000_000);
            assertThat(agent.getAgentPromptVersion()).isEqualTo("v1.0.0");
        }

        @Test
        void constructor_shouldReadTheAgentsSettingsUnderItsPrefix() {
            var agent = agentWith(Map.of("TEST_REVIEW_AGENT_VERSION", "2.1.0", "TEST_REVIEW_THINKING_LEVEL", "high",
                    "TEST_REVIEW_MAX_OUTPUT_TOKENS", "4096", "MAX_OUTPUT_TOKENS", "8192", "AGENT_TOKEN_BUDGET", "250000",
                    "TEST_REVIEW_AGENT_PROMPT_VERSION", "v2.0.0"));

            assertThat(agent.getAgentVersion()).isEqualTo("2.1.0");
            assertThat(agent.getAgentPromptVersion()).isEqualTo("v2.0.0");
            assertThat(agent.getAgentModelSettings()).isEqualTo(new ModelSettings(ThinkingEffort.HIGH, 4096));
            assertThat(agent.budgets().tokenBudget()).isEqualTo(250_000);
        }

        @Test
        void getAgentModelSettings_shouldFallBackToTheSharedCap_whenTheAgentHasNoneOfItsOwn() {
            assertThat(agentWith(Map.of("MAX_OUTPUT_TOKENS", "8192")).getAgentModelSettings().maxOutputTokens()).isEqualTo(8192);
        }

        @Test
        void getters_shouldFail_whenTheConfigurationReadsNoAgentVariables() {
            var plain = withEnvironment(Map.of());

            assertThatThrownBy(plain::getAgentModelSettings).isInstanceOf(NullPointerException.class)
                    .hasMessage("The agent reads no model settings of its own");
            assertThatThrownBy(plain::getAgentPromptVersion).isInstanceOf(NullPointerException.class)
                    .hasMessage("The agent reads no prompt version of its own");
        }

        @Test
        void constructor_shouldFailNamingTheVariable_whenTheThinkingLevelIsUnknown() {
            assertThatThrownBy(() -> agentWith(Map.of("TEST_REVIEW_THINKING_LEVEL", "extreme")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("TEST_REVIEW_THINKING_LEVEL");
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEST_REVIEW_MAX_OUTPUT_TOKENS", "MAX_OUTPUT_TOKENS"})
        void constructor_shouldFailNamingTheVariable_whenAnOutputCapIsNotPositive(String variable) {
            assertThatThrownBy(() -> agentWith(Map.of(variable, "0")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(variable);
        }

        @Test
        void modelSettingsOf_shouldReadTheThinkingLevelAndOutputCapUnderTheGivenPrefix() {
            var agent = agentWith(Map.of("SUB_AGENT_THINKING_LEVEL", "none", "SUB_AGENT_MAX_OUTPUT_TOKENS", "2048",
                    "TEST_REVIEW_THINKING_LEVEL", "high"));

            assertThat(agent.modelSettingsOf("SUB_AGENT")).isEqualTo(new ModelSettings(ThinkingEffort.NONE, 2048));
            assertThat(agent.getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.HIGH);
        }

        @Test
        void modelSettingsOf_shouldTakeTheFilesThinkingLevelAndTheSharedCap_whenTheEnvironmentSetsNothingForThePrefix() {
            var agent = agentWith(Map.of("MAX_OUTPUT_TOKENS", "8192", "TEST_REVIEW_MAX_OUTPUT_TOKENS", "4096"));

            assertThat(agent.modelSettingsOf("SUB_AGENT")).isEqualTo(new ModelSettings(ThinkingEffort.MEDIUM, 8192));
        }

        @Test
        void modelSettingsOf_shouldFailNamingTheKeyAndTheVariable_whenNoFileDefinesThePrefixsThinkingLevel() {
            var agent = agentWith(Map.of());

            assertThatThrownBy(() -> agent.modelSettingsOf("UNKNOWN_AGENT"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'unknown.agent.thinking.level'")
                    .hasMessageContaining("'UNKNOWN_AGENT_THINKING_LEVEL'");
        }

        @ParameterizedTest
        @ValueSource(strings = {"SUB_AGENT_THINKING_LEVEL", "SUB_AGENT_MAX_OUTPUT_TOKENS"})
        void modelSettingsOf_shouldFailNamingTheVariable_whenASettingOfThePrefixIsInvalid(String variable) {
            var agent = agentWith(Map.of(variable, "0"));

            assertThatThrownBy(() -> agent.modelSettingsOf("SUB_AGENT"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(variable);
        }

        @Test
        void constructor_shouldReadTheVersionAndPromptVersionUnderTheVariablesTheServiceNames() {
            var environment = Map.of("SERVICE_VERSION", "5.1.2", "SERVICE_MAIN_PROMPT_VERSION", "v2.0.0", "TEST_REVIEW_AGENT_VERSION",
                    "9.9.9", "TEST_REVIEW_AGENT_PROMPT_VERSION", "v9.9.9", "TEST_REVIEW_THINKING_LEVEL", "low");
            var agent = new AgentConfig(TestAgentConfigs.environment(environment),
                    new AgentVariables(PREFIX, "SERVICE_VERSION", "service.main.prompt.version", "SERVICE_MAIN_PROMPT_VERSION"));

            assertThat(agent.getAgentVersion()).isEqualTo("5.1.2");
            assertThat(agent.getAgentPromptVersion()).isEqualTo("v2.0.0");
            assertThat(agent.getAgentModelSettings().thinkingEffort()).isEqualTo(ThinkingEffort.LOW);
        }
    }
}
