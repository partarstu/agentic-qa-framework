// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.quaia.core.model.ModelFactory.ModelAddress;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import io.avaje.inject.Bean;
import io.avaje.inject.Factory;
import org.quaia.agents.*;
import org.quaia.agents.BestUiElementMatchSelectionAgent.BestUiElementVisualMatchResult;
import org.quaia.agents.DbUiElementSelectionAgent.DbUiElementSelectionResult;
import org.quaia.agents.KnowledgeSuggestionAgent.KnowledgeSuggestionResult;
import org.quaia.agents.UiElementDescriptionExtractionAgent.UiElementDescriptionResult;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementDescription;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementIdentificationResult;
import org.quaia.agents.UiElementGrounder.SchemaConstrainedUiElementGrounder;
import org.quaia.agents.UiElementGrounder.ToolCallingUiElementGrounder;
import org.quaia.agents.UiElementGroundingAgent.BoundingBoxes;
import org.quaia.agents.UiElementGroundingAgent.ElementRegion;
import org.quaia.agents.UiElementResolutionAgent.UiElementLocationResult;
import org.quaia.agents.UiStateCheckAgent.UiStateCheckResult;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.tools.InheritanceAwareToolProvider;
import org.quaia.core.tools.TestContextDataTools;
import org.quaia.dto.*;
import org.quaia.tools.*;

import java.util.List;

import static dev.langchain4j.service.AiServices.builder;
import static org.quaia.UiTestAgentConfig.GroundingOutputFormat.CENTER_AND_SIZE;
import static org.quaia.agents.UiElementGrounder.GroundingProtocol.HOLO_CLICK_POSITION;
import static org.quaia.agents.UiElementGrounder.GroundingProtocol.QWEN_CLICK_POINT;
import static org.quaia.core.agents.AgentServiceDefaults.subAgentBuilder;
import static org.quaia.core.agents.AgentServiceDefaults.withAgentDefaults;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/**
 * Avaje DI factory that produces all UI agent beans.
 * The class itself is NOT a bean - only its @Bean methods produce beans.
 */
@UiAgentRequestScope
@Factory
class UiAgentsBeanFactory {
    /**
     * LangChain4j's own default for {@code maxToolCallingRoundTrips}, applied whenever an operator can
     * intervene and the unattended tool-call budget must not cap the agent's round trips.
     */
    private static final int SUPERVISED_MAX_TOOL_CALLING_ROUND_TRIPS = 100;

    private final ModelFactory modelFactory;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final BudgetManager budgetManager;

    UiAgentsBeanFactory(ModelFactory modelFactory, UiTestAgentConfig uiTestAgentConfig, BudgetManager budgetManager) {
        this.modelFactory = modelFactory;
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.budgetManager = budgetManager;
    }

    /**
     * The unattended tool-call budget exists to stop runaway automation; in supervised mode an operator can
     * always intervene, so the framework default applies instead of the budget.
     */
    int resolveMaxToolCallingRoundTrips() {
        return uiTestAgentConfig.isFullyUnattended()
                ? uiTestAgentConfig.budgets().toolCallsBudget()
                : SUPERVISED_MAX_TOOL_CALLING_ROUND_TRIPS;
    }

    // Knowledge Collection - used by UiElementResolutionService
    @Bean
    UiElementResolutionAgent getKnowledgeCollectionElementResolutionAgent(
            ElementLocatorTools elementLocatorTools,
            UiElementDbTools uiElementDbTools,
            SpinnerTools spinnerTools) {
        var model = modelFactory.getModel("resolve_knowledge_collection_element",
                uiTestAgentConfig.getKnowledgeCollectionElementResolutionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getKnowledgeCollectionElementResolutionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "knowledge/knowledge_collection_element_resolution", uiTestAgentConfig.getKnowledgeCollectionElementResolutionAgentPromptVersion(), "ui_element_resolution_prompt.md");
        var tools = List.of(elementLocatorTools, uiElementDbTools, spinnerTools);
        var agent = AgentDescription.of("resolve_knowledge_collection_element",
                uiTestAgentConfig.getKnowledgeCollectionElementResolutionAgentModel(), UiElementLocationResult.class, null, tools);
        return subAgentBuilder(UiElementResolutionAgent.class, agent, actionErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, tools, UiElementLocationResult.class))
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    @Bean
    KnowledgeSuggestionAgent getKnowledgeSuggestionAgent() {
        var model = modelFactory.getModel("suggest_knowledge",
                uiTestAgentConfig.getKnowledgeSuggestionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getKnowledgeSuggestionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "knowledge/suggestion", uiTestAgentConfig.getKnowledgeSuggestionAgentPromptVersion(), "knowledge_suggestion_prompt.md");
        var agent = resultToolAgent("suggest_knowledge", uiTestAgentConfig.getKnowledgeSuggestionAgentModel(),
                KnowledgeSuggestionResult.class);
        return withActionDefaults(builder(KnowledgeSuggestionAgent.class), agent, KnowledgeSuggestionResult.empty())
                .chatModel(model.chatModel())
                .systemMessageProvider(_ -> prompt)
                .build();
    }

    @Bean
    UiStateCheckAgent getUiStateCheckAgent() {
        var prompt = loadSystemPrompt(uiTestAgentConfig, "common/ui_state_checker", uiTestAgentConfig.getUiStateCheckAgentPromptVersion(), "ui_state_checker_prompt.md");
        var agent = resultToolAgent("check_ui_state", uiTestAgentConfig.getUiStateCheckAgentModel(), UiStateCheckResult.class);
        return withActionDefaults(builder(UiStateCheckAgent.class), agent, new UiStateCheckResult(false, ""))
                .chatModel(modelFactory.getModel("check_ui_state", uiTestAgentConfig.getUiStateCheckAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getUiStateCheckAgentModel())).chatModel())
                .systemMessageProvider(_ -> prompt)
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    @Bean
    UiTestStepVerificationAgent getTestStepVerificationAgent() {
        var address = uiTestAgentConfig.getTestStepVerificationAgentModel();
        var model = modelFactory.getModel("verify_test_step", address,
                uiTestAgentConfig.models().subAgentSettings(address).withMaxRetries(uiTestAgentConfig.getVerificationModelMaxRetries()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "test_step/verifier", uiTestAgentConfig.getTestStepVerificationAgentPromptVersion(), "verification_execution_prompt.md");
        var agent = resultToolAgent("verify_test_step", uiTestAgentConfig.getTestStepVerificationAgentModel(),
                AspectVerificationResult.class);
        return subAgentBuilder(UiTestStepVerificationAgent.class, agent, verificationErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, List.of(), AspectVerificationResult.class))
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    @Bean
    UiPreconditionVerificationAgent getPreconditionVerificationAgent() {
        var address = uiTestAgentConfig.getPreconditionVerificationAgentModel();
        var model = modelFactory.getModel("verify_precondition", address,
                uiTestAgentConfig.models().subAgentSettings(address).withMaxRetries(uiTestAgentConfig.getVerificationModelMaxRetries()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "precondition/verifier", uiTestAgentConfig.getPreconditionVerificationAgentPromptVersion(), "precondition_verification_prompt.md");
        var agent = resultToolAgent("verify_precondition", uiTestAgentConfig.getPreconditionVerificationAgentModel(),
                AspectVerificationResult.class);
        return subAgentBuilder(UiPreconditionVerificationAgent.class, agent, verificationErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, List.of(), AspectVerificationResult.class))
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    @Bean
    UiTestStepActionAgent getUiTestStepActionAgent(
            CommonTools commonTools,
            MouseTools mouseTools,
            KeyboardTools keyboardTools,
            ElementLocatorTools elementLocatorTools,
            TestContextDataTools testContextDataTools) {
        var model = modelFactory.getModel("execute_test_step",
                uiTestAgentConfig.getTestStepActionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getTestStepActionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "test_step/executor", uiTestAgentConfig.getTestStepActionAgentPromptVersion(), "test_step_action_agent_system_prompt.md");
        var tools = List.of(mouseTools, keyboardTools, elementLocatorTools, commonTools, testContextDataTools);
        var agent = AgentDescription.of("execute_test_step", uiTestAgentConfig.getTestStepActionAgentModel(), EmptyExecutionResult.class,
                null, tools);
        return subAgentBuilder(UiTestStepActionAgent.class, agent, actionErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, tools, EmptyExecutionResult.class))
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    @Bean
    UiPreconditionActionAgent getPreconditionActionAgent(
            CommonTools commonTools,
            MouseTools mouseTools,
            KeyboardTools keyboardTools,
            ElementLocatorTools elementLocatorTools,
            TestContextDataTools testContextDataTools) {
        var model = modelFactory.getModel("execute_precondition",
                uiTestAgentConfig.getPreconditionActionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getPreconditionActionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "precondition/executor", uiTestAgentConfig.getPreconditionAgentPromptVersion(), "precondition_action_agent_system_prompt.md");
        var tools = List.of(mouseTools, keyboardTools, elementLocatorTools, commonTools, testContextDataTools);
        var agent = AgentDescription.of("execute_precondition", uiTestAgentConfig.getPreconditionActionAgentModel(),
                EmptyExecutionResult.class, null, tools);
        return subAgentBuilder(UiPreconditionActionAgent.class, agent, actionErrorHandler(), model.chatModel(), prompt,
                new InheritanceAwareToolProvider<>(budgetManager, tools, EmptyExecutionResult.class))
                .maxToolCallingRoundTrips(resolveMaxToolCallingRoundTrips())
                .build();
    }

    /**
     * A dedicated GUI grounding model is asked through the request shape it was trained on, which is measurably more accurate
     * than a tool call; every other model reports the location by calling the final-result tool.
     */
    @Bean
    UiElementGrounder getUiElementGrounder() {
        var modelName = uiTestAgentConfig.getElementBoundingBoxAgentModel();
        var route = ModelAddress.parse(modelName).route();
        var promptVersion = uiTestAgentConfig.getElementBoundingBoxAgentPromptVersion();
        var format = uiTestAgentConfig.getGroundingOutputFormat();
        // Both self-hosted models are asked the way their vendor documents localization: their own instruction, no system
        // prompt, and a constrained schema rather than a tool call.
        if (format == CENTER_AND_SIZE) {
            var protocol = switch (route) {
                case HCOMPANY_ENDPOINT -> HOLO_CLICK_POSITION;
                case QWEN_ENDPOINT -> QWEN_CLICK_POINT;
                default -> null;
            };
            if (protocol != null) {
                return new SchemaConstrainedUiElementGrounder(
                        modelFactory.getSchemaConstrainedGroundingModel("ground_element", modelName).chatModel(),
                        uiTestAgentConfig, protocol);
            }
        }
        var chatModel = modelFactory.getModel("ground_element", modelName, uiTestAgentConfig.models().subAgentSettings(modelName))
                .chatModel();
        return switch (format) {
            case BOUNDING_BOX -> toolCallingGrounder(chatModel, modelName,
                    loadSystemPrompt(uiTestAgentConfig, "element_locator/bounding_box", promptVersion, "element_bounding_box_prompt.md"),
                    new BoundingBoxes(List.of()));
            case CENTER_AND_SIZE -> toolCallingGrounder(chatModel, modelName,
                    loadSystemPrompt(uiTestAgentConfig, "element_locator/element_region", promptVersion, "element_region_prompt.md"),
                    new ElementRegion(0, 0, 0, 0));
        };
    }

    private UiElementGrounder toolCallingGrounder(ChatModel chatModel, String modelName, String systemPrompt, Object finalResultTool) {
        var description = resultToolAgent("ground_element", modelName, finalResultTool.getClass());
        var agent = withActionDefaults(builder(UiElementGroundingAgent.class), description, finalResultTool)
                .chatModel(chatModel)
                .systemMessageProvider(_ -> systemPrompt)
                .build();
        return new ToolCallingUiElementGrounder(agent, uiTestAgentConfig);
    }

    @Bean
    BestUiElementMatchSelectionAgent getBestUiElementMatchSelectionAgent() {
        var model = modelFactory.getModel("match_ui_element_visually",
                uiTestAgentConfig.getUiElementVisualMatchAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getUiElementVisualMatchAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "element_locator/best_ui_match_selection", uiTestAgentConfig.getElementSelectionAgentPromptVersion(), "find_best_matching_ui_element_id.md");
        var agent = resultToolAgent("match_ui_element_visually", uiTestAgentConfig.getUiElementVisualMatchAgentModel(),
                BestUiElementVisualMatchResult.class);
        return withActionDefaults(builder(BestUiElementMatchSelectionAgent.class), agent, new BestUiElementVisualMatchResult(false, "", ""))
                .chatModel(model.chatModel())
                .systemMessageProvider(_ -> prompt)
                .build();
    }

    @Bean
    UiElementDescriptionExtractionAgent getUiElementDescriptionExtractionAgent() {
        var model = modelFactory.getModel("extract_ui_element_description",
                uiTestAgentConfig.getUiElementDescriptionExtractionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getUiElementDescriptionExtractionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "element_describer", uiTestAgentConfig.getUiElementDescriptionExtractionAgentPromptVersion(), "ui_element_description_extraction_prompt.md");
        var agent = resultToolAgent("extract_ui_element_description",
                uiTestAgentConfig.getUiElementDescriptionExtractionAgentModel(), UiElementDescriptionResult.class);
        return withActionDefaults(builder(UiElementDescriptionExtractionAgent.class), agent, UiElementDescriptionResult.empty())
                .chatModel(model.chatModel())
                .systemMessageProvider(_ -> prompt)
                .build();
    }

    @Bean
    UiElementExtendedDescriptionAgent getUiElementExtendedDescriptionAgent() {
        var model = modelFactory.getModel("match_ui_element_description",
                uiTestAgentConfig.getUiElementDescriptionMatcherAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getUiElementDescriptionMatcherAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "element_describer", uiTestAgentConfig.getUiElementDescriptionMatcherAgentPromptVersion(), "description_matcher_prompt.md");
        var resultTool = new UiElementIdentificationResult(false, false, new UiElementDescription("", "", "", "", false));
        var agent = resultToolAgent("match_ui_element_description", uiTestAgentConfig.getUiElementDescriptionMatcherAgentModel(),
                UiElementIdentificationResult.class);
        return withActionDefaults(builder(UiElementExtendedDescriptionAgent.class), agent, resultTool)
                .chatModel(model.chatModel())
                .systemMessageProvider(_ -> prompt)
                .build();
    }

    @Bean
    DbUiElementSelectionAgent getDbUiElementSelectionAgent() {
        var model = modelFactory.getModel("select_db_element",
                uiTestAgentConfig.getDbElementCandidateSelectionAgentModel(), uiTestAgentConfig.models().subAgentSettings(uiTestAgentConfig.getDbElementCandidateSelectionAgentModel()));
        var prompt = loadSystemPrompt(uiTestAgentConfig, "db_element_selector", uiTestAgentConfig.getDbElementCandidateSelectionAgentPromptVersion(), "select_best_db_search_result_prompt.md");
        var agent = resultToolAgent("select_db_element", uiTestAgentConfig.getDbElementCandidateSelectionAgentModel(),
                DbUiElementSelectionResult.class);
        return withActionDefaults(builder(DbUiElementSelectionAgent.class), agent, new DbUiElementSelectionResult(false, false, "", ""))
                .chatModel(model.chatModel())
                .systemMessageProvider(_ -> prompt)
                .build();
    }

    private UiToolErrorHandler actionErrorHandler() {
        return new UiToolErrorHandler(uiTestAgentConfig.getActionRetryPolicy(), uiTestAgentConfig);
    }

    // An agent that has only its result tools uses no UI tool, so the UI-specific error handling does not apply to it.
    private <S> AiServices<S> withActionDefaults(AiServices<S> builder, AgentDescription agent, Object resultTool) {
        var retryPolicy = uiTestAgentConfig.getActionRetryPolicy();
        return withAgentDefaults(builder, agent, new DefaultToolErrorHandler(retryPolicy), resultTool);
    }

    private UiToolErrorHandler verificationErrorHandler() {
        return new UiToolErrorHandler(uiTestAgentConfig.getVerificationRetryPolicy(), uiTestAgentConfig);
    }

    private static AgentDescription resultToolAgent(String operationName, String modelName, Class<?> resultType) {
        return new AgentDescription(operationName, modelName, resultType, null, List.of());
    }
}
