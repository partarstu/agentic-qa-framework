// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import dev.langchain4j.data.message.Content;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.agents.DuplicateJudgeAgent.OverlappingTestCase;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChange;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind;
import org.quaia.dto.DesignedTestCase;
import org.quaia.dto.ReviewFinding;
import org.quaia.dto.ReviewFinding.FindingSeverity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;
import static java.util.Collections.unmodifiableSequencedMap;
import static java.util.Collections.unmodifiableSet;
import static java.util.Objects.requireNonNullElse;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toSet;
import static org.quaia.dto.ReviewFinding.FindingAction.DELETE_TEST_CASE;

/**
 * The state of one test case design: its test cases keyed by a temporary {@code DRAFT-<n>} ID until they are saved and by their test
 * management key afterwards, with their reviews and what was already published. Not thread-safe: it is confined to the design task's
 * tool calls, which run one at a time.
 */
public final class DesignSession {
    static final String DRAFT_ID_PREFIX = "DRAFT-";

    private final String storyKey;
    private final boolean areExistingTestCasesNotUpdated;
    private @Nullable Long storyId;
    private String storyContent = "";
    private @Nullable SequencedMap<String, Content> attachments;
    private List<AcceptanceCriterion> acceptanceCriteria = List.of();
    private boolean areCriteriaDerived;
    private final SequencedMap<String, DesignedTestCase> testCases = new LinkedHashMap<>();
    private final Set<String> changedTestCaseIds = new LinkedHashSet<>();
    private final SequencedMap<String, List<ReviewFinding>> findings = new LinkedHashMap<>();
    private List<ReviewFinding> suiteFindings = List.of();
    private final SequencedMap<String, DeletedTestCase> deletedTestCases = new LinkedHashMap<>();
    private final SequencedMap<String, PreviousReview> previousReviews = new LinkedHashMap<>();
    private final SequencedMap<String, DuplicateCheck> duplicateChecks = new LinkedHashMap<>();
    private final List<TestCaseChange> changes = new ArrayList<>();
    private final Map<String, RefinementNote> refinementNotes = new LinkedHashMap<>();
    private int iteration;
    private int fixes;
    private @Nullable Map<FindingSeverity, Long> previousBlockingCounts;
    private boolean previousReviewWithoutProgress;
    private @Nullable DesignStopReason stopReason;
    private int nextDraftNumber = 1;
    // The publishing attempt in which each test case was created, in the order of creation.
    private final SequencedMap<String, Integer> creationAttempts = new LinkedHashMap<>();
    private final Map<String, Set<Completion>> completions = new LinkedHashMap<>();
    private final Map<String, Integer> addedCommentParts = new LinkedHashMap<>();
    private int publishingAttempts;
    private @Nullable Instant publishingStart;
    private @Nullable PublishFailure labellingFailure;
    private boolean classified;
    private boolean published;
    private @Nullable RuntimeException endingFailure;

    public DesignSession(@NotNull String storyKey) {
        this(storyKey, false);
    }

    /**
     * Starts the session of a design.
     *
     * @param areExistingTestCasesNotUpdated whether the index of the project's existing test cases could not be updated before it
     */
    public DesignSession(@NotNull String storyKey, boolean areExistingTestCasesNotUpdated) {
        this.storyKey = storyKey;
        this.areExistingTestCasesNotUpdated = areExistingTestCasesNotUpdated;
    }

    private DesignSession(@NotNull DesignSession original) {
        this.storyKey = original.storyKey;
        this.areExistingTestCasesNotUpdated = original.areExistingTestCasesNotUpdated;
        this.storyId = original.storyId;
        this.storyContent = original.storyContent;
        this.attachments = original.attachments;
        this.acceptanceCriteria = original.acceptanceCriteria;
        this.areCriteriaDerived = original.areCriteriaDerived;
        this.testCases.putAll(original.testCases);
        this.changedTestCaseIds.addAll(original.changedTestCaseIds);
        this.findings.putAll(original.findings);
        this.suiteFindings = original.suiteFindings;
        this.deletedTestCases.putAll(original.deletedTestCases);
        this.previousReviews.putAll(original.previousReviews);
        this.duplicateChecks.putAll(original.duplicateChecks);
        this.changes.addAll(original.changes);
        this.refinementNotes.putAll(original.refinementNotes);
        this.iteration = original.iteration;
        this.fixes = original.fixes;
        this.previousBlockingCounts = original.previousBlockingCounts;
        this.previousReviewWithoutProgress = original.previousReviewWithoutProgress;
        this.stopReason = original.stopReason;
        this.nextDraftNumber = original.nextDraftNumber;
        this.creationAttempts.putAll(original.creationAttempts);
        original.completions.forEach((key, done) -> this.completions.put(key, EnumSet.copyOf(done)));
        this.addedCommentParts.putAll(original.addedCommentParts);
        this.publishingAttempts = original.publishingAttempts;
        this.publishingStart = original.publishingStart;
        this.labellingFailure = original.labellingFailure;
        this.classified = original.classified;
        this.published = original.published;
        this.endingFailure = original.endingFailure;
    }

    /** A full copy on which a change can be planned without touching this session; the records it shares are immutable. */
    public @NotNull DesignSession copy() {
        return new DesignSession(this);
    }

    public @NotNull String storyKey() {
        return storyKey;
    }

    /** Whether the duplicate checks ran against an index of the project's existing test cases that could not be updated first. */
    public boolean areExistingTestCasesNotUpdated() {
        return areExistingTestCasesNotUpdated;
    }

    /** The key of the story's Jira project: the story key before its last hyphen. */
    public @NotNull String projectKey() {
        return storyKey.substring(0, storyKey.lastIndexOf('-'));
    }

    public @NotNull OptionalLong storyId() {
        return storyId == null ? OptionalLong.empty() : OptionalLong.of(storyId);
    }

    public void setStoryId(long storyId) {
        this.storyId = storyId;
    }

    /** The content of the story as it was read, empty before. */
    public @NotNull String storyContent() {
        return storyContent;
    }

    public void setStoryContent(@NotNull String storyContent) {
        this.storyContent = storyContent;
    }

    /** The story's attachments by file name, once they were downloaded. */
    public @NotNull Optional<SequencedMap<String, Content>> attachments() {
        return Optional.ofNullable(attachments);
    }

    public void setAttachments(@NotNull SequencedMap<String, Content> attachments) {
        this.attachments = unmodifiableSequencedMap(new LinkedHashMap<>(attachments));
    }

    public @NotNull List<AcceptanceCriterion> acceptanceCriteria() {
        return acceptanceCriteria;
    }

    public void setAcceptanceCriteria(@NotNull List<AcceptanceCriterion> acceptanceCriteria) {
        this.acceptanceCriteria = List.copyOf(acceptanceCriteria);
    }

    /** Whether the criteria were derived from a story without an acceptance criteria list. */
    public boolean areCriteriaDerived() {
        return areCriteriaDerived;
    }

    public void setCriteriaDerived(boolean areCriteriaDerived) {
        this.areCriteriaDerived = areCriteriaDerived;
    }

    /** The reason to answer again when an ID is no acceptance criterion of the design: the unknown and the known IDs, each sorted. */
    public @NotNull Optional<String> unknownCriteriaError(@NotNull Collection<String> criterionIds) {
        var known = acceptanceCriteria.stream().map(AcceptanceCriterion::id).collect(toCollection(TreeSet::new));
        var unknown = criterionIds.stream().filter(not(known::contains)).collect(toCollection(TreeSet::new));
        if (unknown.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Unknown acceptance criteria IDs %s; use only %s.".formatted(unknown, known));
    }

    public @NotNull SequencedMap<String, DesignedTestCase> testCases() {
        return unmodifiableSequencedMap(testCases);
    }

    public @NotNull Set<String> changedTestCaseIds() {
        return unmodifiableSet(changedTestCaseIds);
    }

    /** Marks every test case as reviewed in its current version. */
    public void clearChangedTestCaseIds() {
        changedTestCaseIds.clear();
    }

    /** Stores a new test case under the next draft ID, which is never reused, marks it changed and returns the ID. */
    public @NotNull String addDraft(@NotNull DesignedTestCase testCase) {
        var draftId = "%s%d".formatted(DRAFT_ID_PREFIX, nextDraftNumber++);
        testCases.put(draftId, testCase);
        changedTestCaseIds.add(draftId);
        return draftId;
    }

    /** Replaces a test case by its fixed version, which keeps the key, and keeps the replaced version with the findings of its review. */
    public void replaceFixed(@NotNull String testCaseId, @NotNull DesignedTestCase fixed) {
        var previous = testCases.get(testCaseId);
        if (previous == null) {
            throw new IllegalArgumentException("The design of %s has no test case %s to replace".formatted(storyKey, testCaseId));
        }
        previousReviews.put(testCaseId, new PreviousReview(previous, findings.getOrDefault(testCaseId, List.of())));
        testCases.put(testCaseId, fixed.withKey(previous.key()));
        changedTestCaseIds.add(testCaseId);
        duplicateChecks.remove(testCaseId);
    }

    /**
     * Deletes a test case, keeping it with its findings and the finding that deleted it for a later restore, and records the change.
     *
     * @return whether the design had the test case
     */
    public boolean delete(@NotNull String testCaseId, @NotNull ReviewFinding deletedBy, @NotNull TestCaseChangeKind change) {
        var testCase = testCases.remove(testCaseId);
        if (testCase == null) {
            return false;
        }
        var ownFindings = requireNonNullElse(findings.remove(testCaseId), List.<ReviewFinding>of());
        deletedTestCases.put(testCaseId, new DeletedTestCase(testCase, ownFindings, deletedBy, isDeletionForExistingCoverage(deletedBy)));
        changedTestCaseIds.remove(testCaseId);
        changes.add(new TestCaseChange(testCase.name(), change, deletedBy.description()));
        return true;
    }

    /**
     * Puts the deleted test cases the gap findings name back as changed, with the findings of their last review, the one that deleted
     * them included, records the changes and returns their IDs in the gaps' order.
     */
    public @NotNull List<String> restoreNamedBy(@NotNull List<ReviewFinding> gaps) {
        var restored = new ArrayList<String>();
        for (var gap : gaps) {
            for (var testCaseId : gap.relatedTestCaseIds()) {
                var deleted = deletedTestCases.remove(testCaseId);
                if (deleted != null) {
                    testCases.put(testCaseId, deleted.testCase());
                    findings.put(testCaseId, Stream.concat(deleted.findings().stream(), Stream.of(deleted.deletedBy())).toList());
                    changedTestCaseIds.add(testCaseId);
                    restored.add(testCaseId);
                    changes.add(new TestCaseChange(deleted.testCase().name(), TestCaseChangeKind.RESTORED, gap.description()));
                }
            }
        }
        return List.copyOf(restored);
    }

    /** Whether the finding deletes its test case because an existing test case that its duplicate check reported fully covers it. */
    public boolean isDeletionForExistingCoverage(@NotNull ReviewFinding finding) {
        var owner = finding.ownerTestCaseId();
        if (finding.action() != DELETE_TEST_CASE || owner == null) {
            return false;
        }
        var fullyCovering = reportedExistingTestCases(owner).stream()
                .filter(OverlappingTestCase::fullyCovers)
                .map(OverlappingTestCase::testCaseKey)
                .collect(toSet());
        return finding.relatedTestCaseIds().stream().anyMatch(fullyCovering::contains);
    }

    /** The existing test cases of the project that the last duplicate check of the test case reported as overlapping it. */
    public @NotNull List<OverlappingTestCase> reportedExistingTestCases(@NotNull String testCaseId) {
        var check = duplicateChecks.get(testCaseId);
        return check == null ? List.of() : check.overlappingTestCases();
    }

    /** Each test case the design deleted, merged or restored, in the order it happened. */
    public @NotNull List<TestCaseChange> changes() {
        return unmodifiableList(changes);
    }

    public @NotNull Map<String, DeletedTestCase> deletedTestCases() {
        return unmodifiableMap(deletedTestCases);
    }

    public @NotNull Map<String, PreviousReview> previousReviews() {
        return unmodifiableMap(previousReviews);
    }

    public @NotNull Map<String, List<ReviewFinding>> findings() {
        return unmodifiableMap(findings);
    }

    public void setFindings(@NotNull String testCaseId, @NotNull List<ReviewFinding> testCaseFindings) {
        findings.put(testCaseId, List.copyOf(testCaseFindings));
    }

    /** Keeps the finding open as one of its owner test case, which stays in the design. */
    public void keepOpen(@NotNull ReviewFinding finding) {
        var owner = finding.ownerTestCaseId();
        if (owner == null || !testCases.containsKey(owner)) {
            throw new IllegalArgumentException("The design of %s has no owner test case %s for the open finding".formatted(storyKey,
                    owner));
        }
        findings.put(owner, Stream.concat(findings.getOrDefault(owner, List.of()).stream(), Stream.of(finding)).toList());
    }

    /** Stores the findings of a test case's review, which consumes the review of its previous version. */
    public void recordReview(@NotNull String testCaseId, @NotNull List<ReviewFinding> testCaseFindings) {
        setFindings(testCaseId, testCaseFindings);
        previousReviews.remove(testCaseId);
    }

    /** The findings about the test cases as a whole set. */
    public @NotNull List<ReviewFinding> suiteFindings() {
        return suiteFindings;
    }

    public void setSuiteFindings(@NotNull List<ReviewFinding> suiteFindings) {
        this.suiteFindings = List.copyOf(suiteFindings);
    }

    /** The per-test-case and whole-set findings at or above the severity, in that order. */
    public @NotNull List<ReviewFinding> blockingFindings(@NotNull FindingSeverity minSeverity) {
        return Stream.concat(findings.values().stream().flatMap(List::stream), suiteFindings.stream())
                .filter(finding -> finding.severity().isAtLeast(minSeverity))
                .toList();
    }

    /** Removes the per-test-case and whole-set findings at or above the severity. */
    public void dropBlockingFindings(@NotNull FindingSeverity minSeverity) {
        findings.replaceAll((_, testCaseFindings) -> belowSeverity(testCaseFindings, minSeverity));
        suiteFindings = belowSeverity(suiteFindings, minSeverity);
    }

    public @NotNull Map<String, DuplicateCheck> duplicateChecks() {
        return unmodifiableMap(duplicateChecks);
    }

    public void setDuplicateCheck(@NotNull String testCaseId, @NotNull DuplicateCheck duplicateCheck) {
        duplicateChecks.put(testCaseId, duplicateCheck);
    }

    /** The note of the test case's latest rework, empty while it had none. */
    public @NotNull Optional<RefinementNote> refinementNote(@NotNull String testCaseId) {
        return Optional.ofNullable(refinementNotes.get(testCaseId));
    }

    public void setRefinementNote(@NotNull String testCaseId, @NotNull RefinementNote note) {
        refinementNotes.put(testCaseId, note);
    }

    public int iteration() {
        return iteration;
    }

    public void setIteration(int iteration) {
        this.iteration = iteration;
    }

    /** How many times the findings of a review were fixed. */
    public int fixes() {
        return fixes;
    }

    public void countFix() {
        fixes++;
    }

    /** The number of blocking findings of each severity of the last review, empty before the first one. */
    public @NotNull Optional<Map<FindingSeverity, Long>> previousBlockingCounts() {
        return Optional.ofNullable(previousBlockingCounts);
    }

    public void setPreviousBlockingCounts(@NotNull Map<FindingSeverity, Long> blockingCounts) {
        this.previousBlockingCounts = unmodifiableMap(new EnumMap<>(blockingCounts));
    }

    /** Whether the last review showed no progress against the review before it. */
    public boolean isPreviousReviewWithoutProgress() {
        return previousReviewWithoutProgress;
    }

    public void setPreviousReviewWithoutProgress(boolean previousReviewWithoutProgress) {
        this.previousReviewWithoutProgress = previousReviewWithoutProgress;
    }

    /** The number of per-test-case and whole-set findings of each severity at or above the minimum; a severity without one is left out. */
    public @NotNull Map<FindingSeverity, Long> blockingCounts(@NotNull FindingSeverity minSeverity) {
        return blockingFindings(minSeverity).stream()
                .collect(groupingBy(ReviewFinding::severity, () -> new EnumMap<>(FindingSeverity.class), counting()));
    }

    public @NotNull Optional<DesignStopReason> stopReason() {
        return Optional.ofNullable(stopReason);
    }

    public void setStopReason(@NotNull DesignStopReason stopReason) {
        this.stopReason = stopReason;
    }

    /** Whether the test case of the ID was created in the test management system, under that ID as its key. */
    boolean isCreated(@NotNull String testCaseId) {
        return creationAttempts.containsKey(testCaseId);
    }

    /**
     * Records the test case created under the key in the current publishing attempt, which replaces its draft ID everywhere in the
     * design, keeping the order.
     */
    void markCreated(@NotNull String draftId, @NotNull String key) {
        UnaryOperator<String> rename = testCaseId -> testCaseId.equals(draftId) ? key : testCaseId;
        var rekeyedTestCases = new LinkedHashMap<String, DesignedTestCase>();
        testCases.forEach((testCaseId, testCase) ->
                rekeyedTestCases.put(rename.apply(testCaseId), testCaseId.equals(draftId) ? testCase.withKey(key) : testCase));
        replaceContent(testCases, rekeyedTestCases);
        var rekeyedFindings = new LinkedHashMap<String, List<ReviewFinding>>();
        findings.forEach((testCaseId, testCaseFindings) -> rekeyedFindings.put(rename.apply(testCaseId),
                testCaseFindings.stream().map(finding -> finding.withTestCaseIds(rename)).toList()));
        replaceContent(findings, rekeyedFindings);
        suiteFindings = suiteFindings.stream().map(finding -> finding.withTestCaseIds(rename)).toList();
        var rekeyedChecks = new LinkedHashMap<String, DuplicateCheck>();
        duplicateChecks.forEach((testCaseId, check) -> rekeyedChecks.put(rename.apply(testCaseId), check));
        replaceContent(duplicateChecks, rekeyedChecks);
        var rekeyedNotes = new LinkedHashMap<String, RefinementNote>();
        refinementNotes.forEach((testCaseId, note) -> rekeyedNotes.put(rename.apply(testCaseId), note));
        replaceContent(refinementNotes, rekeyedNotes);
        var rekeyedChangedIds = changedTestCaseIds.stream().map(rename).toList();
        changedTestCaseIds.clear();
        changedTestCaseIds.addAll(rekeyedChangedIds);
        creationAttempts.put(key, publishingAttempts);
    }

    /** Whether the test case was created in an attempt before the current one, so that a write now completes it. */
    boolean isCreatedInAnEarlierAttempt(@NotNull String key) {
        return creationAttempts.getOrDefault(key, publishingAttempts) < publishingAttempts;
    }

    /** The keys of the test cases created so far, in the order of their creation. */
    @NotNull List<String> createdTestCaseKeys() {
        return List.copyOf(creationAttempts.sequencedKeySet());
    }

    /** Whether the write was done for the test case of the key, one of this design's or an existing one. */
    public boolean isDone(@NotNull String key, @NotNull Completion completion) {
        return completions.getOrDefault(key, Set.of()).contains(completion);
    }

    public void markDone(@NotNull String key, @NotNull Completion completion) {
        completions.computeIfAbsent(key, _ -> EnumSet.noneOf(Completion.class)).add(completion);
    }

    /** Whether the created test case has every write a published one has. */
    boolean isComplete(@NotNull String key) {
        return completions.getOrDefault(key, Set.of()).containsAll(EnumSet.allOf(Completion.class));
    }

    /** The number of parts of its comment already added to the test case of the key. */
    int addedCommentParts(@NotNull String key) {
        return addedCommentParts.getOrDefault(key, 0);
    }

    void countAddedCommentPart(@NotNull String key) {
        addedCommentParts.merge(key, 1, Integer::sum);
    }

    /** Starts the next publishing attempt; the first one also fixes the time the publish started. */
    public void countPublishingAttempt() {
        publishingAttempts++;
        if (publishingStart == null) {
            publishingStart = Instant.now();
        }
    }

    public int publishingAttempts() {
        return publishingAttempts;
    }

    /** The time the first publishing attempt started; empty before it. */
    @NotNull Optional<Instant> publishingStart() {
        return Optional.ofNullable(publishingStart);
    }

    /** Keeps the failed label write of the classification until the publish reads it. */
    public void recordLabellingFailure(@NotNull PublishFailure failure) {
        labellingFailure = failure;
    }

    /** The failed label write of the classification, which it forgets. */
    public @NotNull Optional<PublishFailure> takeLabellingFailure() {
        var failure = Optional.ofNullable(labellingFailure);
        labellingFailure = null;
        return failure;
    }

    /** Whether the saved test cases were classified, which a repeated publish does not do again. */
    public boolean isClassified() {
        return classified;
    }

    public void markClassified() {
        classified = true;
    }

    /** Whether every test case is saved with its review comment and its status. */
    public boolean isPublished() {
        return published;
    }

    public void markPublished() {
        published = true;
    }

    /** Keeps the failure of a step that ends the design, whose causes its failure report reads. */
    public void recordEndingFailure(@NotNull RuntimeException failure) {
        endingFailure = failure;
    }

    public @NotNull Optional<RuntimeException> endingFailure() {
        return Optional.ofNullable(endingFailure);
    }

    private static List<ReviewFinding> belowSeverity(List<ReviewFinding> findings, FindingSeverity minSeverity) {
        return findings.stream().filter(finding -> !finding.severity().isAtLeast(minSeverity)).toList();
    }

    private static <V> void replaceContent(Map<String, V> target, Map<String, V> content) {
        target.clear();
        target.putAll(content);
    }

    /**
     * A test case which a fix deleted, kept with its findings so that it can be restored if its deletion leaves a coverage gap, unless
     * an existing test case of the project fully covers it.
     */
    public record DeletedTestCase(@NotNull DesignedTestCase testCase, @NotNull List<ReviewFinding> findings,
                                  @NotNull ReviewFinding deletedBy, boolean coveredByExisting) {
        public DeletedTestCase {
            findings = List.copyOf(findings);
        }
    }

    /** A test case as it was reviewed before its last fix, with the findings of that review. */
    public record PreviousReview(@NotNull DesignedTestCase testCase, @NotNull List<ReviewFinding> findings) {
        public PreviousReview {
            findings = List.copyOf(findings);
        }
    }

    /** What the rework of a test case adds to its review and to the review comment of its published version. */
    public interface RefinementNote {
        /** Whether the rework could not run, which the summary of its step names. */
        boolean failed();

        /** The section the test case's review request gets. */
        @NotNull String reviewSection();

        /** The line the review comment of the published test case gets. */
        @NotNull String commentLine(@NotNull DesignedTestCase testCase);

        /** Whether the test case keeps this note after a fix turned its current version into the fixed one, instead of a new rework. */
        boolean keptAfterFix(@NotNull DesignedTestCase fixed, @NotNull DesignedTestCase current);
    }

    /** A write that a published test case needs besides its creation. */
    public enum Completion {
        STEPS, STORY_LINK, LABELS, REVIEW_COMMENT, STATUS
    }

    /** The outcome of the duplicate check of one reviewed test case; no overlapping test cases means that no duplicates were found. */
    public record DuplicateCheck(@NotNull List<OverlappingTestCase> overlappingTestCases) {
        public DuplicateCheck {
            overlappingTestCases = List.copyOf(requireNonNullElse(overlappingTestCases, List.of()));
        }
    }
}
