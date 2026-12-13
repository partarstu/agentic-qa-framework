// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.knowledge_graph.execution.ExecutionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.StepResolution.MatchConfidence;
import org.quaia.knowledge_graph.model.node.StepResolution.Source;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository.UnsatisfiedPrerequisite;
import org.quaia.knowledge_graph.service.ExecutionStateTracker;
import org.quaia.knowledge_graph.service.KnowledgeIngestionService;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.ProcedureUsageByTestCaseTrackingService;
import org.quaia.knowledge_graph.service.SatisfiesEdgeService;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.OperatorPrompts.ExecutionItemContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.quaia.panel.OperatorPrompts.PopupType.INFO;
import static org.quaia.panel.OperatorPrompts.PopupType.WARNING;

/** Resolves an execution item to a known procedure, from the knowledge graph or with the operator's help. */
@UiAgentRequestScope
public final class ProcedureResolver {
    private static final Logger LOG = LoggerFactory.getLogger(ProcedureResolver.class);

    private final KnowledgeService knowledgeService;
    private final KnowledgeIngestionService knowledgeIngestionService;
    private final ProcedureKnowledgeCollectionService procedureKnowledgeService;
    private final SatisfiesEdgeService satisfiesEdgeService;
    private final ProcedureUsageByTestCaseTrackingService procedureUsageByTestCaseTrackingService;
    private final OperatorPrompts operatorPrompts;
    private final UiTestAgentConfig uiTestAgentConfig;

    public ProcedureResolver(KnowledgeService knowledgeService,
                             KnowledgeIngestionService knowledgeIngestionService,
                             ProcedureKnowledgeCollectionService procedureKnowledgeService,
                             SatisfiesEdgeService satisfiesEdgeService,
                             ProcedureUsageByTestCaseTrackingService procedureUsageByTestCaseTrackingService,
                             OperatorPrompts operatorPrompts,
                             UiTestAgentConfig uiTestAgentConfig) {
        this.knowledgeService = knowledgeService;
        this.knowledgeIngestionService = knowledgeIngestionService;
        this.procedureKnowledgeService = procedureKnowledgeService;
        this.satisfiesEdgeService = satisfiesEdgeService;
        this.procedureUsageByTestCaseTrackingService = procedureUsageByTestCaseTrackingService;
        this.operatorPrompts = operatorPrompts;
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    Optional<KnowledgeService.MatchResult> findBestMatch(ExecutionItem item, ExecutionStateTracker stateTracker) {
        return knowledgeService.findBestMatch(item.getDescription(), stateTracker.getEffectNodeIds(), stateTracker.getRecentParentIds());
    }

    ProcedureLookup lookup(@NotNull KnowledgeService.MatchResult match, @NotNull ExecutionStateTracker stateTracker) {
        var feasible = selectFeasibleProcedure(match.allMatches());
        if (feasible.isPresent() && match.confidence() == MatchConfidence.HIGH) {
            return new ProcedureLookup.DirectMatch(feasible.get(), match.selectedHasLowStability());
        }
        if (match.confidence() == MatchConfidence.HIGH) {
            // High semantic score but no feasible procedure — prerequisites are the blocker
            var topCandidate = match.allMatches().getFirst();
            var missing = satisfiesEdgeService.findUnsatisfiedPrerequisites(
                    topCandidate.procedure().id(),
                    stateTracker.getEffectNodeIds());
            return new ProcedureLookup.NeedsUserResolution(match, missing);
        }
        // LOW confidence — semantic score too low; prerequisites are irrelevant
        return new ProcedureLookup.NeedsUserResolution(match, List.of());
    }

    /**
     * Adds the effects of the preconditions and test steps before the starting step, which the operator has already executed.
     */
    void seedEffectsOfSkippedItems(@NotNull TestCase testCase, int startingStepIndex, @NotNull ExecutionStateTracker stateTracker) {
        if (startingStepIndex == 0) {
            return;
        }
        var skippedDescriptions = Stream.concat(
                testCase.preconditions().stream().map(Precondition::description),
                testCase.testSteps().subList(0, startingStepIndex).stream().map(TestStep::stepDescription)).toList();
        LOG.info("Seeding the effects of {} skipped item(s) before starting from step #{}", skippedDescriptions.size(), startingStepIndex);
        skippedDescriptions.forEach(description -> seedEffectsOfSkippedItem(description, stateTracker));
    }

    void detectAndWarnOrderingConflicts(TestCase testCase) {
        if (uiTestAgentConfig.isFullyUnattended()) {
            LOG.debug("Ordering conflict detection skipped: running in UNATTENDED mode");
            return;
        }
        if (!satisfiesEdgeService.hasSatisfiesEdges()) {
            LOG.debug("Ordering conflict detection skipped: no SATISFIES edges in graph yet");
            return;
        }
        var steps = testCase.testSteps();
        var descriptions = steps.stream().map(TestStep::stepDescription).toList();
        // Batch-embed all descriptions in one pass instead of embedding each individually
        var embeddings = knowledgeService.embedBatch(descriptions);

        List<UUID> orderedIds = new ArrayList<>();
        Map<UUID, Integer> indexMap = new HashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            var match = knowledgeService.findTopSemanticMatch(embeddings.get(i));
            if (match.isPresent()) {
                UUID procId = match.get().id();
                if (!indexMap.containsKey(procId)) {
                    orderedIds.add(procId);
                    indexMap.put(procId, i);
                }
            }
        }
        if (orderedIds.isEmpty()) {
            LOG.debug("Ordering conflict detection: no semantic matches found for any step, skipping");
            return;
        }
        var conflicts = satisfiesEdgeService.findOrderingConflicts(orderedIds, indexMap);
        if (conflicts.isEmpty()) {
            LOG.info("Ordering conflict detection: no conflicts found for test case '{}'", testCase.name());
        } else {
            String details = String.join("\n", conflicts.stream().map(c -> {
                int producerIndex = indexMap.get(c.producerId());
                int consumerIndex = indexMap.get(c.consumerId());
                return "- Step '%s' requires an effect produced by step '%s', but is scheduled to run before it."
                        .formatted(steps.get(consumerIndex).stepDescription(), steps.get(producerIndex).stepDescription());
            }).toList());
            operatorPrompts.showMessage("Ordering Conflicts Detected",
                    "The following test steps appear to be out of order:\n\n" + details, null, WARNING);
        }
    }

    /**
     * Shows the procedure selection popup in a loop, handling RETRY, BROWSE, and CREATE actions until
     * a procedure is resolved or the user terminates.
     */
    UserFeedback resolveWithUserInput(ExecutionItem item, @Nullable KnowledgeService.MatchResult match,
                                      String selectionReason, ExecutionStateTracker stateTracker,
                                      TestCase testCase) {
        String itemDescription = item.getDescription();
        List<String> itemTestData = item.getTestData();
        String itemExpectedResults = item.getExpectedResults();
        boolean isPreconditionItem = item instanceof PreconditionItem;
        while (true) {
            LOG.info("Showing procedure selection popup for '{}'. Reason: {}", itemDescription, selectionReason);
            var selectionResult = operatorPrompts.chooseProcedure(selectionReason, itemDescription, knowledgeService,
                    stateTracker.getEffectNodeIds(), stateTracker.getRecentParentIds(), isPreconditionItem);
            if (selectionResult.isEmpty()) {
                LOG.warn("User cancelled selection for '{}', stopping execution", itemDescription);
                return new UserFeedback.ManualTermination("User cancelled procedure selection for '%s'".formatted(itemDescription));
            }
            var res = selectionResult.get();
            switch (res.action()) {
                case RETRY -> {
                    LOG.info("User selected RETRY for '{}', refreshing matches", itemDescription);
                    knowledgeService.onKnowledgeIngested();
                    var refreshed = refreshBestMatch(itemDescription, stateTracker);
                    if (refreshed.isPresent()) {
                        match = refreshed.get();
                    }
                }
                case BROWSE -> {
                    var refreshed = handleProcedureEdit(res.existingId(), itemDescription, itemTestData,
                            itemExpectedResults, isPreconditionItem, testCase, stateTracker);
                    if (refreshed.isPresent()) {
                        match = refreshed.get();
                    }
                }
                case CREATE -> {
                    LOG.info("User selected CREATE for '{}', opening knowledge collection dialog", itemDescription);
                    var newProcedureResult = procedureKnowledgeService.triggerNewProcedureFlow(itemDescription,
                            itemTestData, itemExpectedResults, isPreconditionItem, testCase);
                    if (newProcedureResult.isEmpty()) {
                        LOG.info("User cancelled new procedure creation for '{}', returning to selection popup", itemDescription);
                        continue;
                    }
                    LOG.info("New procedure created for '{}', ingesting into knowledge DB", itemDescription);
                    knowledgeIngestionService.ingest(newProcedureResult.get());
                    knowledgeService.onKnowledgeIngested();
                    var newMatchOpt = knowledgeService.findBestMatch(itemDescription, stateTracker.getEffectNodeIds(),
                            stateTracker.getRecentParentIds());
                    if (newMatchOpt.isPresent()) {
                        return new UserFeedback.Found(newMatchOpt.get().procedure(), Source.OPERATOR_CREATED);
                    }
                    LOG.warn("No match found after creation for '{}', returning to selection popup", itemDescription);
                }
                case null, default -> {
                }
            }
            // After RETRY or BROWSE, return Found if there's now a feasible high-confidence match
            if (match != null && match.confidence() != MatchConfidence.LOW) {
                var feasible = selectFeasibleProcedure(match.allMatches());
                if (feasible.isPresent()) {
                    return new UserFeedback.Found(feasible.get(), Source.OPERATOR_SELECTED);
                }
            }
        }
    }

    static String buildSelectionReason(String description, ProcedureLookup.NeedsUserResolution res, boolean isPrecondition,
                                       boolean asksUserForNextAction) {
        var itemKind = isPrecondition ? "the test precondition" : "the test step";
        if (res.match() == null) {
            return "No matching procedure found for '%s'. Please create a new one.".formatted(description);
        }
        if (res.match().confidence() == MatchConfidence.LOW) {
            var base = !res.match().wasDemoted()
                    ? "No high-confidence match found for %s '%s'."
                    : res.match().demotedDueToPrerequisites()
                        ? "A high-confidence procedure match was found for '%s' but was demoted because its prerequisites are not satisfied."
                        : "A high-confidence procedure match was found for '%s' but was demoted by a better-ranked contextual match.";
            var template = asksUserForNextAction ? base + " What do you want to do next ?" : base;
            if (!res.match().wasDemoted()) {
                return template.formatted(itemKind, description);
            }
            return template.formatted(description);
        }
        return ("Matching procedure found for '%s' but its prerequisites are not satisfied. Missing: %s")
                .formatted(description, res.missingPrerequisites());
    }

    private void seedEffectsOfSkippedItem(@NotNull String description, @NotNull ExecutionStateTracker stateTracker) {
        // A low-confidence match may be a different procedure, and its effects would unblock steps that are not ready.
        var procedure = knowledgeService.findBestMatch(description, stateTracker.getEffectNodeIds(), stateTracker.getRecentParentIds())
                .filter(match -> match.confidence() == MatchConfidence.HIGH)
                .map(KnowledgeService.MatchResult::procedure);
        if (procedure.isEmpty()) {
            LOG.warn("No known procedure matches the skipped item '{}', its effects are not seeded", description);
            return;
        }
        // Only the procedure's own effects outlive it: a composite's scope drops its children's effects when it closes.
        var effects = knowledgeService.findEffectsForProcedure(procedure.get().id());
        stateTracker.removeEffects(satisfiesEdgeService.findNegatedEffectNodeIds(procedure.get(), stateTracker.getEffectNodeIds()));
        stateTracker.addEffects(effects);
        LOG.debug("Seeded {} effect(s) of procedure '{}' for the skipped item '{}'", effects.size(), procedure.get().description(),
                description);
    }

    /**
     * Returns the first candidate whose prerequisites are all semantically satisfied (per re-ranking scores).
     * Procedures with no prerequisites are always considered feasible.
     */
    private static Optional<Procedure> selectFeasibleProcedure(List<KnowledgeService.ScoredProcedure> candidates) {
        return candidates.stream()
                .filter(sp -> sp.totalPrereqs() == 0 || sp.satisfied() == sp.totalPrereqs())
                .map(KnowledgeService.ScoredProcedure::procedure)
                .findFirst();
    }

    private Optional<KnowledgeService.MatchResult> handleProcedureEdit(UUID procedureId, String itemDescription,
                                                                        List<String> itemTestData, String itemExpectedResults,
                                                                        boolean isPreconditionItem, TestCase testCase,
                                                                        ExecutionStateTracker stateTracker) {
        var existing = knowledgeService.findById(procedureId)
                .orElseThrow(() -> new IllegalStateException("Selected procedure with ID '%s' not found".formatted(procedureId)));
        var testCasesUsingIt = procedureUsageByTestCaseTrackingService.findTestCasesUsingProcedure(existing.id());
        if (!testCasesUsingIt.isEmpty()) {
            String tcList = String.join("\n- ", testCasesUsingIt);
            String msg = "This procedure is used by %d test case(s):\n- %s\n\nEditing it may affect all of them."
                    .formatted(testCasesUsingIt.size(), tcList);
            operatorPrompts.showMessage("Shared Procedure Warning", msg, null, WARNING);
        }
        var itemContext = new ExecutionItemContext(itemDescription, itemTestData, isPreconditionItem);
        var editResult = procedureKnowledgeService.triggerEditProcedureFlow(existing, itemTestData,
                itemExpectedResults, itemContext, testCase);
        if (editResult.isSaved()) {
            knowledgeIngestionService.update(editResult.savedProcedureId().get(), editResult.updatedNode().get());
            knowledgeService.onKnowledgeIngested();
            LOG.info("Procedure edited, re-fetching matches for '{}'", itemDescription);
            var refreshed = refreshBestMatch(itemDescription, stateTracker);
            if (refreshed.isEmpty()) {
                LOG.warn("No matches found after edit for '{}'", itemDescription);
            }
            return refreshed;
        }
        LOG.info("User cancelled the procedure edit flow for '{}'", itemDescription);
        return Optional.empty();
    }

    /**
     * Finds the best match for the given description and tells the operator when none is found.
     * Returns the updated match result, or empty if no match exists.
     */
    private Optional<KnowledgeService.MatchResult> refreshBestMatch(String itemDescription, ExecutionStateTracker stateTracker) {
        var result = knowledgeService.findBestMatch(itemDescription, stateTracker.getEffectNodeIds(), stateTracker.getRecentParentIds());
        if (result.isEmpty()) {
            operatorPrompts.showMessage("No Matches Found", "No matches found. Please create a new procedure.", null, INFO);
        }
        return result;
    }

    sealed interface ProcedureLookup {
        record DirectMatch(Procedure procedure, boolean hasLowStability) implements ProcedureLookup {}

        record NeedsUserResolution(@Nullable KnowledgeService.MatchResult match, List<UnsatisfiedPrerequisite> missingPrerequisites)
                implements ProcedureLookup {}
    }

    sealed interface UserFeedback {
        record Found(Procedure procedure, Source source) implements UserFeedback {
        }

        record ManualTermination(String reason) implements UserFeedback {
        }
    }
}
