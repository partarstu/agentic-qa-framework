// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import io.avaje.inject.BeanScope;
import org.a2aproject.sdk.client.http.A2ACardResolver;
import org.a2aproject.sdk.client.http.JdkA2AHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ThinkingEffort;
import org.quaia.core.integration.A2aAgentDouble;
import org.quaia.core.integration.QdrantDouble;
import org.quaia.core.integration.RagSyncServiceDouble;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.integration.WireMockDouble;
import org.quaia.core.integration.ZephyrDouble;
import org.quaia.orchestrator.agents.AgentRegistry;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.clients.HttpCalls.HttpCallPolicy.noRetries;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;

/** The orchestrator's real bean scope reaches every external service it will use, each through the client the scope provides. */
class OrchestratorSkeletonTest {
    private static final String MODEL_NAME = "qwen:smoke-mock";
    private static final String INTERNAL_KEY = "smoke-internal-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final A2aAgentDouble agent = A2aAgentDouble.delegationEndpoint();
    private final QdrantDouble qdrant = new QdrantDouble();
    private final ZephyrDouble zephyr = new ZephyrDouble();
    private final RagSyncServiceDouble ragSync = new RagSyncServiceDouble();
    private final List<ChatRequest> modelRequests = new CopyOnWriteArrayList<>();
    private final List<ModelSettings> modelSettings = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopDoubles() {
        Stream.of(agent, qdrant, zephyr, ragSync).forEach(WireMockDouble::close);
    }

    @Test
    void reachesEveryExternalService() {
        var config = new OrchestratorConfig(environment(Map.of("MODEL_NAME", MODEL_NAME, "ORCHESTRATOR_THINKING_LEVEL", "none",
                "ORCHESTRATOR_MAX_OUTPUT_TOKENS", "1024", "QDRANT_URL", qdrant.baseUrl(), "TEST_MANAGEMENT_SYSTEM", "zephyr",
                "ZEPHYR_BASE_URL", zephyr.baseUrl(), "ZEPHYR_API_TOKEN", "zephyr-token", "RAG_SYNC_SERVICE_URL", ragSync.baseUrl(),
                "INTERNAL_SERVICE_API_KEY", INTERNAL_KEY)));
        try (var scope = BeanScope.builder().bean(OrchestratorConfig.class, config).bean(AgentConfig.class, config)
                .bean(ModelFactory.class, scriptedModelFactory()).build()) {
            var registry = scope.get(AgentRegistry.class);
            var cardUrl = agent.interfaceUrl();
            var card = A2ACardResolver.builder().httpClient(new JdkA2AHttpClient(http11())).baseUrl(cardUrl).build().getAgentCard();
            var agentId = registry.registerOrRefresh(cardUrl, card);
            assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
            assertThat(registry.nameOf(agentId)).isEqualTo("Orchestrator");

            assertThat(scope.get(MetadataRecords.class).read("orchestrator-skeleton")).isEmpty();
            assertThat(qdrant.collections()).contains("rag_metadata");

            var model = scope.get(ModelFactory.class).getModel("orchestrator", config.getModelName(),
                    config.getAgentModelSettings()).chatModel();
            assertThat(model.chat("Route the task")).isEqualTo("routed");
            assertThat(modelRequests).hasSize(1);
            assertThat(modelSettings).isNotEmpty().containsOnly(new ModelSettings(ThinkingEffort.NONE, 1024));

            assertThat(scope.get(TestManagementClient.class).listTestCases("PROJ")).isEmpty();

            var syncUrl = "%s/sync/jira".formatted(config.getRagSyncServiceUrl().orElseThrow());
            var syncRequest = postJson(request(syncUrl, TIMEOUT), Map.of("projectKey", "PROJ", "lockToken", "token-1"))
                    .header("X-API-Key", config.getInternalServiceApiKey().orElseThrow()).build();
            assertThat(send(syncRequest, noRetries("RAG sync service")).statusCode()).isEqualTo(200);
            assertThat(ragSync.syncRequests("jira")).singleElement().satisfies(body -> {
                assertThat(body.path("projectKey").asText()).isEqualTo("PROJ");
                assertThat(body.path("lockToken").asText()).isEqualTo("token-1");
            });
            assertThat(ragSync.apiKeys("jira")).containsExactly(INTERNAL_KEY);
        }
    }

    private ModelFactory scriptedModelFactory() {
        var factory = mock(ModelFactory.class);
        when(factory.getModel(anyString(), eq(MODEL_NAME), any())).thenAnswer(invocation -> {
            modelSettings.add(invocation.getArgument(2));
            return new GenAiModel(new FakeChatModel((_, _, _) -> ScriptedToolCall.plainText("routed"), List.of(new RequestRecorder())));
        });
        return factory;
    }

    private static HttpClient http11() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    private final class RequestRecorder implements ChatModelListener {
        @Override
        public void onRequest(ChatModelRequestContext context) {
            modelRequests.add(context.chatRequest());
        }
    }
}
