// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.a2a;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.input.PromptTemplate;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import java.util.List;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.RequirementsReviewAgentConfig;
import org.quaia.agents.FocusedReviewAgent;
import org.quaia.agents.FocusedReviewAgent.ReviewFindings;
import org.quaia.agents.RequirementsReviewAgent;
import org.quaia.agents.RequirementsReviewAgent.RequirementsReviewFeedback;
import org.quaia.agents.ReviewMergeAgent;
import org.quaia.core.a2a.AgentTaskExecutor;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.DocumentRetrieval;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.tools.RequirementsReviewTools;
import org.quaia.tools.RequirementsReviewTools.AttachmentReviewTools;
import org.quaia.tools.RequirementsReviewTools.ReferenceDocumentationReviewTools;

import java.util.Map;
import java.util.Set;

import static org.quaia.a2a.RequirementsReviewTaskExecutor.ReviewPrompts.*;
import static org.quaia.core.utils.PromptUtils.PART_SEPARATOR;
import static org.quaia.core.utils.PromptUtils.loadSystemPrompt;

/** Answers each A2A task with the review feedback the agent commented on the Jira issue the task names. */
@Singleton
public class RequirementsReviewTaskExecutor extends AgentTaskExecutor<RequirementsReviewFeedback> {
    private static final Logger LOG = LoggerFactory.getLogger(RequirementsReviewTaskExecutor.class);
    static final String MAIN_OPERATION = "review_requirements (lead)";
    static final String FOCUSED_REVIEW_OPERATION = "review_with_attachments";
    static final String MERGE_OPERATION = "merge_reviews";
    static final Set<String> JIRA_TOOL_ALLOWLIST = Set.of("jira_get_issue");
    static final String REVIEW_REQUEST_SECTION = "Requirements review request";
    static final String EMPTY_REQUEST_MESSAGE = "The request names no Jira issue to review: it has neither text nor files.";
    static final String NO_RESULT_MESSAGE = "The agent ended without a requirements review feedback.";

    private final RequirementsReviewAgentConfig config;
    private final String agentPrompt;
    private final RequirementsReviewTools reviewTools;

    public RequirementsReviewTaskExecutor(@NotNull RequirementsReviewAgentConfig config, @NotNull AgentCard agentCard,
                                          @NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics,
                                          @NotNull ModelFactory modelFactory, @NotNull Provider<DocumentRetrieval> documentRetrieval,
                                          @NotNull JiraRestClient jira) {
        super(config, agentCard, RequirementsReviewFeedback.class, MAIN_OPERATION, budgetManager, metrics, modelFactory);
        this.config = config;
        var settings = config.getAgentModelSettings();
        this.agentPrompt = reviewPrompt(config);
        var reviewer = subAgent(FocusedReviewAgent.class, FOCUSED_REVIEW_OPERATION, ReviewFindings.class,
                chatModel(FOCUSED_REVIEW_OPERATION, settings), focusedReviewPrompt(config));
        var merger = subAgent(ReviewMergeAgent.class, MERGE_OPERATION, ReviewFindings.class, chatModel(MERGE_OPERATION, settings),
                mergePrompt(config));
        if (config.isDocumentRetrievalEnabled()) {
            this.reviewTools = new ReferenceDocumentationReviewTools(config.getFocusAreaCount(), jira, reviewer, merger, budgetManager,
                    documentRetrieval);
        } else {
            LOG.info("Document retrieval is disabled: no source has retrieval enabled. The review proceeds on the issue and its "
                    + "attachments only.");
            this.reviewTools = new AttachmentReviewTools(config.getFocusAreaCount(), jira, reviewer, merger, budgetManager);
        }
    }

    @Override
    protected @NotNull RequirementsReviewFeedback run(@NotNull TaskRequest request) {
        var reviewRequest = request.contentsUnder(REVIEW_REQUEST_SECTION, EMPTY_REQUEST_MESSAGE);
        return runMainAgent(request, new MainAgentRun<>(RequirementsReviewAgent.class, agentPrompt, List.of(reviewTools), List.of(),
                JIRA_TOOL_ALLOWLIST, agent -> agent.reviewRequirements(reviewRequest), NO_RESULT_MESSAGE));
    }

    /**
     * The system prompts of the requirements review agent and its focused review and merge sub-agents, each overridable per prompt
     * version; the reference documentation parts are added only when document retrieval is enabled.
     */
    static final class ReviewPrompts {
        static final String REVIEW_PROMPT_PATH = "requirements_review";
        static final String FOCUSED_REVIEW_PROMPT_PATH = "requirements_review_focus";
        static final String MERGE_PROMPT_PATH = "requirements_review_merge";
        static final String REVIEW_PROMPT_FILE = "requirements_review_prompt.md";
        static final String RETRIEVAL_INSTRUCTION_FILE = "retrieval_instruction.md";
        static final String FOCUSED_REVIEW_PROMPT_FILE = "focused_review_prompt.md";
        static final String GROUNDING_SUFFIX_FILE = "retrieval_grounding_suffix.md";
        static final String MERGE_PROMPT_FILE = "merge_reviews_prompt.md";
        private static final String FOCUS_AREA_COUNT = "FOCUS_AREA_COUNT";
        // The loaded prompts end their lines with the platform's separator, so the parts are joined with it too.

        private ReviewPrompts() {
        }

        /** The review workflow with the highest focus area count filled in, followed by the retrieval instruction when retrieval is on. */
        static @NotNull String reviewPrompt(@NotNull RequirementsReviewAgentConfig config) {
            LOG.info("Generating main requirements reviewer system prompt");
            var template = loadSystemPrompt(config, REVIEW_PROMPT_PATH, config.getAgentPromptVersion(), REVIEW_PROMPT_FILE);
            var prompt = PromptTemplate.from(template).apply(Map.of(FOCUS_AREA_COUNT, config.getFocusAreaCount())).text();
            if (!config.isDocumentRetrievalEnabled()) {
                return prompt;
            }
            LOG.info("Generating document retrieval instruction prompt");
            return prompt + PART_SEPARATOR + loadSystemPrompt(config, REVIEW_PROMPT_PATH, config.getAgentPromptVersion(), RETRIEVAL_INSTRUCTION_FILE);
        }

        /** The review criteria of one focus area, followed by the grounding in the reference documentation when retrieval is on. */
        static @NotNull String focusedReviewPrompt(@NotNull RequirementsReviewAgentConfig config) {
            LOG.info("Generating system prompt for sub-agent which performs requirements review with all attachments included");
            var version = config.getFocusedReviewPromptVersion();
            var prompt = loadSystemPrompt(config, FOCUSED_REVIEW_PROMPT_PATH, version, FOCUSED_REVIEW_PROMPT_FILE);
            if (!config.isDocumentRetrievalEnabled()) {
                return prompt;
            }
            return prompt + PART_SEPARATOR + loadSystemPrompt(config, FOCUSED_REVIEW_PROMPT_PATH, version, GROUNDING_SUFFIX_FILE);
        }

        /** How the focused reviews of one issue are merged into one feedback. */
        static @NotNull String mergePrompt(@NotNull RequirementsReviewAgentConfig config) {
            LOG.info("Generating system prompt for sub-agent which merges the focused requirements reviews");
            return loadSystemPrompt(config, MERGE_PROMPT_PATH, config.getMergePromptVersion(), MERGE_PROMPT_FILE);
        }
    }
}
