// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import jakarta.inject.Provider;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.FocusedReviewAgent;
import org.quaia.agents.FocusedReviewAgent.ReviewFinding;
import org.quaia.agents.FocusedReviewAgent.Severity;
import org.quaia.agents.RequirementsReviewAgent.RequirementsReviewFeedback;
import org.quaia.agents.ReviewMergeAgent;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.vector.DocumentRetrieval;
import org.quaia.core.clients.vector.DocumentRetrieval.ReferenceDocumentation;
import org.quaia.core.clients.vector.DocumentRetrieval.RetrievalScope;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.tools.AbstractTools;
import org.quaia.core.utils.CommonUtils;
import org.quaia.core.utils.TaskContext;
import org.quaia.core.utils.TaskContext.Failure;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNullElse;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.clients.jira.JiraRestClient.IssueKeySource.MODEL;
import static org.quaia.core.clients.jira.JiraRestClient.IssueMaterial.labelledAttachments;
import static org.quaia.core.clients.vector.DocumentRetrieval.HEADER_PREFIX;
import static org.quaia.core.utils.JsonMappers.toJsonWithoutNulls;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.headedSection;
import static org.quaia.core.utils.MarkdownSections.issueContent;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

/**
 * The tools with which the requirements review agent has a Jira issue reviewed, one focused review per focus area in parallel and
 * merged into one list of findings, and posts the review as a comment on the issue; the subclass decides whether the review draws on
 * reference documentation, so that the model is offered only the review tool that fits the configuration. Thread-safe.
 */
public abstract sealed class RequirementsReviewTools extends AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(RequirementsReviewTools.class);
    static final int MAX_PARAMETER_LENGTH = 400;
    static final String FOCUS_AREA_SECTION = "Review focus area";
    static final String FOCUSED_REVIEW_SECTION = "Review focused on '%s'";
    static final String TITLE = "**Review Feedback from Testing Team**";
    static final String REVIEWED_FOCUS_AREAS = "Reviewed focus areas: %s";
    static final String NO_FINDINGS = "No findings: the reviewed focus areas are clear, complete and testable.";
    static final String NOT_REVIEWED = "The story has no description, so it was not reviewed. Add its requirements and submit it again.";
    static final String UNREVIEWED_FOCUS_AREAS_NOTE = "Note: the following focus areas were not reviewed because of an error: %s.";
    private static final String BLOCK_SEPARATOR = "\n\n";
    // A blank line inside a model's text would split its finding into several blocks of the comment.
    private static final Pattern BLANK_LINES = Pattern.compile("\\R(?:[ \\t]*\\R)+");
    private static final String FOCUS_AREAS_PARAMETER = "focusAreas";
    private static final String NO_FINDINGS_MESSAGE = "The sub-agent ended without findings.";

    private final int maxFocusAreas;
    private final JiraRestClient jira;
    private final FocusedReviewAgent reviewer;
    private final ReviewMergeAgent merger;
    private final BudgetManager budgetManager;

    RequirementsReviewTools(int maxFocusAreas, @NotNull JiraRestClient jira, @NotNull FocusedReviewAgent reviewer,
                            @NotNull ReviewMergeAgent merger, @NotNull BudgetManager budgetManager) {
        this.maxFocusAreas = maxFocusAreas;
        this.jira = jira;
        this.reviewer = reviewer;
        this.merger = merger;
        this.budgetManager = budgetManager;
    }

    /** Rejects focus areas the model has to choose again: none, more than allowed, a blank one, an over-long one or a repeated one. */
    void requireValidFocusAreas(@Nullable List<String> focusAreas) {
        int count = focusAreas == null ? 0 : focusAreas.size();
        requireBetween(count, 1, maxFocusAreas, "%s must hold between 1 and %d review focus areas; got %d.".formatted(
                FOCUS_AREAS_PARAMETER, maxFocusAreas, count));
        if (focusAreas.stream().anyMatch(CommonUtils::isBlank)) {
            throw retryable("Every item of %s must be a non-blank review focus area.".formatted(FOCUS_AREAS_PARAMETER));
        }
        for (int index = 0; index < focusAreas.size(); index++) {
            requireMaxLength("%s[%d]".formatted(FOCUS_AREAS_PARAMETER, index), focusAreas.get(index), MAX_PARAMETER_LENGTH);
        }
        var distinctFocusAreas = new HashSet<String>();
        for (var focusArea : focusAreas) {
            if (!distinctFocusAreas.add(focusArea.strip().toLowerCase(Locale.ROOT))) {
                throw retryable("Every item of %s must be a different review focus area; '%s' repeats another one.".formatted(
                        FOCUS_AREAS_PARAMETER, focusArea));
            }
        }
    }

    /**
     * Reads the issue and, unless its description is blank, reviews its content, its attachments and the reference documentation once
     * per focus area, keeps only the citations of documentation parts the review used, then posts the review as a comment on the issue
     * and returns it; an issue without description gets a comment that asks for its requirements instead.
     */
    @NotNull RequirementsReviewFeedback reviewAndComment(@Nullable String issueKey, @NotNull List<String> focusAreas,
                                                        @NotNull Supplier<ReferenceDocumentation> referenceDocumentation) {
        var key = requireNonNullElse(issueKey, "");
        var issue = callEndingTheRunOnFailure(() -> jira.issue(key), "reading issue %s".formatted(issueKey));
        if (issue.description().isBlank()) {
            LOG.info("Issue {} has no description, so it is not reviewed", issueKey);
            return comment(key, String.join(BLOCK_SEPARATOR, TITLE, NOT_REVIEWED));
        }
        var attachments = callEndingTheRunOnFailure(() -> jira.attachments(key),
                "downloading the attachments of issue %s".formatted(issueKey));
        var material = new ArrayList<Content>(attachments.size() * 3 + 1);
        material.add(TextContent.from(issueContent(issue.content())));
        material.addAll(labelledAttachments(attachments));
        var documentation = referenceDocumentation.get();
        material.addAll(documentation.contents());
        LOG.info("Reviewing issue {} with {} attachment(s)", issueKey, attachments.size());
        var review = reviewPerFocusArea(key, material, focusAreas);
        var usedParts = Set.copyOf(documentation.labels());
        var findings = new ArrayList<>(review.findings().stream().map(finding -> citingUsedPartsOnly(key, finding, usedParts)).toList());
        // The sort is stable, so the order of importance the model gave stays within each severity.
        findings.sort(comparing(ReviewFinding::severity));
        return comment(key, reviewComment(review.reviewedFocusAreas(), findings, review.failedFocusAreas()));
    }

    private RequirementsReviewFeedback comment(String issueKey, String comment) {
        callEndingTheRunOnFailure(() -> {
            jira.addComment(issueKey, MODEL, comment);
            return null;
        }, "adding the review comment to issue %s (the comment may exist if the request reached Jira)".formatted(issueKey));
        LOG.info("Posted the review comment on issue {}", issueKey);
        return new RequirementsReviewFeedback(null, comment);
    }

    /**
     * Reviews the material once per focus area in parallel and merges the findings when more than one review has any; the review names
     * the focus areas whose review failed (a prompt-guard rejection included), and fails with the first failure only when every focused
     * review failed.
     */
    private Review reviewPerFocusArea(String issueKey, List<Content> material, List<String> focusAreas) {
        var reviews = new ArrayList<FocusedReview>(focusAreas.size());
        var failures = TaskContext.capture(budgetManager).runForEachSettled(focusAreas, focusArea -> focusedReview(focusArea, material),
                (focusArea, findings) -> reviews.add(new FocusedReview(focusArea, findings)));
        for (var failure : failures) {
            LOG.error("Review of focus area '{}' for issue {} failed; continuing without it.", failure.element(), issueKey,
                    failure.cause());
        }
        LOG.info("{} of {} focused review(s) of issue {} succeeded", reviews.size(), focusAreas.size(), issueKey);
        if (reviews.isEmpty()) {
            throw rethrowAsRunEndingToolException(asException(failures.getFirst().cause()), "reviewing issue %s".formatted(issueKey));
        }
        var failedFocusAreas = failures.stream().map(Failure::element).toList();
        var reviewedFocusAreas = focusAreas.stream().filter(focusArea -> !failedFocusAreas.contains(focusArea)).toList();
        var reviewsWithFindings = reviews.stream().filter(review -> !review.findings().isEmpty()).toList();
        var findings = reviewsWithFindings.size() > 1
                ? merged(issueKey, reviewsWithFindings)
                : reviewsWithFindings.stream().flatMap(review -> review.findings().stream()).toList();
        return new Review(reviewedFocusAreas, findings, failedFocusAreas);
    }

    private List<ReviewFinding> focusedReview(String focusArea, List<Content> material) {
        var request = new ArrayList<Content>(material.size() + 1);
        request.add(TextContent.from(headedSection(SECTION_LEVEL, FOCUS_AREA_SECTION, focusArea)));
        request.addAll(material);
        var findings = reviewer.executeAndGetResult(() -> reviewer.review(request)).resultOrThrow(NO_FINDINGS_MESSAGE).findings();
        return findings.stream().map(finding -> finding.raisedBy(List.of(focusArea))).toList();
    }

    private List<ReviewFinding> merged(String issueKey, List<FocusedReview> reviews) {
        var labelledReviews = reviews.stream()
                .map(review -> headedSection(SECTION_LEVEL, FOCUSED_REVIEW_SECTION.formatted(review.focusArea()),
                        toJsonWithoutNulls(review.findings())))
                .toArray(String[]::new);
        var findings = callEndingTheRunOnFailure(
                () -> merger.executeAndGetResult(() -> merger.merge(userMessageContents(joinSections(labelledReviews))))
                        .resultOrThrow(NO_FINDINGS_MESSAGE).findings(),
                "merging the focused reviews of issue %s".formatted(issueKey));
        if (findings.isEmpty()) {
            LOG.warn("The merge of {} focused review(s) of issue {} returned no finding; posting the unmerged findings", reviews.size(),
                    issueKey);
            return reviews.stream().flatMap(review -> review.findings().stream()).toList();
        }
        LOG.info("Merged {} focused review(s) into {} finding(s)", reviews.size(), findings.size());
        var reviewedFocusAreas = reviews.stream().map(FocusedReview::focusArea).toList();
        return findings.stream().map(finding -> withReviewedFocusAreas(issueKey, finding, reviewedFocusAreas)).toList();
    }

    // The merge model names the focus areas of a finding; only the labels of the merged reviews are kept.
    private static ReviewFinding withReviewedFocusAreas(String issueKey, ReviewFinding finding, List<String> reviewedFocusAreas) {
        finding.focusAreas().stream().filter(focusArea -> !reviewedFocusAreas.contains(focusArea)).distinct().forEach(dropped ->
                LOG.warn("Dropped the focus area '{}', which no merged review covered, from the finding on '{}' of issue {}", dropped,
                        finding.storyPart(), issueKey));
        var focusAreas = finding.focusAreas().stream().filter(reviewedFocusAreas::contains).distinct().toList();
        if (focusAreas.isEmpty()) {
            LOG.warn("The merge named no reviewed focus area for the finding on '{}' of issue {}", finding.storyPart(), issueKey);
        }
        return finding.raisedBy(focusAreas);
    }

    // A model may cite a part it was not given, or a label with its header prefix; only the labels of the parts it was given are kept.
    private static ReviewFinding citingUsedPartsOnly(String issueKey, ReviewFinding finding, Set<String> usedParts) {
        var cited = finding.referenceDocumentation().stream()
                .map(String::strip)
                .map(citation -> withoutHeaderPrefix(issueKey, finding, citation))
                .distinct()
                .toList();
        var used = cited.stream().filter(usedParts::contains).toList();
        if (used.size() < cited.size()) {
            LOG.warn("Dropped {} citation(s) of documentation parts the review did not use from the finding on '{}' of issue {}",
                    cited.size() - used.size(), finding.storyPart(), issueKey);
        }
        return finding.citing(used);
    }

    private static String withoutHeaderPrefix(String issueKey, ReviewFinding finding, String citation) {
        if (!citation.startsWith(HEADER_PREFIX)) {
            return citation;
        }
        LOG.warn("Stripped the prefix '{}' from a citation of the finding on '{}' of issue {}", HEADER_PREFIX.strip(), finding.storyPart(),
                issueKey);
        return citation.substring(HEADER_PREFIX.length());
    }

    /** The review comment: its title, the reviewed focus areas, one block per finding or the no-findings line, and the failed areas. */
    static @NotNull String reviewComment(@NotNull List<String> reviewedFocusAreas, @NotNull List<ReviewFinding> findings,
                                         @NotNull List<String> failedFocusAreas) {
        var blocks = new ArrayList<String>(findings.size() + 3);
        blocks.add(TITLE);
        blocks.add(REVIEWED_FOCUS_AREAS.formatted(String.join(", ", reviewedFocusAreas)));
        if (findings.isEmpty()) {
            blocks.add(NO_FINDINGS);
        }
        findings.forEach(finding -> blocks.add(findingBlock(finding)));
        if (!failedFocusAreas.isEmpty()) {
            blocks.add(UNREVIEWED_FOCUS_AREAS_NOTE.formatted(String.join(", ", failedFocusAreas)));
        }
        return String.join(BLOCK_SEPARATOR, blocks);
    }

    private static String findingBlock(ReviewFinding finding) {
        var lines = new ArrayList<String>();
        lines.add("**%s** - %s".formatted(severityLabel(finding.severity()), oneBlock(finding.storyPart())));
        lines.add("Problem: %s".formatted(oneBlock(finding.problem())));
        lines.add("Suggested change: %s".formatted(oneBlock(finding.suggestedChange())));
        if (!finding.focusAreas().isEmpty()) {
            lines.add("Focus areas: %s".formatted(String.join(", ", finding.focusAreas())));
        }
        finding.referenceDocumentation().forEach(part -> lines.add(HEADER_PREFIX + part));
        return String.join("\n", lines);
    }

    private static String severityLabel(Severity severity) {
        return switch (severity) {
            case MAJOR -> "Major";
            case MINOR -> "Minor";
        };
    }

    private static String oneBlock(String text) {
        return BLANK_LINES.matcher(text.strip()).replaceAll("\n");
    }

    private static Exception asException(Throwable failure) {
        return failure instanceof Exception exception ? exception : new IllegalStateException(failure.getMessage(), failure);
    }

    private record FocusedReview(String focusArea, List<ReviewFinding> findings) {
    }

    private record Review(List<String> reviewedFocusAreas, List<ReviewFinding> findings, List<String> failedFocusAreas) {
    }

    /** The review tools of an agent without document retrieval: the issue is reviewed on its content and its attachments. */
    public static final class AttachmentReviewTools extends RequirementsReviewTools {

        public AttachmentReviewTools(int maxFocusAreas, @NotNull JiraRestClient jira, @NotNull FocusedReviewAgent reviewer,
                                     @NotNull ReviewMergeAgent merger, @NotNull BudgetManager budgetManager) {
            super(maxFocusAreas, jira, reviewer, merger, budgetManager);
        }

        @Tool(value = """
                Reviews a Jira issue, taking into account all its attachments, with one focused review per focus area, and posts the \
                review as a comment on the issue. Its answer is the final result of the run.""", returnBehavior = IMMEDIATE_IF_LAST)
        public RequirementsReviewFeedback reviewIssue(
                @P("The key of the Jira issue (e.g. PROJ-123), used to read its content and download its attachments") String issueKey,
                @P("The review focus areas for this issue, each a different topic of the issue as a short phrase, never a quality "
                        + "criterion; at least one, at most the number the instructions allow") List<String> focusAreas) {
            requireValidFocusAreas(focusAreas);
            return reviewAndComment(issueKey, focusAreas, () -> ReferenceDocumentation.NONE);
        }
    }

    /**
     * The review tools of an agent with document retrieval: the issue is reviewed on its content, its attachments and the reference
     * documentation that matches the model's retrieval queries within the optional scope.
     */
    public static final class ReferenceDocumentationReviewTools extends RequirementsReviewTools {
        static final int MAX_RETRIEVAL_QUERIES = 5;
        static final int MAX_RETRIEVAL_QUERY_LENGTH = 300;
        private static final String RETRIEVAL_QUERIES_PARAMETER = "retrievalQueries";

        private final Provider<DocumentRetrieval> documentRetrieval;

        public ReferenceDocumentationReviewTools(int maxFocusAreas, @NotNull JiraRestClient jira, @NotNull FocusedReviewAgent reviewer,
                                                 @NotNull ReviewMergeAgent merger, @NotNull BudgetManager budgetManager,
                                                 @NotNull Provider<DocumentRetrieval> documentRetrieval) {
            super(maxFocusAreas, jira, reviewer, merger, budgetManager);
            this.documentRetrieval = documentRetrieval;
        }

        @Tool(value = """
                Reviews a Jira issue, taking into account all its attachments and the reference documentation matching any of the \
                retrieval queries across every enabled source, with one focused review per focus area, and posts the review as a \
                comment on the issue. Its answer is the final result of the run.""", returnBehavior = IMMEDIATE_IF_LAST)
        public RequirementsReviewFeedback reviewIssue(
                @P("The key of the Jira issue (e.g. PROJ-123), used to read its content and download its attachments") String issueKey,
                @P("The review focus areas for this issue, each a different topic of the issue as a short phrase, never a quality "
                        + "criterion; at least one, at most the number the instructions allow") List<String> focusAreas,
                @P("One to five concise documentation search queries, each at most 300 characters, written from the context of the "
                        + "issue (its acceptance criteria, its description and its additional information), each from the words and "
                        + "phrases that matter most to its part, such as feature names, key topics and domain terms with their synonyms, "
                        + "so that the documentation is found by its meaning; never an issue key or a query built around one. A part "
                        + "matching any query is retrieved.")
                List<String> retrievalQueries,
                @P(value = "Optional Confluence space key scope, only for a space the issue explicitly references", required = false)
                String spaceKey,
                @P(value = "Optional Confluence page ID scope, only for a page the issue explicitly references", required = false)
                String pageId,
                @P(value = "Optional document name scope, only for a document the issue explicitly references: every document of every "
                        + "source whose file name or page title contains this text, ignoring case, matches", required = false)
                String documentName,
                @P(value = "Optional SharePoint drive ID scope, only for a drive the issue explicitly references", required = false)
                String driveId,
                @P(value = "Optional SharePoint folder path scope, only for a folder the issue explicitly references, relative to the "
                        + "drive root (e.g. \"Specs\", never \"root/Specs\"); it includes the documents of every subfolder",
                        required = false) String folderPath) {
            requireValidRetrievalQueries(retrievalQueries);
            requireValidFocusAreas(focusAreas);
            requireValidScope(spaceKey, pageId, documentName, driveId, folderPath);
            var scope = new RetrievalScope(spaceKey, pageId, documentName, driveId, folderPath);
            return reviewAndComment(issueKey, focusAreas, () -> referenceDocumentation(issueKey, retrievalQueries, scope));
        }

        private static void requireValidRetrievalQueries(@Nullable List<String> retrievalQueries) {
            int count = retrievalQueries == null ? 0 : retrievalQueries.size();
            requireBetween(count, 1, MAX_RETRIEVAL_QUERIES, "%s must hold between 1 and %d documentation search queries; got %d."
                    .formatted(RETRIEVAL_QUERIES_PARAMETER, MAX_RETRIEVAL_QUERIES, count));
            if (retrievalQueries.stream().anyMatch(CommonUtils::isBlank)) {
                throw retryable(("Every item of %s must be non-blank: write each from the words and phrases that matter most to a part "
                        + "of the issue.").formatted(RETRIEVAL_QUERIES_PARAMETER));
            }
            for (int index = 0; index < retrievalQueries.size(); index++) {
                requireMaxLength("%s[%d]".formatted(RETRIEVAL_QUERIES_PARAMETER, index), retrievalQueries.get(index),
                        MAX_RETRIEVAL_QUERY_LENGTH);
            }
        }

        private static void requireValidScope(@Nullable String spaceKey, @Nullable String pageId, @Nullable String documentName,
                                              @Nullable String driveId, @Nullable String folderPath) {
            requireMaxLength("spaceKey", spaceKey, MAX_PARAMETER_LENGTH);
            requireMaxLength("pageId", pageId, MAX_PARAMETER_LENGTH);
            requireMaxLength("documentName", documentName, MAX_PARAMETER_LENGTH);
            requireMaxLength("driveId", driveId, MAX_PARAMETER_LENGTH);
            requireMaxLength("folderPath", folderPath, MAX_PARAMETER_LENGTH);
        }

        private ReferenceDocumentation referenceDocumentation(String issueKey, List<String> queries, RetrievalScope scope) {
            var pages = callEndingTheRunOnFailure(() -> documentRetrieval.get().retrieve(queries, scope),
                    "retrieving the reference documentation of issue %s".formatted(issueKey));
            LOG.info("Retrieved {} reference documentation page(s) and passage(s) for issue {}", pages.size(), issueKey);
            return DocumentRetrieval.assemble(pages);
        }
    }
}
