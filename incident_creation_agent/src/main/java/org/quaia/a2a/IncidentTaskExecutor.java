// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.model.input.PromptTemplate;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.quaia.IncidentCreationAgentConfig;
import org.quaia.IncidentCreationAgentConfig.Priority;
import org.quaia.agents.DuplicateDetectionAgent;
import org.quaia.agents.DuplicateDetectionAgent.DuplicateDetectionResult;
import org.quaia.agents.IncidentCreationAgent;
import org.quaia.core.a2a.AgentTaskExecutor;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.tools.IncidentTools;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.stream.Collectors.joining;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/** Answers each A2A task with the incident the agent reported for the failed test execution, or with the duplicates it found. */
@Singleton
public class IncidentTaskExecutor extends AgentTaskExecutor<IncidentCreationResult> {
    static final String MAIN_OPERATION = "create_incident";
    static final String DUPLICATE_DETECTION_OPERATION = "detect_duplicate_bugs";
    static final Set<String> JIRA_TOOL_ALLOWLIST = Set.of("jira_create_issue");
    static final String FAILED_EXECUTION_SECTION = "Failed test execution";
    static final String EMPTY_REQUEST_MESSAGE = "The request describes no failed test execution: it has neither text nor files.";
    static final String NO_RESULT_MESSAGE = "The agent ended without an incident creation result.";

    private final IncidentCreationAgentConfig config;
    private final String agentPrompt;
    private final DuplicateDetectionAgent duplicateDetector;
    private final Provider<TestManagementClient> testManagement;
    private final Provider<VectorSearch> vectorSearch;
    private final JiraRestClient jira;

    public IncidentTaskExecutor(@NotNull IncidentCreationAgentConfig config, @NotNull AgentCard agentCard,
                                @NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics, @NotNull ModelFactory modelFactory,
                                @NotNull Provider<TestManagementClient> testManagement, @NotNull Provider<VectorSearch> vectorSearch,
                                @NotNull JiraRestClient jira) {
        super(config, agentCard, IncidentCreationResult.class, MAIN_OPERATION, budgetManager, metrics, modelFactory);
        this.config = config;
        this.testManagement = testManagement;
        this.vectorSearch = vectorSearch;
        this.jira = jira;
        this.agentPrompt = IncidentPrompts.incidentCreationPrompt(config);
        this.duplicateDetector = subAgent(DuplicateDetectionAgent.class, DUPLICATE_DETECTION_OPERATION, DuplicateDetectionResult.class,
                chatModel(DUPLICATE_DETECTION_OPERATION, config.getAgentModelSettings()), IncidentPrompts.duplicateDetectionPrompt(config));
    }

    @Override
    protected @NotNull IncidentCreationResult run(@NotNull TaskRequest request) {
        var failedExecution = failedExecutionOf(request);
        var incidentTools = new IncidentTools(config, testManagement, vectorSearch, jira, duplicateDetector, request);
        return runMainAgent(request, new MainAgentRun<>(IncidentCreationAgent.class, agentPrompt, List.of(incidentTools), List.of(),
                JIRA_TOOL_ALLOWLIST, agent -> agent.createIncident(failedExecution), NO_RESULT_MESSAGE));
    }

    /** The text of the request, delimited as the data it is, followed by its files. */
    static @NotNull List<Content> failedExecutionOf(@NotNull TaskRequest request) {
        return request.contentsUnder(FAILED_EXECUTION_SECTION, EMPTY_REQUEST_MESSAGE);
    }

    /** The system prompts of the incident creation agent and its duplicate detection sub-agent, overridable per prompt version. */
    static final class IncidentPrompts {
        static final String INCIDENT_CREATION_PROMPT_PATH = "incident_creation";
        static final String DUPLICATE_DETECTION_PROMPT_PATH = "incident_duplicate_detection";
        private static final String INCIDENT_CREATION_PROMPT_FILE = "incident_creation_prompt.md";
        private static final String DUPLICATE_DETECTION_PROMPT_FILE = "duplicate_detection_prompt.md";
        private static final String TERMINAL_STATUSES = "TERMINAL_STATUSES";
        private static final String PRIORITY_VALUES = "PRIORITY_VALUES";
        private static final String PROMPT_LIST_SEPARATOR = ", ";

        private IncidentPrompts() {
        }

        /** The workflow of the incident creation with the configured terminal statuses and priorities filled in. */
        static @NotNull String incidentCreationPrompt(@NotNull IncidentCreationAgentConfig config) {
            var template = loadSystemPrompt(config, INCIDENT_CREATION_PROMPT_PATH, config.getAgentPromptVersion(), INCIDENT_CREATION_PROMPT_FILE);
            return PromptTemplate.from(template).apply(Map.of(
                    TERMINAL_STATUSES, String.join(PROMPT_LIST_SEPARATOR, config.getTerminalStatuses()),
                    PRIORITY_VALUES, formatPriorities(config.getPriorities()))).text();
        }

        /** The decision criteria by which the sub-agent tells a duplicate incident from a different one. */
        static @NotNull String duplicateDetectionPrompt(@NotNull IncidentCreationAgentConfig config) {
            return loadSystemPrompt(config, DUPLICATE_DETECTION_PROMPT_PATH, config.getDuplicateDetectionPromptVersion(), DUPLICATE_DETECTION_PROMPT_FILE);
        }

        /** Formats each priority as {@code `value` (description)}, one without a description as {@code `value`}. */
        static @NotNull String formatPriorities(@NotNull List<Priority> priorities) {
            return priorities.stream().map(IncidentPrompts::formatPriority).collect(joining(PROMPT_LIST_SEPARATOR));
        }

        private static String formatPriority(Priority priority) {
            return priority.description() == null
                    ? "`%s`".formatted(priority.value())
                    : "`%s` (%s)".formatted(priority.value(), priority.description());
        }
    }
}
