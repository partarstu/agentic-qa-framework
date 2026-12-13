// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.review;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.agents.DuplicateJudgeAgent;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.agents.DuplicateJudgeAgent.TestCaseDuplicateJudgement;
import org.quaia.agents.TestCaseReviewAgent;
import org.quaia.agents.TestCaseReviewAgent.TestCaseReviewFeedback;
import org.quaia.agents.TestSuiteReviewAgent;
import org.quaia.agents.TestSuiteReviewAgent.TestSuiteReview;
import org.quaia.core.dto.IndexedTestCase;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.vector.DuplicateCandidates;
import org.quaia.core.clients.vector.VectorFilter;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.utils.TaskContext;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.RefinementNote;
import org.quaia.design.DesignSession.DeletedTestCase;
import org.quaia.design.DesignSession.DuplicateCheck;
import org.quaia.dto.DesignedTestCase.TestCaseText;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.generation.StoryContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toSet;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.JsonMappers.toJson;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.SUBSECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.headedSection;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.parentSection;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.dto.ReviewFinding.FindingAction.ADD_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;
import static org.quaia.dto.ReviewFinding.FindingAction.REMOVE_DUPLICATE_STEPS;
import static org.quaia.generation.StoryContext.withParts;
import static org.quaia.generation.TestCaseGenerator.KnownCriteriaResultTool.missingResult;

/** Reviews the test cases of a design one by one and as a whole set, and checks them for duplicates among the project's saved ones. */
public final class TestCaseReviewer {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseReviewer.class);
    static final String FULLY_COVERED = "fully covered";
    static final String PARTIALLY_OVERLAPPING = "partially overlapping";
    // A single test case's review never sees the other test cases, so it may only change its own test case.
    private static final Set<FindingAction> WHOLE_SET_ACTIONS = EnumSet.of(ADD_TEST_CASE, REMOVE_DUPLICATE_STEPS, DELETE_TEST_CASE);
    private static final int DETAIL_LEVEL = SUBSECTION_LEVEL + 1;
    private static final String SEARCH_STAGE = "search";
    private static final String JUDGEMENT_STAGE = "judgement";

    private final ReviewAgents agents;
    private final StoryContext storyContext;
    private final VectorSearch vectorSearch;
    private final TestCaseDesignAgentConfig config;
    private final BudgetManager budgetManager;

    private record Probe(String testCaseKey, String text) {
    }

    private record Candidate(String key, String text) {
    }

    public TestCaseReviewer(@NotNull ReviewAgents agents, @NotNull StoryContext storyContext, @NotNull VectorSearch vectorSearch,
                            @NotNull TestCaseDesignAgentConfig config, @NotNull BudgetManager budgetManager) {
        this.agents = agents;
        this.storyContext = storyContext;
        this.vectorSearch = vectorSearch;
        this.config = config;
        this.budgetManager = budgetManager;
    }

    /** Reviews the new, changed and restored test cases, a fixed one against the review of its previous version, which it consumes. */
    public void reviewChanged(@NotNull DesignSession session) {
        var testCaseIds = session.testCases().sequencedKeySet().stream().filter(session.changedTestCaseIds()::contains).toList();
        var context = storyContext.parts(session);
        var messages = new ArrayList<List<Content>>(testCaseIds.size());
        for (var testCaseId : testCaseIds) {
            messages.add(withParts(context, reviewRequest(session, testCaseId)));
        }
        LOG.info("Reviewing {} new or changed test case(s).", testCaseIds.size());
        var agent = agents.testCase();
        // One run per test case keeps the model on a single review target; how the test cases relate is the whole-set review's.
        var reviews = TaskContext.capture(budgetManager).runFirstThenForEach(messages,
                message -> agent.executeAndGetResult(() -> agent.review(message)).resultOrThrow("No review of the test case was returned"));
        for (int index = 0; index < testCaseIds.size(); index++) {
            recordReview(session, testCaseIds.get(index), reviews.get(index));
        }
        session.clearChangedTestCaseIds();
    }

    /**
     * Reviews the whole set of test cases for coverage gaps and duplicate coverage, given the findings of their own reviews and the
     * existing test cases of the project that the duplicate check of this round reported for them.
     */
    public void reviewSet(@NotNull DesignSession session) {
        var testCases = session.testCases().keySet().stream().map(testCaseId -> setReviewSection(session, testCaseId))
                .toArray(String[]::new);
        var request = new ArrayList<String>();
        request.add(testCases.length == 0
                ? section(SECTION_LEVEL, "Test cases", "None: every test case of the design was deleted.")
                : parentSection(SECTION_LEVEL, "Test cases", testCases));
        if (!session.deletedTestCases().isEmpty()) {
            var deleted = session.deletedTestCases().entrySet().stream()
                    .map(testCase -> deletedSection(testCase.getKey(), testCase.getValue()))
                    .toArray(String[]::new);
            request.add(parentSection(SECTION_LEVEL, "Deleted test cases", deleted));
        }
        LOG.info("Reviewing the whole set of {} test case(s).", session.testCases().size());
        var message = withParts(storyContext.parts(session), request);
        var agent = agents.suite();
        var review = agent.executeAndGetResult(() -> agent.review(message)).resultOrThrow("No review of the whole set was returned");
        session.setSuiteFindings(review.findings());
        LOG.info("The whole-set review reported {} finding(s).", review.findings().size());
    }

    private static String deletedSection(String testCaseId, DeletedTestCase deleted) {
        var sections = new ArrayList<String>();
        sections.add(TestCaseText.section(SUBSECTION_LEVEL, "ID %s".formatted(testCaseId), deleted.testCase()));
        sections.add(section(DETAIL_LEVEL, "Finding which deleted it", toJson(deleted.deletedBy())));
        if (deleted.coveredByExisting()) {
            sections.add(section(DETAIL_LEVEL, "Never restored", "An existing test case of the project covers it completely."));
        }
        return joinSections(sections.toArray(String[]::new));
    }

    private static String setReviewSection(DesignSession session, String testCaseId) {
        var sections = new ArrayList<String>();
        sections.add(TestCaseText.section(SUBSECTION_LEVEL, "ID %s".formatted(testCaseId), session.testCases().get(testCaseId)));
        sections.add(section(DETAIL_LEVEL, "Findings of its individual review", toJson(session.findings().getOrDefault(testCaseId,
                List.of()))));
        var overlaps = session.reportedExistingTestCases(testCaseId);
        if (!overlaps.isEmpty()) {
            var items = overlaps.stream().map(TestCaseReviewer::overlapItem).collect(joining("\n"));
            sections.add(section(DETAIL_LEVEL, "Existing test cases of the project which the duplicate check reported for it", items));
        }
        return joinSections(sections.toArray(String[]::new));
    }

    private static String overlapItem(OverlappingTestCase overlap) {
        var verdict = overlap.fullyCovers() ? FULLY_COVERED : PARTIALLY_OVERLAPPING;
        return "- %s (%s): %s".formatted(overlap.testCaseKey(), verdict, overlap.overlapExplanation());
    }

    /**
     * Checks every test case of the design without a duplicate check yet against the saved test cases of the story's project, all at
     * once; every check that succeeds is kept, so a repeated call runs only the failed ones.
     *
     * @throws DuplicateCheckException if any check failed, naming how many and the first failure
     */
    public void checkDuplicates(@NotNull DesignSession session) {
        var probes = session.testCases().entrySet().stream()
                .filter(testCase -> !session.duplicateChecks().containsKey(testCase.getKey()))
                .map(testCase -> new Probe(testCase.getKey(), testCase.getValue().stored().plainText()))
                .toList();
        var projectKey = session.projectKey();
        // One failed check must not cancel the others, whose verdicts a repeated call then reuses.
        var failures = TaskContext.capture(budgetManager).runForEachSettled(probes, probe -> check(projectKey, probe),
                (probe, check) -> session.setDuplicateCheck(probe.testCaseKey(), check));
        if (!failures.isEmpty()) {
            var first = failures.getFirst().cause();
            throw new DuplicateCheckException("The duplicate check failed for %d of %d test case(s): %s".formatted(failures.size(),
                    probes.size(), first.getMessage()), first);
        }
    }

    private static List<String> reviewRequest(DesignSession session, String testCaseId) {
        var request = new ArrayList<String>();
        request.add(TestCaseText.section(SECTION_LEVEL, "Test case under review (ID %s)".formatted(testCaseId),
                session.testCases().get(testCaseId)));
        session.refinementNote(testCaseId).map(RefinementNote::reviewSection).ifPresent(request::add);
        var previous = session.previousReviews().get(testCaseId);
        if (previous != null) {
            request.add(TestCaseText.section(SECTION_LEVEL, "Previous version of the test case under review", previous.testCase()));
            request.add(section(SECTION_LEVEL, "Findings of the review of the previous version", toJson(previous.findings())));
        }
        return request;
    }

    private static void recordReview(DesignSession session, String testCaseId, TestCaseReviewFeedback review) {
        if (review.llmComments() != null && !review.llmComments().isBlank()) {
            LOG.warn("Review of test case '{}' reported: {}", testCaseId, review.llmComments());
        }
        var owned = new ArrayList<ReviewFinding>();
        for (var finding : review.findings()) {
            if (WHOLE_SET_ACTIONS.contains(finding.action())) {
                LOG.warn("Dropping the whole-set finding reported by the review of {}: {}", testCaseId, finding);
            } else {
                var ownFinding = finding.ownedSolelyBy(testCaseId);
                if (!ownFinding.equals(finding)) {
                    LOG.warn("The review of {} named the owner {} and the related test cases {} for its finding '{}'; it is kept as a "
                            + "finding of {} alone", testCaseId, finding.ownerTestCaseId(), finding.relatedTestCaseIds(),
                            finding.description(), testCaseId);
                }
                owned.add(ownFinding);
            }
        }
        session.recordReview(testCaseId, owned);
    }

    private DuplicateCheck check(String projectKey, Probe probe) {
        var testCaseKey = probe.testCaseKey();
        List<ScoredPoint> hits;
        try {
            hits = vectorSearch.search(new VectorQuery(config.qdrant().testCasesCollectionName(), List.of(probe.text()),
                    candidatesFilter(projectKey, testCaseKey), config.getTestCaseDuplicateMaxCandidates(),
                    config.getTestCaseDuplicateMinScore(), true));
        } catch (RuntimeException e) {
            throw stageFailure(SEARCH_STAGE, projectKey, testCaseKey, e);
        }
        var candidates = DuplicateCandidates.of(hits.stream().map(TestCaseReviewer::candidateOf).toList(), Candidate::key, testCaseKey);
        if (candidates.isEmpty()) {
            LOG.info("No duplicate candidates found for test case {} of project {}.", testCaseKey, projectKey);
            return new DuplicateCheck(List.of());
        }
        LOG.info("Judging {} duplicate candidate(s) for test case {}.", candidates.values().size(), testCaseKey);
        var judgement = judge(projectKey, probe, candidates.values());
        return new DuplicateCheck(candidates.keepJudged(judgement.overlappingTestCases(), OverlappingTestCase::testCaseKey,
                "test case %s".formatted(testCaseKey), LOG));
    }

    // A failed judgement fails only its check, but an exhausted budget ends the duplicate check, because no later model call may run.
    private TestCaseDuplicateJudgement judge(String projectKey, Probe probe, List<Candidate> candidates) {
        var message = List.<Content>of(TextContent.from(judgeMessage(probe, candidates)));
        var agent = agents.duplicateJudge();
        try {
            return agent.executeAndGetResult(() -> agent.judge(message)).resultOrThrow("No duplicate judgement was returned");
        } catch (BudgetExceededException e) {
            throw e;
        } catch (RuntimeException e) {
            throw stageFailure(JUDGEMENT_STAGE, projectKey, probe.testCaseKey(), e);
        }
    }

    private static DuplicateCheckException stageFailure(String stage, String projectKey, String testCaseKey, RuntimeException cause) {
        LOG.error("Duplicate check {} failed for test case(s) {} of project {}; aborting the review.", stage, testCaseKey, projectKey);
        return new DuplicateCheckException("Duplicate check %s failed for test case(s) %s of project %s: %s".formatted(stage, testCaseKey,
                projectKey, cause.getMessage()), cause);
    }

    private static VectorFilter candidatesFilter(String projectKey, String testCaseKey) {
        return new VectorFilter(IndexedTestCase.projectFilter(projectKey).must(),
                List.of(new FieldCondition(IndexedTestCase.TEST_CASE_KEY_FIELD, new MatchValue(testCaseKey))));
    }

    private static Candidate candidateOf(ScoredPoint hit) {
        return new Candidate(hit.payload().path(IndexedTestCase.TEST_CASE_KEY_FIELD).asText(""),
                hit.payload().path(IndexedTestCase.TEXT_FIELD).asText(""));
    }

    private static String judgeMessage(Probe probe, List<Candidate> candidates) {
        var candidateSections = candidates.stream()
                .map(candidate -> headedSection(SUBSECTION_LEVEL, "Candidate %s".formatted(candidate.key()), candidate.text()))
                .toArray(String[]::new);
        return joinSections(section(SECTION_LEVEL, "Test case under review (%s)".formatted(probe.testCaseKey()), probe.text()),
                parentSection(SECTION_LEVEL, "Duplicate candidates", candidateSections));
    }

    /** The sub-agents that review the test cases of one design and judge their duplicate candidates. */
    public record ReviewAgents(@NotNull TestCaseReviewAgent testCase, @NotNull TestSuiteReviewAgent suite,
                               @NotNull DuplicateJudgeAgent duplicateJudge) {
    }

    /** A duplicate check that could not run, so that no test case is published as free of duplicates unchecked. */
    public static final class DuplicateCheckException extends RuntimeException {
        DuplicateCheckException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }

    /** Ends a review run with its findings after checking them against the design, sending every reason back to the model at once. */
    public abstract static sealed class ReviewResultTool {
        private final DesignSession session;
        private final Set<String> categories;

        private ReviewResultTool(DesignSession session, Set<String> categories) {
            this.session = session;
            this.categories = Set.copyOf(categories);
        }

        void requireKnownCriteria(@NotNull List<ReviewFinding> findings) {
            requireNoErrors(Stream.concat(categoryErrors(findings).stream(), SuiteReviewValidation.criteriaErrors(findings, session).stream())
                    .toList());
        }

        void requireUsableSet(@NotNull List<ReviewFinding> findings) {
            requireNoErrors(Stream.concat(categoryErrors(findings).stream(), SuiteReviewValidation.errors(findings, session).stream())
                    .toList());
        }

        private List<String> categoryErrors(List<ReviewFinding> findings) {
            var unknown = findings.stream().map(ReviewFinding::category).filter(not(categories::contains)).collect(toCollection(TreeSet::new));
            return unknown.isEmpty() ? List.of()
                    : List.of("Unknown finding categories %s; use only %s.".formatted(unknown, new TreeSet<>(categories)));
        }

        private static void requireNoErrors(List<String> errors) {
            if (!errors.isEmpty()) {
                throw retryable(String.join("\n", errors));
            }
        }

        /** The result tool of the review of one test case, whose findings may name only acceptance criteria of the story. */
        public static final class TestCase extends ReviewResultTool {
            public TestCase(@NotNull DesignSession session, @NotNull Set<String> categories) {
                super(session, categories);
            }

            @Tool(value = "Ends the run and returns the findings of the review of the test case.", returnBehavior = IMMEDIATE_IF_LAST)
            public TestCaseReviewFeedback returnTestCaseReview(@P("The review of the test case") @Nullable TestCaseReviewFeedback review) {
                if (review == null) {
                    throw missingResult("findings of the review");
                }
                requireKnownCriteria(review.findings());
                return review;
            }
        }

        /** The result tool of the review of the whole set, whose findings must be usable. */
        public static final class Suite extends ReviewResultTool {
            public Suite(@NotNull DesignSession session, @NotNull Set<String> categories) {
                super(session, categories);
            }

            @Tool(value = "Ends the run and returns the findings of the review of the whole set of test cases.",
                    returnBehavior = IMMEDIATE_IF_LAST)
            public TestSuiteReview returnTestSuiteReview(@P("The review of the whole set of test cases") @Nullable TestSuiteReview review) {
                if (review == null) {
                    throw missingResult("findings of the review");
                }
                requireUsableSet(review.findings());
                return review;
            }
        }
    }

    /**
     * The checks of a whole-set review's findings: each finding must be usable, and together they must not remove duplicate steps against
     * a deleted test case; a deletion that would lose coverage is left to the fix, which does not apply it.
     */
    static final class SuiteReviewValidation {
        private static final String RESTORE_ONLY_ERROR = """
                The deleted test cases %s may be named only by an '%s' finding which restores them, not by the '%s' finding of '%s'.""";
        private static final String NEVER_RESTORED_ERROR = """
                The deleted test cases %s are fully covered by existing test cases of the project, so they are never restored.""";
        private static final String UNKNOWN_IDS_ERROR = """
                Unknown test case IDs %s; name only the test cases %s, and as related test cases of the owner's finding the existing \
                test cases which the duplicate check reported for the owner: %s.""";
        private static final Comparator<StepRemoval> PAIR_ORDER = Comparator.comparing(StepRemoval::owner)
                .thenComparing(StepRemoval::related);

        private record StepRemoval(String owner, String related) {
        }

        private SuiteReviewValidation() {
        }

        /** Every reason why the findings cannot be used, in the order of the findings, then the set's reasons; empty when they can. */
        static @NotNull List<String> errors(@NotNull List<ReviewFinding> findings, @NotNull DesignSession session) {
            var errors = new ArrayList<String>();
            for (var finding : findings) {
                errors.addAll(findingErrors(finding, session));
            }
            errors.addAll(setErrors(findings));
            errors.addAll(criteriaErrors(findings, session));
            return List.copyOf(errors);
        }

        /** The reason why the findings name an acceptance criterion the story does not have, or nothing. */
        static @NotNull List<String> criteriaErrors(@NotNull List<ReviewFinding> findings, @NotNull DesignSession session) {
            var criterionIds = findings.stream().map(ReviewFinding::acceptanceCriterionId).filter(Objects::nonNull).toList();
            return session.unknownCriteriaError(criterionIds).stream().toList();
        }

        private static List<String> findingErrors(ReviewFinding finding, DesignSession session) {
            var owner = finding.ownerTestCaseId();
            var errors = new ArrayList<String>();
            if (finding.action() == ADD_TEST_CASE && owner != null) {
                errors.add("An '%s' finding has no owner test case, but '%s' was given.".formatted(finding.action(), owner));
            }
            if (finding.action() != ADD_TEST_CASE && owner == null) {
                errors.add("A '%s' finding needs exactly one owner test case: '%s'.".formatted(finding.action(), finding.description()));
            }
            // A deleted test case may be named as a related one (a gap restores it), never as the owner, and so may an existing test
            // case of the project which the duplicate check reported for the owner, which no fix changes.
            var reported = owner == null ? Set.<String>of() : reportedKeys(session, owner);
            var unknown = Stream.concat(Stream.ofNullable(owner), finding.relatedTestCaseIds().stream())
                    .filter(testCaseId -> !session.testCases().containsKey(testCaseId) && (testCaseId.equals(owner)
                            || !session.deletedTestCases().containsKey(testCaseId) && !reported.contains(testCaseId)))
                    .toList();
            if (!unknown.isEmpty()) {
                errors.add(UNKNOWN_IDS_ERROR.formatted(unknown, new TreeSet<>(session.testCases().keySet()), new TreeSet<>(reported)));
            }
            var restored = finding.relatedTestCaseIds().stream().filter(session.deletedTestCases()::containsKey).toList();
            if (!restored.isEmpty() && finding.action() != ADD_TEST_CASE) {
                errors.add(RESTORE_ONLY_ERROR.formatted(restored, ADD_TEST_CASE, finding.action(), owner));
            }
            var neverRestored = restored.stream().filter(testCaseId -> session.deletedTestCases().get(testCaseId).coveredByExisting())
                    .toList();
            if (!neverRestored.isEmpty()) {
                errors.add(NEVER_RESTORED_ERROR.formatted(neverRestored));
            }
            return errors;
        }

        private static Set<String> reportedKeys(DesignSession session, String owner) {
            return session.reportedExistingTestCases(owner).stream().map(OverlappingTestCase::testCaseKey).collect(toSet());
        }

        private static List<String> setErrors(List<ReviewFinding> findings) {
            // An ownerless finding is already reported by the finding checks, so it takes no part in these.
            var owned = findings.stream().filter(finding -> finding.ownerTestCaseId() != null).toList();
            var deleted = owned.stream()
                    .filter(finding -> finding.action() == DELETE_TEST_CASE)
                    .map(ReviewFinding::ownerTestCaseId)
                    .collect(toSet());
            var errors = new ArrayList<String>();
            for (var finding : owned) {
                var owner = finding.ownerTestCaseId();
                if (finding.action() == REMOVE_DUPLICATE_STEPS) {
                    var gone = deletedAmong(deleted, Stream.concat(Stream.of(owner), finding.relatedTestCaseIds().stream()));
                    if (!gone.isEmpty()) {
                        errors.add("The '%s' finding of '%s' points at %s, which is deleted.".formatted(finding.action(), owner, gone));
                    }
                }
            }
            for (var pair : mutualStepRemovals(owned)) {
                errors.add("'%s' and '%s' remove their shared steps from each other; remove them from one only."
                        .formatted(pair.owner(), pair.related()));
            }
            return errors;
        }

        private static TreeSet<String> deletedAmong(Set<String> deleted, Stream<String> testCaseIds) {
            return testCaseIds.filter(deleted::contains).collect(toCollection(TreeSet::new));
        }

        // Every two distinct test cases that remove their shared steps from each other, once per pair and in sorted order.
        private static List<StepRemoval> mutualStepRemovals(List<ReviewFinding> owned) {
            var removals = owned.stream()
                    .filter(finding -> finding.action() == REMOVE_DUPLICATE_STEPS)
                    .flatMap(finding -> finding.relatedTestCaseIds().stream()
                            .map(related -> new StepRemoval(finding.ownerTestCaseId(), related)))
                    .collect(toCollection(() -> new TreeSet<>(PAIR_ORDER)));
            return removals.stream()
                    .filter(pair -> pair.owner().compareTo(pair.related()) < 0
                            && removals.contains(new StepRemoval(pair.related(), pair.owner())))
                    .toList();
        }
    }
}
