// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import jakarta.inject.Inject;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import org.quaia.knowledge_graph.service.EmbeddingService;
import org.quaia.knowledge_graph.service.FailureContextService;

import java.util.List;
import java.util.UUID;

import static java.util.Objects.requireNonNull;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.*;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.isBlank;

/**
 * Collecting knowledge-flow tools for the knowledge persistence feature.
 * Provides tools for creating atomic procedures and linking them to UI
 * elements.
 */
@UiAgentRequestScope
class KnowledgeElementTools extends UiAbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeElementTools.class);

    private final ProcedureRepository procedureRepository;
    private final EmbeddingService embeddingService;
    private final FailureContextService failureContextService;

    @Inject
    KnowledgeElementTools(UiStateCheckAgent uiStateCheckAgent,
                          ProcedureRepository procedureRepository,
                          EmbeddingService embeddingService,
                          FailureContextService failureContextService) {
        super(uiStateCheckAgent);
        this.procedureRepository = requireNonNull(procedureRepository, "procedureRepository");
        this.embeddingService = requireNonNull(embeddingService, "embeddingService");
        this.failureContextService = requireNonNull(failureContextService, "failureContextService");
    }

    /**
     * Creates an atomic procedure and links it to the specified UI element via
     * a TARGETS relationship.
     */
    @Tool("Creates an atomic procedure with a TARGETS relationship to the specified UI element.")
    public DefineAtomicStepResult defineAtomicStepWithElement(
            @P("Description of the atomic procedure step") String stepDescription,
            @P("UUID of the UI element this step targets") UUID elementId,
            @P(value = "List of test data values relevant to this atomic step", required = false) List<String> testData,
            @P(value = "Description of expected results after executing this step", required = false) String expectedResults,
            @P("True if this atomic step is a part of the test precondition, False if it is a part of the test step") boolean isPreconditionStep) {
        requireNonBlank(stepDescription, "Step description cannot be empty");
        requireNonNull(elementId, "elementId");

        try {
            var atomicStep = Procedure.createAtomic(
                    stepDescription,
                    testData != null ? testData : List.of(),
                    expectedResults != null ? expectedResults : "",
                    List.of(), List.of(), isPreconditionStep);
            var embedding = embeddingService.embed(stepDescription);
            procedureRepository.save(atomicStep, embedding.vector());
            procedureRepository.linkToUiElement(atomicStep.id(), elementId);
            LOG.info("Created atomic procedure '{}' (id={}) targeting UI element {}",
                    stepDescription, atomicStep.id(), elementId);
            return new DefineAtomicStepResult(true, atomicStep.id(),
                    "Atomic step created and linked to UI element successfully");
        } catch (Exception e) {
            throw rethrowAsToolException(e, "defining atomic step with UI element");
        }
    }

    @Tool("Retrieves known failure hints and resolutions for a procedure.")
    public List<String> queryProcedureFailureHints(@P("UUID of the procedure") UUID procedureId) {
        return failureContextService.findFailureHints(procedureId);
    }

    @Description("Result of creating an atomic procedure with a TARGETS relationship to a UI element.")
    record DefineAtomicStepResult(
            @Description("Whether the step was successfully created") boolean success,
            @Description("UUID of the created atomic procedure") UUID procedureId,
            @Description("Additional message") String message) {
    }
}
