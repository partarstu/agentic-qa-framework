// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ChatModelEventListener;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.GenAiModel;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.integration.FakeChatModel;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.orchestrator.OrchestratorConfig;

import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.TestAgentConfigs.environment;

/** The orchestrator's model agents on scripted chat models, whose usage the real listener records and whose requests are kept. */
final class ScriptedOrchestratorModels {
    static final String MODEL_NAME = "anthropic:claude-haiku-5-5";
    private static final String MODEL_PRICING = "{\"claude-haiku-5-5\": {\"input\": 1000.0, \"output\": 2000.0}}";

    private final Map<String, Deque<Script>> scriptsByOperation = new ConcurrentHashMap<>();
    private final Map<String, List<ChatRequest>> requestsByOperation = new ConcurrentHashMap<>();
    private final Map<String, ModelSettings> settingsByOperation = new ConcurrentHashMap<>();
    private final OrchestratorConfig config;
    private final BudgetManager budgetManager;
    private final OrchestratorModels models;

    ScriptedOrchestratorModels() {
        this(Map.of());
    }

    ScriptedOrchestratorModels(Map<String, String> environment) {
        var settings = new HashMap<>(environment);
        settings.putIfAbsent("MODEL_NAME", MODEL_NAME);
        settings.putIfAbsent("MODEL_PRICING", MODEL_PRICING);
        this.config = new OrchestratorConfig(environment(settings));
        this.budgetManager = new BudgetManager(config);
        this.models = new OrchestratorModels(config, modelFactory(), budgetManager, mock(GenAiMetrics.class));
    }

    OrchestratorConfig config() {
        return config;
    }

    BudgetManager budgetManager() {
        return budgetManager;
    }

    OrchestratorModels models() {
        return models;
    }

    /** Makes the next run of the operation answer by the script; a run without a script left fails the model call. */
    void answerNext(String operation, Script script) {
        scriptsByOperation.computeIfAbsent(operation, _ -> new ConcurrentLinkedDeque<>()).add(script);
    }

    /** Makes the next run of the operation answer with the one tool call. */
    void answerNext(String operation, ScriptedToolCall call) {
        answerNext(operation, (_, _, _) -> call);
    }

    List<ChatRequest> requestsOf(String operation) {
        return requestsByOperation.getOrDefault(operation, List.of());
    }

    ModelSettings settingsOf(String operation) {
        return settingsByOperation.get(operation);
    }

    private ModelFactory modelFactory() {
        var factory = mock(ModelFactory.class);
        when(factory.getModel(anyString(), eq(MODEL_NAME), any())).thenAnswer(invocation -> {
            String operation = invocation.getArgument(0);
            settingsByOperation.put(operation, invocation.getArgument(2));
            var listener = new ChatModelEventListener(budgetManager, mock(GenAiMetrics.class), operation, "anthropic", "claude-haiku-5-5",
                    MODEL_NAME, null);
            return new GenAiModel(new FakeChatModel(scriptOf(operation), List.of(listener, recorderOf(operation))));
        });
        return factory;
    }

    private Script scriptOf(String operation) {
        var scripts = scriptsByOperation.computeIfAbsent(operation, _ -> new ConcurrentLinkedDeque<>());
        var currentScript = new AtomicReference<Script>();
        return (userText, round, priorResults) -> {
            if (round == 0) {
                currentScript.set(scripts.poll());
            }
            var script = currentScript.get();
            if (script == null) {
                throw new IllegalStateException("No scripted answer is left for the operation %s".formatted(operation));
            }
            return script.nextCall(userText, round, priorResults);
        };
    }

    private ChatModelListener recorderOf(String operation) {
        var requests = requestsByOperation.computeIfAbsent(operation, _ -> new CopyOnWriteArrayList<>());
        return new ChatModelListener() {
            @Override
            public void onRequest(ChatModelRequestContext context) {
                requests.add(context.chatRequest());
            }
        };
    }
}
