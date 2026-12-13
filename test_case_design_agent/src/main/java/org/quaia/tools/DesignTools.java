// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.guardrail.OutputGuardrailException;
import dev.langchain4j.service.Result;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.TestCaseDesignAgentConfig;
import org.quaia.agents.ClassificationAgent;
import org.quaia.core.dto.TestCaseDesignResult;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.tools.AbstractTools;
import org.quaia.core.utils.JsonMappers;
import org.quaia.design.DesignPublisher;
import org.quaia.design.DesignSession;
import org.quaia.design.DesignSession.Completion;
import org.quaia.design.PublishFailure;
import org.quaia.design.PublishFailure.Write;
import org.quaia.dto.ReviewFinding.FindingAction;
import org.quaia.dto.ReviewFinding.FindingSeverity;
import org.quaia.generation.TestCaseGenerator;
import org.quaia.review.TestCaseReviewer;
import org.quaia.review.TestCaseReviewer.DuplicateCheckException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Collections.disjoint;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TIMEOUT;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

/**
 * The steps of one task's test case design, from generating its test cases to publishing them, each sending a call out of order back
 * to the model. A failed step ends the design, except a failed duplicate check of a review or a failed write of the publish that another
 * attempt can fix, which a repeated call resumes.
 */
public final class DesignTools extends AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(DesignTools.class);
    static final String NO_CLASSIFICATION_MESSAGE = "The classification ended without classified test cases.";
    /** The first publishing attempt and the three more that a failure another attempt can fix allows. */
    static final int MAX_PUBLISHING_ATTEMPTS = 4;

    private final DesignSession session;
    private final TestCaseGenerator generator;
    private final TestCaseReviewer reviewer;
    private final DesignPublisher publisher;
    private final Function<List<String>, ClassificationAgent> classificationAgents;
    private final TestCaseDesignAgentConfig config;

    /** @param classificationAgents the classification agent that may label only the given keys of the saved test cases */
    public DesignTools(@NotNull DesignSession session, @NotNull TestCaseGenerator generator, @NotNull TestCaseReviewer reviewer,
                       @NotNull DesignPublisher publisher, @NotNull Function<List<String>, ClassificationAgent> classificationAgents,
                       @NotNull TestCaseDesignAgentConfig config) {
        this.session = session;
        this.generator = generator;
        this.reviewer = reviewer;
        this.publisher = publisher;
        this.classificationAgents = classificationAgents;
        this.config = config;
    }

    @Tool("""
            Generates the test cases of the user story as drafts of the design. Returns the extracted acceptance criteria, the generated \
            test cases with the acceptance criteria each verifies, and the acceptance criteria left without a test case.""")
    public String generateTestCases() {
        if (!session.testCases().isEmpty()) {
            throw retryable("The test cases are already generated; review them next.");
        }
        var summary = recordingEndingFailure(() -> callEndingTheRunOnFailure(() -> generator.generate(session),
                "generating the test cases of %s".formatted(session.storyKey())));
        LOG.info("Generated {} test case(s) of {}.", session.testCases().size(), session.storyKey());
        return summary;
    }

    @Tool("""
            Checks the new and changed test cases for duplicates among the project's saved test cases, reviews them and the whole set, \
            and decides whether the design continues; a repeated call after a failed duplicate check repeats only the failed checks. \
            Returns the number of blocking findings and the next step, or that the design is finished and why.""")
    public String reviewTestCases() {
        if (session.testCases().isEmpty() && session.iteration() == 0) {
            throw retryable("There are no test cases to review; generate them first.");
        }
        if (session.stopReason().isPresent()) {
            throw retryable("The design is finished; publish the test cases next.");
        }
        if (session.iteration() > session.fixes()) {
            throw retryable("The test cases are already reviewed; fix them next.");
        }
        recordingEndingFailure(() -> {
            runEndingTheRunOnFailure(this::checkDuplicates, "checking the test cases of %s for duplicates".formatted(session.storyKey()));
            runEndingTheRunOnFailure(() -> {
                reviewer.reviewChanged(session);
                reviewer.reviewSet(session);
            }, "reviewing the test cases of %s".formatted(session.storyKey()));
            return null;
        });
        session.setIteration(session.iteration() + 1);
        var blockingCounts = session.blockingCounts(config.getFixMinSeverity());
        long blockingCount = blockingCounts.values().stream().mapToLong(Long::longValue).sum();
        boolean withoutProgress = session.previousBlockingCounts().filter(previous -> !hasProgressed(blockingCounts, previous)).isPresent();
        var stopReason = stopReason(blockingCounts, withoutProgress);
        stopReason.ifPresent(session::setStopReason);
        session.setPreviousBlockingCounts(blockingCounts);
        session.setPreviousReviewWithoutProgress(withoutProgress);
        LOG.info("Review iteration {} of {}: {} blocking finding(s), stop reason: {}.", session.iteration(), session.storyKey(),
                blockingCount, stopReason.map(DesignStopReason::value).orElse("None"));
        if (stopReason.isEmpty()) {
            return "Review iteration %d: %d blocking finding(s); fix next.".formatted(session.iteration(), blockingCount);
        }
        restoreTestCasesNamedByGaps();
        return "Finished (%s); publish next.".formatted(stopReason.get().value());
    }

    /** Why the review loop stops after a review with these blocking findings per severity, by precedence, or nothing when it goes on. */
    private Optional<DesignStopReason> stopReason(Map<FindingSeverity, Long> blockingCounts, boolean withoutProgress) {
        if (blockingCounts.isEmpty()) {
            return Optional.of(DesignStopReason.CONVERGED);
        }
        if (session.iteration() >= config.getMaxIterations()) {
            return Optional.of(DesignStopReason.ITERATION_LIMIT);
        }
        // One review without progress gets one more fix, so that a finding a review reports for the first time is tried once.
        if (withoutProgress && session.isPreviousReviewWithoutProgress()) {
            return Optional.of(DesignStopReason.NO_PROGRESS);
        }
        return Optional.empty();
    }

    // From the most severe down, the first severity whose count changed decides; when none changed, there is no progress either.
    private static boolean hasProgressed(Map<FindingSeverity, Long> counts, Map<FindingSeverity, Long> previousCounts) {
        for (var severity : List.of(FindingSeverity.values()).reversed()) {
            long count = counts.getOrDefault(severity, 0L);
            long previousCount = previousCounts.getOrDefault(severity, 0L);
            if (count != previousCount) {
                return count < previousCount;
            }
        }
        return false;
    }

    // A restored test case covers its gap, so the gap is no open finding of the published test set.
    private void restoreTestCasesNamedByGaps() {
        var gaps = session.suiteFindings().stream().filter(finding -> finding.action() == FindingAction.ADD_TEST_CASE).toList();
        var restored = session.restoreNamedBy(gaps);
        if (restored.isEmpty()) {
            return;
        }
        session.setSuiteFindings(session.suiteFindings().stream()
                .filter(finding -> disjoint(finding.relatedTestCaseIds(), restored))
                .toList());
        LOG.info("Restored {} of {} after the final review.", restored.stream().map("'%s'"::formatted).collect(joining(", ", "[", "]")),
                session.storyKey());
    }

    @Tool("Fixes the test cases according to the blocking findings of the last review. Returns a summary of the modified, added and "
            + "deleted test cases.")
    public String fixTestCases() {
        if (session.stopReason().isPresent()) {
            throw retryable("The design is finished; publish the test cases next.");
        }
        if (session.iteration() == 0) {
            throw retryable("There is no review to fix yet; review the test cases first.");
        }
        if (session.fixes() >= session.iteration()) {
            throw retryable("The test cases are already fixed; review them next.");
        }
        var summary = recordingEndingFailure(() -> callEndingTheRunOnFailure(() -> generator.fix(session),
                "fixing the test cases of %s".formatted(session.storyKey())));
        session.countFix();
        return summary;
    }

    @Tool("""
            Saves the final test cases in the test management system, classifies them, and publishes the review of each test case \
            with its status; a repeated call resumes after the last completed step. Returns the number of published test cases.""")
    public String publishTestCases() {
        if (session.isPublished()) {
            throw retryable("The test cases are already published; return the final result next.");
        }
        if (session.stopReason().isEmpty()) {
            throw retryable("The review loop is not finished yet; review the test cases until the review says to publish them.");
        }
        session.countPublishingAttempt();
        recordingEndingFailure(() -> {
            try {
                publish();
            } catch (PublishFailure failure) {
                throw publishingFailed(failure);
            }
            return null;
        });
        session.markPublished();
        return "Published %d test case(s).".formatted(session.testCases().size());
    }

    private void publish() {
        if (session.testCases().isEmpty()) {
            LOG.info("Every test case of {} was deleted, so the design saves none.", session.storyKey());
        } else {
            publisher.save(session);
        }
        publisher.updateCoveringTestCases(session);
        if (!session.testCases().isEmpty() && !session.isClassified()) {
            try {
                runEndingTheRunOnFailure(this::classify, "classifying the test cases of %s".formatted(session.storyKey()));
            } catch (RuntimeException e) {
                var labellingFailure = session.takeLabellingFailure();
                throw labellingFailure.isPresent() ? labellingFailure.get() : e;
            }
            session.markClassified();
        }
        publisher.publishReviews(session);
    }

    // Another attempt continues after the last completed write, so a failure it can fix goes back to the model while attempts remain.
    private RuntimeException publishingFailed(PublishFailure failure) {
        var report = DesignPublisher.failureReport(session, failure);
        LOG.error(report, failure);
        var operation = "publishing the test cases of %s".formatted(session.storyKey());
        if (failure.isRetryable() && session.publishingAttempts() < MAX_PUBLISHING_ATTEMPTS) {
            var advice = "%s Publish the test cases again to resume.".formatted(report);
            return rethrowAsToolException(new ToolExecutionException(advice, TRANSIENT_TOOL_ERROR, failure), operation);
        }
        return rethrowAsToolException(new ToolExecutionException(report, NON_RETRYABLE_ERROR, failure), operation);
    }

    // The model's run keeps only the message of the failure that ends it, so the design's failure comment reads the failure from here.
    private <T> T recordingEndingFailure(Supplier<T> step) {
        try {
            return step.get();
        } catch (RuntimeException e) {
            if (!(e instanceof ToolExecutionException toolFailure) || toolFailure.getErrorCategory() == NON_RETRYABLE_ERROR) {
                session.recordEndingFailure(e);
            }
            throw e;
        }
    }

    private void checkDuplicates() {
        try {
            reviewer.checkDuplicates(session);
        } catch (DuplicateCheckException e) {
            var message = "%s. Review the test cases again to repeat the failed checks.".formatted(e.getMessage());
            throw new ToolExecutionException(message, TRANSIENT_TOOL_ERROR, e);
        }
    }

    /**
     * Classifies the saved test cases that have no labels yet; one that ends without classified test cases is logged, since the
     * publish does not read them.
     */
    private void classify() {
        var testCaseKeys = session.testCases().sequencedKeySet().stream().filter(key -> !session.isDone(key, Completion.LABELS)).toList();
        if (testCaseKeys.isEmpty()) {
            return;
        }
        var testCases = JsonMappers.toJson(testCaseKeys.stream().map(session.testCases()::get).toList());
        var message = userMessageContents(section(SECTION_LEVEL, "Test cases", testCases));
        var agent = classificationAgents.apply(testCaseKeys);
        var outcome = agent.executeAndGetResult(() -> classifiedOrEmpty(agent, message));
        if (!outcome.isSuccess()) {
            throw new IllegalStateException(outcome.getMessage());
        }
        if (outcome.getResultPayload() == null) {
            LOG.warn("{} The test cases of {} are published without it.", NO_CLASSIFICATION_MESSAGE, session.storyKey());
        }
    }

    // A model that never gets a valid call through within its retries (answering in plain text, or with arguments the tools keep
    // refusing) returns no classified test cases, which is no failure of the classification.
    private static Result<?> classifiedOrEmpty(ClassificationAgent agent, List<Content> message) {
        try {
            return agent.classify(message);
        } catch (OutputGuardrailException e) {
            LOG.debug("The classification ended without a tool call", e);
            return Result.builder().build();
        } catch (ToolExecutionException e) {
            if (e.getErrorCategory() != TIMEOUT) {
                throw e;
            }
            LOG.debug("The classification ended after the retries of a tool call", e);
            return Result.builder().build();
        }
    }

    /**
     * Ends a design with its result, filled from the session, once the review loop stopped and the test cases are published; returned
     * earlier, it is sent back to the model with the steps not done.
     */
    public static final class DesignResultTool {
        private final DesignSession session;

        public DesignResultTool(@NotNull DesignSession session) {
            this.session = session;
        }

        @Tool(value = """
                Ends the design and returns its result. Call it only after the test cases are published.""",
                returnBehavior = IMMEDIATE_IF_LAST)
        public TestCaseDesignResult returnDesignResult(
                @P(value = "Empty unless something went wrong in a step that still completed: then the step and what went wrong",
                        required = false)
                @Nullable String llmComments) {
            var missingSteps = missingSteps();
            if (!missingSteps.isEmpty()) {
                throw retryable("The design is not complete yet: %s.".formatted(String.join("; ", missingSteps)));
            }
            var stopReason = session.stopReason().orElseThrow();
            return new TestCaseDesignResult(llmComments, List.copyOf(session.testCases().sequencedKeySet()), session.iteration(),
                    stopReason, session.changes());
        }

        private List<String> missingSteps() {
            var missing = new ArrayList<String>(2);
            if (session.stopReason().isEmpty()) {
                missing.add("finish the review loop");
            }
            if (!session.isPublished()) {
                missing.add("publish the test cases");
            }
            return missing;
        }
    }

    /**
     * The labelling tool of the classification, which labels only the test cases it was given to classify; one instance per
     * classification.
     */
    public static final class ClassificationTools extends AbstractTools {
        static final int QUOTED_KEY_LENGTH = 50;

        private final TestManagementClient testManagement;
        private final List<String> testCaseKeys;
        private final DesignSession session;

        /** @param session the design whose test cases are classified, which records each label write that succeeded or failed */
        public ClassificationTools(@NotNull TestManagementClient testManagement, @NotNull List<String> testCaseKeys,
                                   @NotNull DesignSession session) {
            this.testManagement = testManagement;
            this.testCaseKeys = List.copyOf(testCaseKeys);
            this.session = session;
        }

        @Tool("Adds labels to a test case.")
        public String addLabels(@P("The key or ID of the test case") @Nullable String testCaseKey,
                                @P("The labels to add") @Nullable List<String> labels) {
            // The test cases reach the model as text derived from the user story, so a key it names is untrusted.
            if (testCaseKey == null || !testCaseKeys.contains(testCaseKey)) {
                var quotedKey = quoted(Objects.requireNonNullElse(testCaseKey, ""));
                throw retryable("'%s' is not one of the test cases to classify: %s.".formatted(quotedKey,
                        String.join(", ", testCaseKeys)));
            }
            if (labels == null) {
                throw retryable("labels is required.");
            }
            try {
                testManagement.addLabels(testCaseKey, labels);
            } catch (RuntimeException e) {
                session.recordLabellingFailure(new PublishFailure(Write.LABELLING, testCaseKey, e));
                throw rethrowAsRunEndingToolException(e, "adding the labels %s to the test case %s".formatted(labels, testCaseKey));
            }
            session.markDone(testCaseKey, Completion.LABELS);
            return "Successfully added labels %s to the test case with key(ID) '%s'".formatted(String.join(", ", labels), testCaseKey);
        }

        private static String quoted(String testCaseKey) {
            if (testCaseKey.codePointCount(0, testCaseKey.length()) <= QUOTED_KEY_LENGTH) {
                return testCaseKey;
            }
            return testCaseKey.substring(0, testCaseKey.offsetByCodePoints(0, QUOTED_KEY_LENGTH));
        }
    }
}
