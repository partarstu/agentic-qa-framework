// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.quaia.config.scopes.UiAgentRequestScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.TestCase;
import org.quaia.panel.OperatorPrompts.ExecutionItemContext;
import org.quaia.knowledge_graph.service.KnowledgeIngestionService.IngestionNode;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.ExecutionStateTracker;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.SatisfiesEdgeService;
import org.quaia.knowledge_graph.service.SimilarChildrenService;
import org.quaia.knowledge_graph.service.SuggestionService;
import org.quaia.knowledge_graph.service.SuggestionService.SuggestionContext;
import org.quaia.knowledge_graph.service.UiElementResolutionService;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.OperatorPrompts.ProcedureEditorSession;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Service for triggering the Human-in-the-Loop knowledge collection flows.
 * Extracted from KnowledgeBasedExecutionOrchestrator to break the circular dependency
 * between StepExecutionOrchestrator and KnowledgeBasedExecutionOrchestrator.
 */
@UiAgentRequestScope
public class ProcedureKnowledgeCollectionService {
    private static final Logger LOG = LoggerFactory.getLogger(ProcedureKnowledgeCollectionService.class);

    private final KnowledgeService knowledgeService;
    private final SuggestionService suggestionService;
    private final SimilarChildrenService similarChildrenService;
    private final UiElementResolutionService uiElementResolutionService;
    private final OperatorPrompts operatorPrompts;
    private final ExecutionStateTracker stateTracker;
    private final SatisfiesEdgeService satisfiesEdgeService;

    public ProcedureKnowledgeCollectionService(KnowledgeService knowledgeService,
                                               SuggestionService suggestionService,
                                               SimilarChildrenService similarChildrenService,
                                               UiElementResolutionService uiElementResolutionService,
                                               OperatorPrompts operatorPrompts,
                                               ExecutionStateTracker stateTracker,
                                               SatisfiesEdgeService satisfiesEdgeService) {
        this.knowledgeService = knowledgeService;
        this.suggestionService = suggestionService;
        this.similarChildrenService = similarChildrenService;
        this.uiElementResolutionService = uiElementResolutionService;
        this.operatorPrompts = operatorPrompts;
        this.stateTracker = stateTracker;
        this.satisfiesEdgeService = satisfiesEdgeService;
    }

    /** Lets the operator create a procedure for the item, pre-filled with AI suggestions; ingesting it is the caller's job. */
    public Optional<IngestionNode> triggerNewProcedureFlow(String itemDescription,
                                                           List<String> testData,
                                                           String expectedResults,
                                                           boolean isPrecondition,
                                                           TestCase testCase) {
        LOG.info("Triggering new procedure knowledge collection flow for: '{}'", itemDescription);
        var precedingEffects = stateTracker.getEffectPhrasesBeforeCurrentItem();
        var session = editorSession(new ExecutionItemContext(itemDescription, testData, isPrecondition), testData, expectedResults,
                testCase, precedingEffects);
        return operatorPrompts.createProcedure(session, precedingEffects);
    }

    /**
     * Lets the operator edit the procedure, or one of its parents the operator moves up to, returning the edited node for the caller
     * to ingest.
     */
    public ProcedureEditResult triggerEditProcedureFlow(Procedure startingProcedure, List<String> testData,
                                                        String expectedResults,
                                                        ExecutionItemContext itemContext,
                                                        TestCase testCase) {
        var session = editorSession(itemContext, testData, expectedResults, testCase, stateTracker.getEffectPhrasesInExecutionOrder());
        var outcome = operatorPrompts.editProcedure(session, startingProcedure, stateTracker::getEffectPhrasesInExecutionOrder);
        if (outcome.deleted()) {
            LOG.info("Procedure {} deleted by user", outcome.procedureId());
            return ProcedureEditResult.cancelled();
        }
        if (outcome.procedureId() != null && outcome.result() instanceof IngestionNode.NewProcedure np) {
            LOG.info("Procedure '{}' edited by user", np.procedure().description());
            return ProcedureEditResult.saved(outcome.procedureId(), np);
        }
        return ProcedureEditResult.cancelled();
    }

    private ProcedureEditorSession editorSession(ExecutionItemContext itemContext, List<String> testData, String expectedResults,
                                                 TestCase testCase, List<String> currentEffects) {
        var suggestionContext = new SuggestionContext(testCase, stateTracker.getExecutedAtomicProcedures(), currentEffects, testData,
                expectedResults);
        return new ProcedureEditorSession(itemContext, suggestionContext, knowledgeService, suggestionService, similarChildrenService,
                uiElementResolutionService, satisfiesEdgeService);
    }

    public record ProcedureEditResult(boolean isSaved, Optional<UUID> savedProcedureId,
                                      Optional<IngestionNode.NewProcedure> updatedNode) {
        public static ProcedureEditResult cancelled() {
            return new ProcedureEditResult(false, Optional.empty(), Optional.empty());
        }

        public static ProcedureEditResult saved(UUID id, IngestionNode.NewProcedure node) {
            return new ProcedureEditResult(true, Optional.of(id), Optional.of(node));
        }
    }
}
