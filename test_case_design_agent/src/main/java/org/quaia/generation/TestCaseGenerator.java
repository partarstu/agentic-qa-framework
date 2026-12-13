// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.generation;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.AcceptanceCriteriaAgent;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriteria;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.TestCaseCreationAgent;
import org.quaia.agents.TestCaseCreationAgent.GeneratedTestCases;
import org.quaia.agents.TestCaseFixerAgent;
import org.quaia.agents.TestStepsAgent;
import org.quaia.agents.TestStepsAgent.TestStepSequences;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.JsonMappers;
import org.quaia.core.utils.TaskContext;
import org.quaia.design.DesignSession;
import org.quaia.generation.DraftRefinement.Refined;
import org.quaia.generation.DraftRefinement.Refiner;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.DesignedTestCase.TestCaseText;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingSeverity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.clients.jira.JiraRestClient.IssueMaterial.labelledAttachments;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.DELETED;
import static org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind.MERGED;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.SUBSECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.issueContent;
import static org.quaia.core.utils.MarkdownSections.parentSection;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.MODIFY;
import static org.quaia.generation.StoryContext.withParts;

/** Generates the test cases of a design and fixes them according to the blocking findings of their review. */
public final class TestCaseGenerator {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseGenerator.class);
    static final String NOTHING_TO_FIX = "No finding blocks the test cases, so there is nothing to fix.";
    static final String NO_TESTABLE_CRITERIA = "The user story %s has no testable criteria: it states no acceptance criteria and none "
            + "can be derived from its content and attachments";
    private static final String NONE = "none";
    private static final Pattern PACKED_STEP = Pattern.compile("(?i)^\\s*action:|\\bexpected:");

    private final GenerationAgents agents;
    private final StoryContext storyContext;
    private final @Nullable Refiner refiner;
    private final FindingSeverity fixMinSeverity;
    private final BudgetManager budgetManager;

    private record Deletions(List<String> deleted, List<ReviewFinding> notApplied) {
    }

    /** @param refiner the rework of new and changed test cases, or {@code null} when there is none */
    public TestCaseGenerator(@NotNull GenerationAgents agents, @NotNull StoryContext storyContext, @Nullable Refiner refiner,
                             @NotNull FindingSeverity fixMinSeverity, @NotNull BudgetManager budgetManager) {
        this.agents = agents;
        this.storyContext = storyContext;
        this.refiner = refiner;
        this.fixMinSeverity = fixMinSeverity;
        this.budgetManager = budgetManager;
    }

    /** Generates the test cases of the session's story as drafts of the design and returns a summary of their coverage. */
    public @NotNull String generate(@NotNull DesignSession session) {
        storyContext.readStory(session);
        var extracted = extractAcceptanceCriteria(session);
        if (extracted.items().isEmpty()) {
            throw new IllegalStateException(NO_TESTABLE_CRITERIA.formatted(session.storyKey()));
        }
        session.setAcceptanceCriteria(extracted.items());
        session.setCriteriaDerived(extracted.derived());
        var context = storyContext.parts(session);
        var generated = createTestCases(context, generateTestSteps(context));
        var rebuilt = refine(session, context, generated, Set.of());
        var draftIds = addDrafts(session, rebuilt.testCases());
        rebuilt.notes().forEach((index, note) -> session.setRefinementNote(draftIds.get(index), note));
        var covered = rebuilt.testCases().stream().flatMap(testCase -> testCase.acceptanceCriteriaIds().stream()).collect(toSet());
        var uncovered = session.acceptanceCriteria().stream().map(AcceptanceCriterion::id).filter(id -> !covered.contains(id)).toList();
        var generatedSummary = IntStream.range(0, draftIds.size())
                .mapToObj(index -> "%s (%s)".formatted(draftIds.get(index),
                        String.join(", ", rebuilt.testCases().get(index).acceptanceCriteriaIds())))
                .toList();
        return "Extracted %d acceptance criteria; generated test cases: %s; acceptance criteria without a test case: %s.%s".formatted(
                session.acceptanceCriteria().size(), listOrNone(generatedSummary), listOrNone(uncovered),
                failureNote(rebuilt, draftIds));
    }

    /**
     * Modifies, deletes, restores and adds test cases of the design according to the blocking findings; the session takes the changes
     * only when every part of the fix succeeded, so a repeated fix plans the same changes. A deletion within the set that would delete
     * the last test case, or a duplicate together with the test case that covers it, is not applied, and its finding stays open.
     */
    public @NotNull String fix(@NotNull DesignSession session) {
        var blocking = session.blockingFindings(fixMinSeverity);
        if (blocking.isEmpty()) {
            return NOTHING_TO_FIX;
        }
        var gaps = blocking.stream().filter(finding -> finding.action() == ADD_TEST_CASE).toList();
        var planned = session.copy();
        // Restored before anything is deleted, so a gap never undoes a deletion of the same review.
        var restored = planned.restoreNamedBy(gaps);
        var deletions = deleteTestCases(planned, blocking);
        var missing = gaps.stream().filter(gap -> gap.relatedTestCaseIds().stream().noneMatch(restored::contains)).toList();
        var findingsByOwner = findingsByOwner(planned, blocking);
        LOG.info("Fixing {} test case(s), adding {}, deleting {} and restoring {}.", findingsByOwner.size(), missing.size(),
                deletions.deleted().size(), restored.size());
        var context = storyContext.parts(planned);
        var fixesAndAdditions = TaskContext.capture(budgetManager).runForEachFailingFast(List.<Supplier<List<DesignedTestCase>>>of(
                () -> runFixers(planned, context, findingsByOwner),
                () -> generateMissing(planned, context, missing)), Supplier::get);
        var fixes = fixesAndAdditions.getFirst();
        var owners = List.copyOf(findingsByOwner.keySet());
        var rebuilt = refine(planned, context, Stream.concat(fixes.stream(), fixesAndAdditions.getLast().stream()).toList(),
                unchangedFixes(planned, owners, fixes));

        session.restoreNamedBy(gaps);
        deleteTestCases(session, blocking);
        for (int index = 0; index < owners.size(); index++) {
            session.replaceFixed(owners.get(index), rebuilt.testCases().get(index));
        }
        var added = addDrafts(session, rebuilt.testCases().subList(fixes.size(), rebuilt.testCases().size()));
        var changedIds = Stream.concat(owners.stream(), added.stream()).toList();
        rebuilt.notes().forEach((index, note) -> session.setRefinementNote(changedIds.get(index), note));
        session.dropBlockingFindings(fixMinSeverity);
        for (var finding : deletions.notApplied()) {
            LOG.warn("The deletion of test case {} of {} is not applied, because it would delete the last test case or a duplicate "
                    + "together with the test case that covers it; its finding stays open: {}", finding.ownerTestCaseId(),
                    session.storyKey(), finding.description());
            session.keepOpen(finding);
        }
        return "Modified test cases: %s; added: %s; deleted: %s; restored: %s.%s%s".formatted(listOrNone(owners), listOrNone(added),
                listOrNone(deletions.deleted().stream().sorted().toList()), listOrNone(restored), notAppliedNote(deletions.notApplied()),
                failureNote(rebuilt, changedIds));
    }

    private static Set<Integer> unchangedFixes(DesignSession planned, List<String> owners, List<DesignedTestCase> fixes) {
        return IntStream.range(0, owners.size())
                .filter(index -> planned.refinementNote(owners.get(index))
                        .filter(note -> note.keptAfterFix(fixes.get(index), planned.testCases().get(owners.get(index))))
                        .isPresent())
                .boxed()
                .collect(toSet());
    }

    private Refined refine(DesignSession session, List<Content> context, List<DesignedTestCase> testCases, Set<Integer> kept) {
        if (refiner == null || testCases.isEmpty()) {
            return new Refined(testCases, Map.of());
        }
        return refiner.refine(session, context, testCases, kept);
    }

    private String failureNote(Refined refined, List<String> testCaseIds) {
        var failed = refined.notes().entrySet().stream()
                .filter(note -> note.getValue().failed())
                .map(note -> testCaseIds.get(note.getKey()))
                .toList();
        return failed.isEmpty() ? "" : requireNonNull(refiner).failureNote(failed);
    }

    private AcceptanceCriteria extractAcceptanceCriteria(DesignSession session) {
        var attachments = storyContext.attachments(session);
        var message = new ArrayList<Content>();
        message.add(TextContent.from(issueContent(session.storyContent())));
        message.addAll(labelledAttachments(attachments));
        LOG.info("Starting AC extraction with {} attachments", attachments.size());
        var agent = agents.acceptanceCriteria();
        var criteria = agent.executeAndGetResult(() -> agent.extract(message)).resultOrThrow("No acceptance criteria were extracted");
        LOG.info("Extracted {} ACs, derived: {}", criteria.items().size(), criteria.derived());
        return criteria;
    }

    private TestStepSequences generateTestSteps(List<Content> context) {
        LOG.info("Generating Steps for all ACs");
        var agent = agents.testSteps();
        var sequences = agent.executeAndGetResult(() -> agent.generate(context)).resultOrThrow("No test steps were generated");
        LOG.info("Generated {} test step sequences with total of {} steps.", sequences.sequences().size(),
                sequences.sequences().stream().mapToInt(sequence -> sequence.steps().size()).sum());
        return sequences;
    }

    private List<DesignedTestCase> createTestCases(List<Content> context, TestStepSequences sequences) {
        LOG.info("Generating Test Cases for all step sequences");
        var message = withParts(context, section(SECTION_LEVEL, "Test step sequences", JsonMappers.toJson(sequences.sequences())));
        var agent = agents.testCaseCreation();
        var testCases = agent.executeAndGetResult(() -> agent.create(message)).resultOrThrow("No test cases were created").testCases();
        LOG.info("Generated {} test cases.", testCases.size());
        return testCases;
    }

    private List<DesignedTestCase> runFixers(DesignSession planned, List<Content> context,
                                             SequencedMap<String, List<ReviewFinding>> findingsByOwner) {
        var agent = agents.testCaseFixer();
        // Every fix touches a single test case, so the fixer runs are independent of each other.
        return TaskContext.capture(budgetManager).runFirstThenForEach(List.copyOf(findingsByOwner.entrySet()), ownerFindings -> {
            var message = withParts(context, fixRequest(planned, ownerFindings.getKey(), ownerFindings.getValue()));
            return agent.executeAndGetResult(() -> agent.fix(message)).resultOrThrow("No fixed test case was returned");
        });
    }

    private List<DesignedTestCase> generateMissing(DesignSession planned, List<Content> context, List<ReviewFinding> gaps) {
        if (gaps.isEmpty()) {
            return List.of();
        }
        var existing = planned.testCases().entrySet().stream()
                .map(testCase -> TestCaseText.section(SUBSECTION_LEVEL, "ID %s".formatted(testCase.getKey()), testCase.getValue()))
                .toArray(String[]::new);
        var request = withParts(context, section(SECTION_LEVEL, "Findings which describe missing test cases", JsonMappers.toJson(gaps)),
                parentSection(SECTION_LEVEL, "Existing test cases (context only)", existing));
        return createTestCases(request, generateTestSteps(request));
    }

    private static List<String> addDrafts(DesignSession session, List<DesignedTestCase> testCases) {
        var draftIds = new ArrayList<String>(testCases.size());
        for (var testCase : testCases) {
            draftIds.add(session.addDraft(testCase));
        }
        return List.copyOf(draftIds);
    }

    // The deletions for existing coverage come first, since they are always applied, and the others may then not empty the set.
    private static Deletions deleteTestCases(DesignSession session, List<ReviewFinding> blocking) {
        var deletionsInOrder = blocking.stream()
                .filter(finding -> finding.action() == DELETE_TEST_CASE && session.testCases().containsKey(finding.ownerTestCaseId()))
                .sorted(comparing((ReviewFinding finding) -> !session.isDeletionForExistingCoverage(finding)))
                .toList();
        var deleted = new ArrayList<String>();
        var notApplied = new ArrayList<ReviewFinding>();
        for (var finding : deletionsInOrder) {
            var testCaseId = requireNonNull(finding.ownerTestCaseId());
            if (!session.testCases().containsKey(testCaseId)) {
                continue;
            }
            if (!session.isDeletionForExistingCoverage(finding) && wouldLoseCoverage(session, finding)) {
                if (!notApplied.contains(finding)) {
                    notApplied.add(finding);
                }
                continue;
            }
            var change = isMergedAway(testCaseId, blocking) ? MERGED : DELETED;
            session.delete(testCaseId, finding, change);
            deleted.add(testCaseId);
        }
        // A test case that another finding deleted after all has no open deletion left.
        var stillOpen = notApplied.stream().filter(finding -> session.testCases().containsKey(finding.ownerTestCaseId())).toList();
        return new Deletions(List.copyOf(deleted), stillOpen);
    }

    // Deleting the last test case, a test case whose cover is deleted or the cover of a deleted test case loses what they cover; the
    // deleted test cases of every earlier fix count, since a deletion kept open comes back in the next fix.
    private static boolean wouldLoseCoverage(DesignSession session, ReviewFinding deletion) {
        var deleted = session.deletedTestCases();
        return session.testCases().size() == 1
                || deletion.relatedTestCaseIds().stream().anyMatch(deleted::containsKey)
                || deleted.values().stream().anyMatch(gone -> gone.deletedBy().relatedTestCaseIds().contains(deletion.ownerTestCaseId()));
    }

    // The review merges a test case by deleting it and having the test case that stays take it over.
    private static boolean isMergedAway(String testCaseId, List<ReviewFinding> blocking) {
        return blocking.stream().anyMatch(finding -> finding.action() == MODIFY && !testCaseId.equals(finding.ownerTestCaseId())
                && finding.relatedTestCaseIds().contains(testCaseId));
    }

    // A deletion that was not applied stays an open finding, which no fixer resolves.
    private static SequencedMap<String, List<ReviewFinding>> findingsByOwner(DesignSession session, List<ReviewFinding> blocking) {
        return blocking.stream()
                .filter(finding -> finding.action() != ADD_TEST_CASE && finding.action() != DELETE_TEST_CASE
                        && session.testCases().containsKey(finding.ownerTestCaseId()))
                .collect(groupingBy(ReviewFinding::ownerTestCaseId, LinkedHashMap::new, toList()));
    }

    private static List<String> fixRequest(DesignSession session, String testCaseId, List<ReviewFinding> findings) {
        var request = new ArrayList<String>();
        var testCase = JsonMappers.toJson(session.testCases().get(testCaseId));
        request.add(section(SECTION_LEVEL, "Test case to fix (ID %s)".formatted(testCaseId), testCase));
        request.add(section(SECTION_LEVEL, "Findings to resolve", JsonMappers.toJson(findings)));
        var related = parentSection(SECTION_LEVEL, "Related test cases of the findings (context only)",
                relatedTestCases(session, testCaseId, findings));
        if (!related.isEmpty()) {
            request.add(related);
        }
        return request;
    }

    // A deleted related test case is marked, so that the fixer can merge it into the test case it fixes.
    private static String[] relatedTestCases(DesignSession session, String testCaseId, List<ReviewFinding> findings) {
        return findings.stream()
                .flatMap(finding -> finding.relatedTestCaseIds().stream())
                .distinct()
                .flatMap(relatedId -> relatedSection(session, testCaseId, relatedId).stream())
                .toArray(String[]::new);
    }

    private static Optional<String> relatedSection(DesignSession session, String testCaseId, String relatedId) {
        var existing = session.testCases().get(relatedId);
        if (existing != null && !relatedId.equals(testCaseId)) {
            return Optional.of(TestCaseText.section(SUBSECTION_LEVEL, "ID %s".formatted(relatedId), existing));
        }
        return Optional.ofNullable(session.deletedTestCases().get(relatedId))
                .map(deleted -> TestCaseText.section(SUBSECTION_LEVEL, "ID %s (deleted)".formatted(relatedId), deleted.testCase()));
    }

    private static String listOrNone(List<String> items) {
        return items.isEmpty() ? NONE : String.join(", ", items);
    }

    private static String notAppliedNote(List<ReviewFinding> notApplied) {
        if (notApplied.isEmpty()) {
            return "";
        }
        var testCaseIds = notApplied.stream().map(ReviewFinding::ownerTestCaseId).toList();
        return " Not deleted, so that the set keeps its coverage: %s.".formatted(String.join(", ", testCaseIds));
    }

    /** The sub-agents that generate and fix the test cases of one design. */
    public record GenerationAgents(@NotNull AcceptanceCriteriaAgent acceptanceCriteria, @NotNull TestStepsAgent testSteps,
                                   @NotNull TestCaseCreationAgent testCaseCreation, @NotNull TestCaseFixerAgent testCaseFixer) {
    }

    /**
     * The errors of a step without expected results, or whose action holds the whole one-line view of a step ("Action: …; Data: …;
     * Expected: …") that a model may copy from what it was shown.
     */
    public static @NotNull List<String> incompleteStepErrors(String stepName, String actionField, @Nullable String action,
                                                     @Nullable String expectedResults) {
        var errors = new ArrayList<String>();
        if (expectedResults == null || expectedResults.isBlank()) {
            errors.add("%s has no expected result.".formatted(stepName));
        }
        if (action != null && PACKED_STEP.matcher(action).find()) {
            errors.add("%s has its whole step in its %s.".formatted(stepName, actionField));
        }
        return errors;
    }

    /** Ends a run with its test cases after checking that they trace only to acceptance criteria of the design's story. */
    public abstract static sealed class KnownCriteriaResultTool {
        private final DesignSession session;

        private KnownCriteriaResultTool(DesignSession session) {
            this.session = session;
        }

        void requireKnownCriteria(@NotNull List<DesignedTestCase> testCases) {
            var criterionIds = testCases.stream().flatMap(testCase -> testCase.acceptanceCriteriaIds().stream()).toList();
            session.unknownCriteriaError(criterionIds).ifPresent(error -> {
                throw retryable(error);
            });
        }

        // The review merges, deletes and adds test cases later, so the rule binds only the generation before the first review.
        void requireOneTestCasePerCriterion(@NotNull List<DesignedTestCase> testCases) {
            if (session.iteration() > 0) {
                return;
            }
            var errors = new ArrayList<String>();
            for (var testCase : testCases) {
                if (testCase.acceptanceCriteriaIds().size() != 1) {
                    errors.add("The test case '%s' verifies %s, but must verify exactly one acceptance criterion."
                            .formatted(testCase.name(), testCase.acceptanceCriteriaIds()));
                }
            }
            var testCasesByCriterion = testCases.stream().flatMap(testCase -> testCase.acceptanceCriteriaIds().stream())
                    .collect(groupingBy(Function.identity(), counting()));
            var criterionIds = session.acceptanceCriteria().stream().map(AcceptanceCriterion::id).toList();
            var uncovered = criterionIds.stream().filter(not(testCasesByCriterion::containsKey)).toList();
            var repeated = criterionIds.stream().filter(id -> testCasesByCriterion.getOrDefault(id, 0L) > 1).toList();
            if (!uncovered.isEmpty()) {
                errors.add("The acceptance criteria %s have no test case.".formatted(uncovered));
            }
            if (!repeated.isEmpty()) {
                errors.add("The acceptance criteria %s have more than one test case.".formatted(repeated));
            }
            if (!errors.isEmpty()) {
                throw retryable("Every acceptance criterion needs exactly one test case. %s".formatted(String.join(" ", errors)));
            }
        }

        static void requireCompleteSteps(@NotNull List<DesignedTestCase> testCases) {
            var errors = new ArrayList<String>();
            for (var testCase : testCases) {
                for (int index = 0; index < testCase.steps().size(); index++) {
                    var step = testCase.steps().get(index);
                    errors.addAll(incompleteStepErrors("Step %d of the test case '%s'".formatted(index + 1, testCase.name()),
                            "description", step.stepDescription(), step.expectedResults()));
                }
            }
            if (!errors.isEmpty()) {
                throw retryable("Every test step needs its action alone in its description, its test data in its test data and at least one "
                        + "expected result in its expected results. %s".formatted(String.join(" ", errors)));
            }
        }

        /** The error that sends the model back to return the result it left out. */
        public static @NotNull ToolExecutionException missingResult(@NotNull String result) {
            return retryable("The %s are missing; return them.".formatted(result));
        }

        /** The result tool of the creation of test cases. */
        public static final class Creation extends KnownCriteriaResultTool {
            public Creation(@NotNull DesignSession session) {
                super(session);
            }

            @Tool(value = "Ends the run and returns the generated test cases.", returnBehavior = IMMEDIATE_IF_LAST)
            public GeneratedTestCases returnGeneratedTestCases(@P("The generated test cases") @Nullable GeneratedTestCases result) {
                if (result == null) {
                    throw missingResult("generated test cases");
                }
                requireKnownCriteria(result.testCases());
                requireOneTestCasePerCriterion(result.testCases());
                requireCompleteSteps(result.testCases());
                return result;
            }
        }

        /** The result tool of the fix of one test case. */
        public static final class Fix extends KnownCriteriaResultTool {
            public Fix(@NotNull DesignSession session) {
                super(session);
            }

            @Tool(value = "Ends the run and returns the complete fixed test case.", returnBehavior = IMMEDIATE_IF_LAST)
            public DesignedTestCase returnFixedTestCase(@P("The complete fixed test case") @Nullable DesignedTestCase testCase) {
                if (testCase == null) {
                    throw missingResult("contents of the fixed test case");
                }
                requireKnownCriteria(List.of(testCase));
                requireCompleteSteps(List.of(testCase));
                return testCase;
            }
        }
    }
}
