// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.utils.CommonUtils;
import org.quaia.knowledge_graph.AtomicStepLoop.Attempt;
import org.quaia.knowledge_graph.AtomicStepLoop.Outcome;
import org.quaia.knowledge_graph.ProcedureResolver.ProcedureLookup;
import org.quaia.knowledge_graph.ProcedureResolver.UserFeedback;
import org.quaia.knowledge_graph.StepExecutionOrchestrator.UserDecisionOutcome;
import org.quaia.knowledge_graph.execution.ExecutionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.PreconditionItem;
import org.quaia.knowledge_graph.execution.ExecutionItem.TestStepItem;
import org.quaia.knowledge_graph.execution.ExecutionQueue;
import org.quaia.knowledge_graph.execution.NextAtomicPrefetchCoordinator;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly.Kind;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.StepResolution;
import org.quaia.knowledge_graph.model.node.StepResolution.Source;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport.DatabaseConnectionException;
import org.quaia.knowledge_graph.service.AsyncExecutionPersistenceService;
import org.quaia.knowledge_graph.service.ExecutionRunService;
import org.quaia.knowledge_graph.service.ExecutionStateTracker;
import org.quaia.knowledge_graph.service.ExecutionStateTracker.Checkpoint;
import org.quaia.knowledge_graph.service.KnowledgeService;
import org.quaia.knowledge_graph.service.ProcedureUsageByTestCaseTrackingService;
import org.quaia.panel.OperatorPrompts;
import org.quaia.panel.RunObserver;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.PRECONDITION;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.TEST_STEP;
import static org.quaia.knowledge_graph.ExecutionResultHelper.failedPreconditionResult;
import static org.quaia.knowledge_graph.ExecutionResultHelper.mergeAtomicResults;
import static org.quaia.knowledge_graph.ExecutionResultHelper.mergePreconditionResults;
import static org.quaia.knowledge_graph.ExecutionResultHelper.unsuccessfulStepResult;
import static org.quaia.knowledge_graph.ProcedureResolver.buildSelectionReason;
import static org.quaia.panel.OperatorPrompts.PopupType.ERROR;
import static org.quaia.panel.OperatorPrompts.PopupType.WARNING;

/** Executes a test case item by item: resolves each item to a procedure, runs it and records how the item ended. */
@UiAgentRequestScope
public class KnowledgeBasedExecutionOrchestrator {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeBasedExecutionOrchestrator.class);

    private final ProcedureResolver procedureResolver;
    private final ProcedureOutline procedureOutline;
    private final AtomicStepLoop atomicStepLoop;
    private final KnowledgeService knowledgeService;
    private final StepExecutionOrchestrator stepExecutionOrchestrator;
    private final ProcedureUsageByTestCaseTrackingService procedureUsageByTestCaseTrackingService;
    private final AsyncExecutionPersistenceService asyncExecutionPersistenceService;
    private final OperatorPrompts operatorPrompts;
    private final RunObserver runObserver;
    private final ExecutionRunService executionRunService;
    private final UiTestAgentConfig uiTestAgentConfig;

    public KnowledgeBasedExecutionOrchestrator(ProcedureResolver procedureResolver,
                                               ProcedureOutline procedureOutline,
                                               AtomicStepLoop atomicStepLoop,
                                               KnowledgeService knowledgeService,
                                               StepExecutionOrchestrator stepExecutionOrchestrator,
                                               ProcedureUsageByTestCaseTrackingService procedureUsageByTestCaseTrackingService,
                                               AsyncExecutionPersistenceService asyncExecutionPersistenceService,
                                               OperatorPrompts operatorPrompts,
                                               RunObserver runObserver,
                                               ExecutionRunService executionRunService,
                                               UiTestAgentConfig uiTestAgentConfig) {
        this.procedureResolver = procedureResolver;
        this.procedureOutline = procedureOutline;
        this.atomicStepLoop = atomicStepLoop;
        this.knowledgeService = knowledgeService;
        this.stepExecutionOrchestrator = stepExecutionOrchestrator;
        this.procedureUsageByTestCaseTrackingService = procedureUsageByTestCaseTrackingService;
        this.asyncExecutionPersistenceService = asyncExecutionPersistenceService;
        this.operatorPrompts = operatorPrompts;
        this.runObserver = runObserver;
        this.executionRunService = executionRunService;
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    public void executeBasedOnKnowledge(TestExecutionContext context,
                                        TestCase testCase,
                                        int startingStepIndex,
                                        ExecutionStateTracker stateTracker) {
        try (var prefetchCoordinator = atomicStepLoop.newPrefetchCoordinator()) {
            asyncExecutionPersistenceService.bindTestCase(testCase.name());
            var queue = ExecutionQueue.fromTestCase(testCase, startingStepIndex);
            LOG.info("Created preconditions and test steps executions queue with {} item(s)", queue.remainingCount());
            procedureResolver.seedEffectsOfSkippedItems(testCase, startingStepIndex, stateTracker);
            var run = new Run(testCase, context, stateTracker, new ArrayList<>(), queue, prefetchCoordinator);
            procedureResolver.detectAndWarnOrderingConflicts(testCase);
            try {
                while (queue.hasNext()) {
                    ExecutionItem item = queue.next();
                    LOG.info("Processing execution item: {} (remaining in queue: {})", item.getClass().getSimpleName(),
                            queue.remainingCount());
                    if (executeItem(item, run) instanceof ExecutionFlow.Stop) {
                        return;
                    }
                }
                try {
                    procedureUsageByTestCaseTrackingService.cleanupStaleUsesProcedure(testCase.name(), run.usedProcedureIds());
                } catch (Exception e) {
                    LOG.error("Failed to clean up stale USES_PROCEDURE edges for test case '{}'", testCase.name(), e);
                }
            } catch (DatabaseConnectionException e) {
                LOG.error("DB connection error during execution of test case '{}'", testCase.name(), e);
                if (!uiTestAgentConfig.isFullyUnattended()) {
                    operatorPrompts.showMessage("Database Connection Error",
                            "Lost connection to the knowledge graph DB: " + e.getMessage(), null, ERROR);
                }
                throw e;
            } finally {
                // Every exit path, including an early stop, must leave no usage write in flight when the driver closes.
                asyncExecutionPersistenceService.awaitPendingUsageWrites();
            }
        }
    }

    private ExecutionFlow executeItem(ExecutionItem item, Run run) {
        var context = run.context();
        notifyItemStarted(context, item);
        startStep(context, item);
        long itemStartNanos = System.nanoTime();
        int resultsBeforeItem = resultCount(context, item);
        var match = run.prefetchCoordinator().takeMatchResultIfValid(item)
                .or(() -> procedureResolver.findBestMatch(item, run.stateTracker()));
        var lookup = match.map(m -> procedureResolver.lookup(m, run.stateTracker()))
                .orElseGet(() -> new ProcedureLookup.NeedsUserResolution(null, List.of()));
        var resolved = switch (lookup) {
            case ProcedureLookup.DirectMatch(var procedure, var hasLowStability) -> {
                LOG.info("Direct high-confidence match found for '{}'", item.getDescription());
                var flow = processFoundProcedure(procedure, hasLowStability, item, run);
                yield new ItemResolution(flow, Source.KNOWLEDGE, procedure.id());
            }
            case ProcedureLookup.NeedsUserResolution res -> {
                boolean isUnattended = uiTestAgentConfig.isFullyUnattended();
                var reason = buildSelectionReason(item.getDescription(), res, item instanceof PreconditionItem, !isUnattended);
                if (isUnattended) {
                    var flow = recordUnattendedSelectionFailure(item, res.match(), reason, run);
                    yield new ItemResolution(flow, Source.UNRESOLVED, null);
                }
                LOG.info("No direct match for '{}' — prompting user. Reason: {}", item.getDescription(), reason);
                var userDecision = procedureResolver.resolveWithUserInput(item, res.match(), reason, run.stateTracker(),
                        run.testCase());
                yield processUserFeedback(userDecision, item, run);
            }
        };
        recordResolution(item, resolved, match.orElse(null), context, resultsBeforeItem, itemStartNanos);
        return resolved.flow();
    }

    /**
     * Streams the item that is about to be executed so observers (e.g. a live dashboard) can show the current activity
     * before the corresponding result is produced.
     */
    private static void notifyItemStarted(TestExecutionContext context, ExecutionItem item) {
        var eventEmitter = context.getEventEmitter();
        switch (item) {
            case TestStepItem(TestStep testStep) -> eventEmitter.emitStepStarted(testStep);
            case PreconditionItem _ -> eventEmitter.emitPreconditionStarted(item.getDescription());
        }
    }

    private static void startStep(TestExecutionContext context, ExecutionItem item) {
        var type = switch (item) {
            case TestStepItem _ -> TEST_STEP;
            case PreconditionItem _ -> PRECONDITION;
        };
        context.startStep(type, item.getDescription(), item.getTestData());
    }

    private ExecutionFlow processFoundProcedure(Procedure procedure, boolean hasLowStability, ExecutionItem item, Run run) {
        var context = run.context();
        var stateTracker = run.stateTracker();
        stateTracker.addRecentParent(procedure.id());
        LOG.info("Found matching procedure '{}' ({}) for '{}'", procedure.description(), procedure.id(), item.getDescription());
        if (hasLowStability && !uiTestAgentConfig.isFullyUnattended()) {
            operatorPrompts.showMessage("Unstable Procedure Warning",
                    "Procedure '%s' has a low element-location stability score. It may be unreliable. Consider reviewing and updating it."
                            .formatted(procedure.description()), null, WARNING);
        }
        // A whole-step rerun stays in this loop instead of re-entering the queue: the failed attempt is rolled back and the
        // (possibly replaced) root procedure is refetched and re-executed from its first atomic step.
        var rootProcedure = procedure;
        while (true) {
            var stateBeforeAttempt = stateTracker.checkpoint();
            List<Procedure> atomicSteps;
            try {
                atomicSteps = procedureOutline.atomicStepsOf(rootProcedure);
            } catch (IllegalStateException e) {
                var errorMessage = e.getMessage();
                LOG.error("Decomposition failure for procedure '{}' ({}): {}", rootProcedure.description(), rootProcedure.id(), errorMessage);
                if (uiTestAgentConfig.isFullyUnattended()) {
                    throw e;
                }
                var outcome = stepExecutionOrchestrator.handleDecompositionFailureInSupervisedMode(
                        errorMessage, rootProcedure, item, run.testCase());
                switch (outcome) {
                    case UserDecisionOutcome.TerminateExecution _ -> {
                        recordFailure(context, item, item.getDescription(), errorMessage);
                        return new ExecutionFlow.Stop();
                    }
                    case UserDecisionOutcome.RerunTestStep(var replacementProcedureId) -> {
                        var rerunRoot = prepareTestStepRerun(replacementProcedureId, rootProcedure.id(), item, run, stateBeforeAttempt);
                        if (rerunRoot == null) {
                            return new ExecutionFlow.Stop();
                        }
                        rootProcedure = rerunRoot;
                    }
                    // Never returned for decomposition failures — skipping the item is the safe mapping
                    case UserDecisionOutcome.ContinueNextStep _, UserDecisionOutcome.RerunAtomicProcedure _ -> {
                        return new ExecutionFlow.Continue();
                    }
                }
                continue;
            }
            runObserver.itemOutlined(item.getTestData(), procedureOutline.outlineOf(rootProcedure));
            showTestDataOverrideWarningIfNeeded(item, item.getTestData(), atomicSteps);
            var testStepResults = new ArrayList<TestStepResult>();
            var preconditionResults = new ArrayList<PreconditionResult>();
            // Recorded before execution so that a failing procedure stays linked to the test cases it breaks
            markProcedureAsUsed(run, rootProcedure.id());
            var attempt = new Attempt(item, run.testCase(), context, stateTracker, rootProcedure, atomicSteps, run.prefetchCoordinator(),
                    run.queue());
            var loopOutcome = atomicStepLoop.execute(attempt, testStepResults, preconditionResults);
            if (loopOutcome instanceof Outcome.RerunTestStep rerun) {
                // The rerun marks its root again, and a root the operator replaced must not survive the cleanup of a passing run
                run.usedProcedureIds().remove(rootProcedure.id());
                var rerunRoot = prepareTestStepRerun(rerun.replacementProcedureId(), rootProcedure.id(), item, run, stateBeforeAttempt);
                if (rerunRoot == null) {
                    return new ExecutionFlow.Stop();
                }
                rootProcedure = rerunRoot;
                continue; // fresh result lists on the next iteration discard this attempt's results
            }
            return recordItemResult(item, context, testStepResults, preconditionResults, loopOutcome instanceof Outcome.Terminate);
        }
    }

    private static ExecutionFlow recordItemResult(ExecutionItem item, TestExecutionContext context, List<TestStepResult> testStepResults,
                                                  List<PreconditionResult> preconditionResults, boolean terminated) {
        boolean succeeded;
        if (item instanceof TestStepItem(TestStep testStep)) {
            TestStepResult mergedResult = mergeAtomicResults(testStep, testStepResults);
            context.addStepResult(mergedResult);
            succeeded = mergedResult.executionStatus() == SUCCESS;
        } else {
            PreconditionResult mergedResult = mergePreconditionResults(item.getDescription(), preconditionResults);
            context.addPreconditionResult(mergedResult);
            succeeded = mergedResult.success();
        }
        return terminated || !succeeded ? new ExecutionFlow.Stop() : new ExecutionFlow.Continue();
    }

    /**
     * Prepares a whole-test-step rerun by rolling back the failed attempt and refetching the procedure to rerun (the dialog's
     * replacement if any, else the current root), returning {@code null} with the failure recorded when it no longer exists.
     */
    @Nullable
    private Procedure prepareTestStepRerun(@Nullable UUID replacementProcedureId, UUID currentRootId, ExecutionItem item, Run run,
                                           Checkpoint stateBeforeAttempt) {
        run.prefetchCoordinator().invalidate("test step rerun");
        run.stateTracker().restore(stateBeforeAttempt);
        UUID idToRerun = replacementProcedureId != null ? replacementProcedureId : currentRootId;
        var refetched = knowledgeService.findById(idToRerun);
        if (refetched.isEmpty()) {
            var errorMessage = "Procedure '%s' to be rerun no longer exists in the knowledge DB".formatted(idToRerun);
            LOG.error(errorMessage);
            if (!uiTestAgentConfig.isFullyUnattended()) {
                operatorPrompts.showMessage("Procedure Not Found", errorMessage, null, ERROR);
            }
            recordFailure(run.context(), item, item.getDescription(), errorMessage);
            return null;
        }
        LOG.info("Rerunning the whole test step with procedure '{}' ({})", refetched.get().description(), idToRerun);
        return refetched.get();
    }

    private ItemResolution processUserFeedback(UserFeedback resolution, ExecutionItem item, Run run) {
        return switch (resolution) {
            case UserFeedback.ManualTermination(var reason) -> {
                LOG.warn("Execution was interrupted by user for item '{}': {}", item.getDescription(), reason);
                recordFailure(run.context(), item, item.getDescription(), reason);
                yield new ItemResolution(new ExecutionFlow.Stop(), Source.UNRESOLVED, null);
            }
            case UserFeedback.Found(var procedure, var source) -> {
                var flow = processFoundProcedure(procedure, false, item, run);
                yield new ItemResolution(flow, source, procedure.id());
            }
        };
    }

    /** Records how the item was resolved and how it ended, and shows it on the panel. */
    private void recordResolution(ExecutionItem item, ItemResolution resolved, @Nullable KnowledgeService.MatchResult match,
                                  TestExecutionContext context, int resultsBeforeItem, long itemStartNanos) {
        var outcome = itemOutcome(context, item, resultsBeforeItem);
        long durationMs = Duration.ofNanos(System.nanoTime() - itemStartNanos).toMillis();
        var resolution = executionRunService.recordResolution(item, resolved.source(), match, resolved.chosenProcedureId(), outcome,
                durationMs);
        runObserver.stepResolved(resolution);
    }

    private static int resultCount(TestExecutionContext context, ExecutionItem item) {
        return switch (item) {
            case TestStepItem _ -> context.getTestStepExecutionHistory().size();
            case PreconditionItem _ -> context.getPreconditionExecutionHistory().size();
        };
    }

    // An item that added no result to its history, e.g. after a skipped decomposition failure, was not executed
    private static StepResolution.Outcome itemOutcome(TestExecutionContext context, ExecutionItem item, int resultsBeforeItem) {
        if (resultCount(context, item) == resultsBeforeItem) {
            return StepResolution.Outcome.NOT_EXECUTED;
        }
        boolean succeeded = switch (item) {
            case TestStepItem _ -> context.getTestStepExecutionHistory().getLast().executionStatus() == SUCCESS;
            case PreconditionItem _ -> context.getPreconditionExecutionHistory().getLast().success();
        };
        return succeeded ? StepResolution.Outcome.SUCCEEDED : StepResolution.Outcome.FAILED;
    }

    private void showTestDataOverrideWarningIfNeeded(ExecutionItem item, List<String> itemTestData, List<Procedure> atomicSteps) {
        boolean hasTestStepData = itemTestData != null && !itemTestData.isEmpty() &&
                itemTestData.stream().anyMatch(CommonUtils::isNotBlank);
        if (!hasTestStepData || uiTestAgentConfig.isFullyUnattended() || !(item instanceof TestStepItem)) {
            return;
        }
        List<String> affectedProcedures = atomicSteps.stream()
                .filter(s -> s.testData() != null && !s.testData().isEmpty() &&
                        s.testData().stream().anyMatch(CommonUtils::isNotBlank))
                .map(Procedure::description)
                .toList();
        if (!affectedProcedures.isEmpty()) {
            String procList = String.join("\n- ", affectedProcedures);
            String message = "This Test Step contains test data. The saved data for the following atomic procedures will " +
                    "be discarded:\n" + procList;
            operatorPrompts.showMessage("Data Override Warning", message, null, WARNING);
        }
    }

    /**
     * Ends the run on an item without an executable procedure, recording it as an error and the matched procedure, if any, as failing
     * and used by the test case so that the health checks and the blast radius see it.
     */
    private ExecutionFlow recordUnattendedSelectionFailure(ExecutionItem item, @Nullable KnowledgeService.MatchResult match, String reason,
                                                           Run run) {
        LOG.error("No executable procedure for '{}' in unattended mode: {}", item.getDescription(), reason);
        if (match != null) {
            var procedureId = match.procedure().id();
            asyncExecutionPersistenceService.recordAnomaly(Kind.STEP_FAILED, procedureId, reason);
            markProcedureAsUsed(run, procedureId);
        }
        recordUnsuccessfulResult(run.context(), item, item.getDescription(), reason, TestStepResultStatus.ERROR);
        return new ExecutionFlow.Stop();
    }

    private void markProcedureAsUsed(Run run, UUID procedureId) {
        run.usedProcedureIds().add(procedureId);
        asyncExecutionPersistenceService.mergeUsesProcedure(run.testCase().name(), procedureId);
    }

    private static void recordFailure(TestExecutionContext context, ExecutionItem item, String itemDescription, String errorMessage) {
        recordUnsuccessfulResult(context, item, itemDescription, errorMessage, FAILURE);
    }

    private static void recordUnsuccessfulResult(TestExecutionContext context, ExecutionItem item, String itemDescription,
                                                 String errorMessage, TestStepResultStatus stepStatus) {
        switch (item) {
            case PreconditionItem _ -> context.addPreconditionResult(failedPreconditionResult(itemDescription, errorMessage));
            case TestStepItem(TestStep testStep) -> context.addStepResult(unsuccessfulStepResult(testStep, stepStatus, errorMessage));
        }
    }

    /** The state of one test case run that every item of its queue shares. */
    private record Run(TestCase testCase, TestExecutionContext context, ExecutionStateTracker stateTracker, List<UUID> usedProcedureIds,
                       ExecutionQueue queue, NextAtomicPrefetchCoordinator prefetchCoordinator) {
    }

    /** How an item was resolved to a procedure, if it was, and whether the run goes on after it. */
    private record ItemResolution(ExecutionFlow flow, Source source, @Nullable UUID chosenProcedureId) {
    }

    private sealed interface ExecutionFlow {
        record Continue() implements ExecutionFlow {
        }

        record Stop() implements ExecutionFlow {
        }
    }
}
