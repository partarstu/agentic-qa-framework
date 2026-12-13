// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import jakarta.inject.Provider;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.IncidentCreationAgentConfig;
import org.quaia.agents.DuplicateDetectionAgent;
import org.quaia.agents.DuplicateDetectionAgent.DuplicateDetectionResult;
import org.quaia.core.a2a.TaskRequest;
import org.quaia.core.agents.GenericAiAgent.AgentInterruptedException;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.IncidentInput;
import org.quaia.core.dto.JiraIssue;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.DuplicateCandidates;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.clients.vector.VectorSearch.ScoredPoint;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.tools.AbstractTools;
import org.quaia.core.utils.JsonMappers;

import java.net.URLConnection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.stream.Collectors.joining;
import static org.quaia.core.dto.JiraIssue.REST_FIELDS;
import static org.quaia.core.dto.JiraIssue.duplicateCandidatesFilter;
import static org.quaia.core.dto.JiraIssue.ofRestIssue;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.NON_RETRYABLE_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.UNKNOWN;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.clients.jira.JiraRestClient.isIssueKey;
import static org.quaia.core.clients.jira.JiraRestClient.quotableKey;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

/**
 * The tools with which the incident creation agent finds duplicates of an incident, attaches the files of its request to the bug it
 * created and links that bug to the failed test case; one instance serves one task.
 */
public class IncidentTools extends AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentTools.class);
    static final String BLANK_PROJECT_KEY_MESSAGE = "projectKey must not be blank for duplicate detection.";
    static final String NO_CANDIDATES_MESSAGE = "No duplicate candidates were provided.";
    static final String NEW_INCIDENT_SECTION = "New incident";
    static final String CANDIDATES_SECTION = "Already reported incidents";
    static final String DEFAULT_ATTACHMENT_NAME = "attachment";
    static final String DEFAULT_MEDIA_TYPE = "application/octet-stream";
    static final int ATTACHMENT_ID_LENGTH = 8;
    private static final Pattern PATH_SEPARATORS = Pattern.compile("[/\\\\]");
    private static final String CHECKED_INCIDENT = "the new incident";
    private static final Duration ATTACHMENT_UPLOAD_TIMEOUT = Duration.ofMinutes(1);
    private static final double NANOS_PER_SECOND = 1e9;
    private static final int BAD_REQUEST = 400;

    private final IncidentCreationAgentConfig config;
    private final Provider<TestManagementClient> testManagement;
    private final Provider<VectorSearch> vectorSearch;
    private final JiraRestClient jira;
    private final DuplicateDetectionAgent duplicateDetector;
    private final TaskRequest request;
    private final Optional<IncidentInput> incidentInput;
    // The model may run the search beside the other tools of its first step, so the found candidates are kept thread-safe.
    private final List<JiraIssue> foundCandidates = new CopyOnWriteArrayList<>();
    private final Set<Integer> attachedFileIndexes = ConcurrentHashMap.newKeySet();

    public IncidentTools(@NotNull IncidentCreationAgentConfig config, @NotNull Provider<TestManagementClient> testManagement,
                         @NotNull Provider<VectorSearch> vectorSearch, @NotNull JiraRestClient jira,
                         @NotNull DuplicateDetectionAgent duplicateDetector, @NotNull TaskRequest request) {
        this.config = config;
        this.testManagement = testManagement;
        this.vectorSearch = vectorSearch;
        this.jira = jira;
        this.duplicateDetector = duplicateDetector;
        this.request = request;
        this.incidentInput = incidentInputOf(request);
    }

    @Tool("""
            Searches the vector database for already reported bugs of the project that may be duplicates of the incident; bugs in a \
            terminal status are left out. The found bugs are kept as duplicate candidates of the `checkAllDuplicates` tool.""")
    public List<JiraIssue> searchDuplicateCandidates(
            @P("Description of the incident including the error description, the test case name, the test step where the issue "
                    + "occurred, the steps to reproduce, the system info etc.") String incidentDescription,
            @P("Exactly the project key given in the input; never inferred or altered") String projectKey) {
        if (isBlank(projectKey)) {
            throw new ToolExecutionException(BLANK_PROJECT_KEY_MESSAGE, NON_RETRYABLE_ERROR);
        }
        LOG.info("Starting RAG duplicate candidate search for project {}.", projectKey);
        List<ScoredPoint> hits;
        try {
            hits = vectorSearch.get().search(duplicateQuery(incidentDescription, projectKey));
        } catch (RuntimeException e) {
            throw rethrowAsRunEndingToolException(e, "searching the duplicate candidates of project %s".formatted(projectKey));
        }
        var candidates = hits.stream()
                .map(ScoredPoint::payload)
                .filter(payload -> !payload.isEmpty())
                .map(IncidentTools::toCandidate)
                .flatMap(Optional::stream)
                .toList();
        LOG.info("Found {} potential duplicates via RAG.", candidates.size());
        foundCandidates.addAll(candidates);
        return candidates;
    }

    @Tool("""
            Checks which of the duplicate candidates are duplicates of the current incident: every bug the \
            `searchDuplicateCandidates` tool found and every open bug linked to the failed test case, which this tool reads itself. \
            Call it once, after the search.""")
    public DuplicateDetectionResult checkAllDuplicates() {
        var allCandidates = Stream.concat(linkedOpenBugs().stream(), foundCandidates.stream()).map(DuplicateCandidate::of).toList();
        var candidates = DuplicateCandidates.of(allCandidates, DuplicateCandidate::key, null);
        if (candidates.isEmpty()) {
            return new DuplicateDetectionResult(List.of(), NO_CANDIDATES_MESSAGE);
        }
        int removedCount = allCandidates.size() - candidates.values().size();
        if (removedCount > 0) {
            LOG.info("Removed {} candidate(s) because they are the instances of the same issue.", removedCount);
        }
        var userMessage = joinSections(section(SECTION_LEVEL, NEW_INCIDENT_SECTION, request.text()),
                section(SECTION_LEVEL, CANDIDATES_SECTION, JsonMappers.toJson(candidates.values())));
        LOG.info("Starting duplicate check for {} candidate(s)...", candidates.values().size());
        long startNanos = System.nanoTime();
        var outcome = detectDuplicates(userMessage);
        LOG.info("Duplicate check for {} candidate(s) completed in {}s", candidates.values().size(), secondsSince(startNanos));
        if (!outcome.isSuccess() || outcome.getResultPayload() == null) {
            throw new ToolExecutionException("The duplicate check failed: %s".formatted(outcome.getMessage()), UNKNOWN);
        }
        var result = outcome.getResultPayload();
        var duplicates = candidates.keepJudged(result.duplicates(), DuplicateIssue::issueKey, CHECKED_INCIDENT, LOG);
        return new DuplicateDetectionResult(duplicates, result.message());
    }

    @Tool("""
            Attaches the files received with the request to the bug issue, each file once however often this tool is called. Returns how \
            many files were attached and names each file that could not be attached.""")
    public String attachFiles(@P("The key of the created bug issue, e.g. 'PROJ-123'") String issueKey) {
        var projectKey = incidentInput.map(IncidentInput::projectKey);
        if (issueKey == null || !isIssueKey(issueKey) || projectKey.filter(key -> !issueKey.startsWith(key + "-")).isPresent()) {
            throw retryable("'%s' is no issue of project %s; attach the files to the created bug issue."
                    .formatted(quotableKey(String.valueOf(issueKey)), projectKey.orElse("")));
        }
        var attachments = request.attachments();
        if (attachments.isEmpty()) {
            LOG.info("No file attachments found in the received message parts.");
            return "No files to attach.";
        }
        var attachedCount = 0;
        var failures = new ArrayList<String>();
        for (var index = 0; index < attachments.size(); index++) {
            if (!attachedFileIndexes.add(index)) {
                continue;
            }
            var file = fileOf(attachments.get(index));
            try {
                jira.addAttachments(issueKey, List.of(file), ATTACHMENT_UPLOAD_TIMEOUT);
                attachedCount++;
            } catch (RuntimeException e) {
                attachedFileIndexes.remove(index);
                LOG.warn("Attaching {} to {} failed: {}", file.name(), issueKey, errorMessageOf(e));
                failures.add("%s (%s)".formatted(file.name(), errorMessageOf(e)));
            }
        }
        var attached = "Attached %d file(s) to %s.".formatted(attachedCount, issueKey);
        return failures.isEmpty() ? attached : "%s These files could not be attached, but the issue exists: %s".formatted(attached,
                String.join("; ", failures));
    }

    @Tool("Links the bug issue to the test case in the test management system.")
    public String linkIssueToTestCase(@P("The key of the test case, e.g. 'PROJ-T123'") String testCaseKey,
                                      @P("The numeric ID of the created bug issue (not its key)") long issueId,
                                      @P("The type of the link, e.g. 'Blocks' or 'Relates'") String linkType) {
        try {
            testManagement.get().linkIssueToTestCase(testCaseKey, issueId, linkType);
        } catch (RuntimeException e) {
            throw rethrowAsRunEndingToolException(e, ("linking issue %d to test case %s (the issue exists, and the link may exist too if "
                    + "the request reached the test management system)").formatted(issueId, testCaseKey));
        }
        return "Successfully linked issue %d to test case %s with type %s".formatted(issueId, testCaseKey, linkType);
    }

    /** The bugs linked to the failed test case that are not in a terminal status, read over the APIs, never through the model. */
    private List<JiraIssue> linkedOpenBugs() {
        var testCaseKey = incidentInput.map(input -> input.testCase().key()).filter(key -> !isBlank(key));
        if (testCaseKey.isEmpty()) {
            LOG.warn("The request names no failed test case, so no bug linked to it is checked for duplicates.");
            return List.of();
        }
        try {
            var issueIds = testManagement.get().fetchLinkedIssueIds(testCaseKey.get());
            if (issueIds.isEmpty()) {
                return List.of();
            }
            var projectKey = incidentInput.map(IncidentInput::projectKey).orElse(null);
            var openBugs = readableIssues(issueIds).stream()
                    .map(issue -> ofRestIssue(issue, projectKey))
                    .filter(this::isOpenBug)
                    .toList();
            LOG.info("{} of the {} issue(s) linked to test case {} are open bugs.", openBugs.size(), issueIds.size(), testCaseKey.get());
            return openBugs;
        } catch (RuntimeException e) {
            throw rethrowAsRunEndingToolException(e, "reading the bugs linked to test case %s".formatted(testCaseKey.get()));
        }
    }

    // Jira refuses a whole search that names an issue it cannot find or show (HTTP 400), so after a refusal each issue is read alone.
    private List<JsonNode> readableIssues(List<Long> issueIds) {
        try {
            return jira.searchIssues("issue in (%s)".formatted(issueIds.stream().map(String::valueOf).collect(joining(", "))), REST_FIELDS);
        } catch (HttpCallException e) {
            if (e.statusCode().orElse(0) != BAD_REQUEST) {
                throw e;
            }
            if (issueIds.size() == 1) {
                LOG.warn("The linked issue {} is not checked for duplicates, because Jira cannot read it: {}", issueIds.getFirst(),
                        e.getMessage());
                return List.of();
            }
            LOG.warn("Jira refused to read the {} linked issues at once, so each is read on its own: {}", issueIds.size(), e.getMessage());
            return issueIds.stream().flatMap(issueId -> readableIssues(List.of(issueId)).stream()).toList();
        }
    }

    private boolean isOpenBug(JiraIssue issue) {
        return config.getJiraBugIssueType().equals(issue.issueType()) && !config.getTerminalStatuses().contains(issue.status());
    }

    private VectorQuery duplicateQuery(String incidentDescription, String projectKey) {
        var filter = duplicateCandidatesFilter(projectKey, config.getJiraBugIssueType(), config.getTerminalStatuses());
        return new VectorQuery(config.qdrant().ticketsCollectionName(), List.of(incidentDescription), filter,
                config.documentRetrieval().maxResults(), config.getMinSimilarityScore(), true);
    }

    // The orchestrator sends the failed test case as the JSON of its incident input; another caller's text names no test case.
    private static Optional<IncidentInput> incidentInputOf(TaskRequest request) {
        try {
            return Optional.of(JsonMappers.fromJson(request.text(), IncidentInput.class));
        } catch (IllegalArgumentException e) {
            LOG.debug("The request text is no incident input: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<JiraIssue> toCandidate(JsonNode payload) {
        try {
            return Optional.of(JsonMappers.fromJson(payload.toString(), JiraIssue.class));
        } catch (IllegalArgumentException e) {
            LOG.warn("Failed to parse JiraIssue from payload: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static FileArtifact fileOf(TaskRequest.Attachment attachment) {
        var name = lastSegmentOf(attachment.fileName());
        var mediaType = Optional.ofNullable(URLConnection.guessContentTypeFromName(name)).orElse(DEFAULT_MEDIA_TYPE);
        var uniqueName = "%s_%s".formatted(UUID.randomUUID().toString().substring(0, ATTACHMENT_ID_LENGTH), name);
        return new FileArtifact(uniqueName, attachment.content(), mediaType);
    }

    private static String lastSegmentOf(String fileName) {
        if (isBlank(fileName)) {
            return DEFAULT_ATTACHMENT_NAME;
        }
        var segments = PATH_SEPARATORS.split(fileName);
        var lastSegment = segments.length == 0 ? "" : segments[segments.length - 1];
        return isBlank(lastSegment) ? DEFAULT_ATTACHMENT_NAME : lastSegment;
    }

    private OperationExecutionResult<DuplicateDetectionResult> detectDuplicates(String userMessage) {
        try {
            return duplicateDetector.executeAndGetResult(() -> duplicateDetector.detectDuplicates(userMessageContents(userMessage)));
        } catch (AgentInterruptedException e) {
            throw rethrowAsToolException(e, "checking the duplicate candidates");
        }
    }

    private static String secondsSince(long startNanos) {
        return String.format(Locale.ROOT, "%.3f", (System.nanoTime() - startNanos) / NANOS_PER_SECOND);
    }

    @Description("an existing incident which may be a duplicate of the current one")
    public record DuplicateCandidate(
            @JsonProperty(required = false)
            @Description("numeric Jira issue ID of the candidate when available")
            @Nullable String issueId,
            @Description("Jira issue key of the candidate (e.g. 'PROJ-123')")
            String key,
            @Description("full content/description of the candidate issue")
            String content) {

        static DuplicateCandidate of(JiraIssue issue) {
            return new DuplicateCandidate(String.valueOf(issue.id()), issue.key(), issue.embeddingText());
        }
    }
}
