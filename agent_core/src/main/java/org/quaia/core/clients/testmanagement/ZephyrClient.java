// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.TestManagementSettings;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;
import org.quaia.core.utils.MarkdownBlocks;
import org.quaia.core.utils.MarkdownBlocks.Block;
import org.quaia.core.utils.MarkdownBlocks.Block.ItemList;
import org.quaia.core.utils.MarkdownBlocks.Block.Paragraph;

import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static com.google.common.html.HtmlEscapers.htmlEscaper;
import static io.javalin.http.Header.AUTHORIZATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.ZoneOffset.UTC;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;
import static org.quaia.core.clients.HttpCalls.pathSegment;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.putJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.testmanagement.TestCaseJson.arrayOrEmpty;
import static org.quaia.core.clients.testmanagement.TestCaseJson.objectOrMissing;
import static org.quaia.core.clients.testmanagement.TestCaseJson.requiredObject;
import static org.quaia.core.clients.testmanagement.TestCaseJson.requiredText;
import static org.quaia.core.clients.testmanagement.TestCaseJson.textOrEmpty;
import static org.quaia.core.clients.testmanagement.TestCaseJson.texts;
import static org.quaia.core.clients.testmanagement.RequiredSettings.notConfigured;

/** The client of the Zephyr Scale Cloud API; it is thread-safe. */
public final class ZephyrClient implements TestManagementClient {
    private static final Logger LOG = LoggerFactory.getLogger(ZephyrClient.class);
    static final Duration TIMEOUT = Duration.ofSeconds(15);
    static final RetryPolicy RETRY_POLICY = new RetryPolicy(2, 5_000, 0, 2);
    // A 404 is retried, because an object created moments before (e.g. a test plan) can take time to become readable in Zephyr.
    static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(404, 429, 500, 502, 503, 504);
    // An unknown key is the caller's mistake, not a delay of Zephyr, so a lookup by key fails on the first 404.
    static final Set<Integer> LOOKUP_RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503, 504);
    static final String READY_FOR_EXECUTION_STATUS = "Approved";
    // The status catalog, the listing and the step reads get a shorter timeout than the writes.
    static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    static final String CUSTOM_FIELDS = "customFields";
    static final String REVIEW_COMMENTS = "Review Comments";
    private static final int MAX_STATUSES = 1000;
    private static final int LISTING_PAGE_SIZE = 100;
    private static final int MAX_STEPS = 1000;
    private static final String LINE_BREAK = "<br>";
    private static final Pattern LINE_BREAKS = Pattern.compile(Pattern.quote(LINE_BREAK));
    private static final String SYSTEM = "Zephyr";
    private static final String ISSUES = "issues";
    private static final String KEY = "key";
    private static final String ID = "id";
    private static final String LABELS = "labels";
    private static final String STATUS = "status";
    private static final String VALUES = "values";
    private static final String MAX_RESULTS = "maxResults";
    private static final int NOT_FOUND = 404;
    private static final String NEW_CYCLE_STATUS = "Not executed";
    private static final String PASS = "Pass";
    private static final String FAIL = "Fail";
    private static final ScriptResult NOT_EXECUTED_STEP = new ScriptResult("Not Executed",
            "This step was not executed because a previous step failed.", null, null);
    private static final String COMMENT_PARAGRAPH_BREAK = "<br><br>";
    private static final String INLINE_STEP = "inline";
    private static final String CALLED_TEST_CASE = "testCase";
    private static final DateTimeFormatter EXECUTION_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'").withZone(UTC);

    private final String baseUrl;
    private final String authorization;
    private final HttpCallPolicy callPolicy;
    private final HttpCallPolicy lookupPolicy;
    private final Duration readTimeout;

    ZephyrClient(@NotNull TestManagementSettings settings) {
        this(settings, RETRY_POLICY);
    }

    ZephyrClient(@NotNull TestManagementSettings settings, @NotNull RetryPolicy retryPolicy) {
        this(settings, retryPolicy, READ_TIMEOUT);
    }

    ZephyrClient(@NotNull TestManagementSettings settings, @NotNull RetryPolicy retryPolicy, @NotNull Duration readTimeout) {
        this.readTimeout = readTimeout;
        this.baseUrl = settings.zephyrBaseUrl().orElseThrow(() -> notConfigured("ZEPHYR_BASE_URL"));
        this.authorization = bearerAuthorization(settings.zephyrApiToken().orElseThrow(() -> notConfigured("ZEPHYR_API_TOKEN")));
        this.callPolicy = new HttpCallPolicy("Zephyr API", retryPolicy, RETRYABLE_STATUS_CODES, false);
        this.lookupPolicy = new HttpCallPolicy("Zephyr API", retryPolicy, LOOKUP_RETRYABLE_STATUS_CODES, false);
        LOG.debug("Zephyr Base URL: {}", baseUrl);
    }

    @Override
    public @NotNull List<Long> fetchLinkedIssueIds(@NotNull String testCaseKey) {
        var url = "%s/testcases/%s/links".formatted(baseUrl, pathSegment(testCaseKey));
        LOG.info("Fetching linked issues for test case {} from {}", testCaseKey, url);
        var response = send(authorized(url).GET().build(), callPolicy);
        var issues = readJson(response.body(), JsonNode.class).path(ISSUES);
        var linkedIssueIds = StreamSupport.stream(issues.spliterator(), false)
                .map(issue -> issue.path("issueId"))
                .filter(JsonNode::canConvertToLong)
                .map(JsonNode::asLong)
                .toList();
        LOG.info("Fetched {} linked issues for test case {}", linkedIssueIds.size(), testCaseKey);
        return linkedIssueIds;
    }

    @Override
    public void linkIssueToTestCase(@NotNull String testCaseKey, long issueId, @NotNull String linkType) {
        var url = testCaseUrl(testCaseKey) + "/links/issues";
        LOG.info("Linking issue {} to test case {} via {} with type {}", issueId, testCaseKey, url, linkType);
        send(postJson(authorized(url), new IssueLink(issueId, linkType)).build(), callPolicy);
        LOG.info("Successfully linked issue {} to test case {}", issueId, testCaseKey);
    }

    @Override
    public @NotNull Optional<String> createTestCase(@NotNull NewTestCase testCase, @NotNull String projectKey) {
        LOG.info("Attempting to create test case: {} in project {}", testCase.name(), projectKey);
        var creation = new TestCaseCreation(projectKey, testCase.name(), testCase.summary(), testCase.preconditions());
        var created = readJson(send(postJson(authorized(baseUrl + "/testcases"), creation).build(), callPolicy).body(), JsonNode.class);
        var key = created.path(KEY).isTextual() ? created.path(KEY).textValue() : "";
        if (key.isEmpty()) {
            LOG.warn("Zephyr created test case '{}' without returning its key", testCase.name());
            return Optional.empty();
        }
        // A key that the later writes could not send is refused before the caller records it.
        pathSegment(key);
        LOG.info("Test case '{}' created with key: {}", testCase.name(), key);
        return Optional.of(key);
    }

    @Override
    public void addSteps(@NotNull String testCaseKey, @NotNull List<TestStep> steps) {
        LOG.info("Adding {} test steps to test case {}", steps.size(), testCaseKey);
        send(postJson(authorized(testCaseUrl(testCaseKey) + "/teststeps"), stepsOf(steps)).build(), callPolicy);
    }

    @Override
    public void linkStory(@NotNull String testCaseKey, long storyIssueId) {
        LOG.info("Linking test case {} to Jira issue {}", testCaseKey, storyIssueId);
        send(postJson(authorized(testCaseUrl(testCaseKey) + "/links/issues"), new IssueLink(storyIssueId, null)).build(), callPolicy);
        LOG.info("Successfully linked test case {} to Jira issue {}", testCaseKey, storyIssueId);
    }

    @Override
    public void addReviewComment(@NotNull String testCaseKey, @NotNull String comment) {
        var testCaseUrl = testCaseUrl(testCaseKey);
        LOG.info("Adding review comment to test case {} at {}", testCaseKey, testCaseUrl);
        var testCase = readTestCase(testCaseUrl);
        if (!(testCase.path(CUSTOM_FIELDS) instanceof ObjectNode fields) || !fields.has(REVIEW_COMMENTS)) {
            throw new IllegalStateException("The test case %s has no '%s' field: add this custom field on the Zephyr configuration page."
                    .formatted(testCaseKey, REVIEW_COMMENTS));
        }
        var newComment = htmlOf(comment);
        var existingComments = fields.get(REVIEW_COMMENTS);
        boolean hasComments = !existingComments.isNull() && !existingComments.asText().isEmpty();
        fields.put(REVIEW_COMMENTS, hasComments
                ? "%s%s%s".formatted(existingComments.asText(), COMMENT_PARAGRAPH_BREAK, newComment)
                : newComment);
        update(testCaseUrl, testCase);
        LOG.info("Successfully added review comment to test case {}.", testCaseKey);
    }

    /** The Markdown comment as the HTML of the review-comments field: its paragraphs, nested lists and bold spans, all text escaped. */
    static @NotNull String htmlOf(@NotNull String markdown) {
        var html = new StringBuilder();
        MarkdownBlocks.parse(markdown).forEach(block -> appendHtml(block, html));
        return html.toString();
    }

    private static void appendHtml(Block block, StringBuilder html) {
        switch (block) {
            case Paragraph(var lines) -> html.append("<p>").append(linesHtml(lines)).append("</p>");
            case ItemList list -> appendListHtml(list, html);
        }
    }

    private static void appendListHtml(ItemList list, StringBuilder html) {
        var tag = list.ordered() ? "ol" : "ul";
        html.append('<').append(tag).append(list.ordered() && list.start() != 1 ? " start=\"%d\"".formatted(list.start()) : "").append('>');
        for (var item : list.items()) {
            html.append("<li>").append(linesHtml(item.lines()));
            item.lists().forEach(nested -> appendListHtml(nested, html));
            html.append("</li>");
        }
        html.append("</").append(tag).append('>');
    }

    private static String linesHtml(List<String> lines) {
        return lines.stream().map(ZephyrClient::spansHtml).collect(joining(LINE_BREAK));
    }

    private static String spansHtml(String line) {
        return MarkdownBlocks.spans(line).stream()
                .map(span -> span.bold() ? "<b>%s</b>".formatted(htmlEscaper().escape(span.text())) : htmlEscaper().escape(span.text()))
                .collect(joining());
    }

    @Override
    public void addLabels(@NotNull String testCaseKey, @NotNull List<String> labels) {
        LOG.info("Adding labels {} to test case {}", labels, testCaseKey);
        var testCaseUrl = testCaseUrl(testCaseKey);
        var testCase = readTestCase(testCaseUrl);
        var allLabels = new LinkedHashSet<String>();
        testCase.path(LABELS).forEach(label -> allLabels.add(label.asText()));
        allLabels.addAll(labels);
        var labelsNode = testCase.putArray(LABELS);
        allLabels.forEach(labelsNode::add);
        update(testCaseUrl, testCase);
        LOG.info("Successfully added labels to test case {}.", testCaseKey);
    }

    @Override
    public boolean hasProject(@NotNull String projectKey) {
        var url = "%s/projects/%s".formatted(baseUrl, pathSegment(projectKey));
        try {
            send(authorized(url, readTimeout).GET().build(), lookupPolicy);
            return true;
        } catch (HttpCallException e) {
            if (e.statusCode().equals(OptionalInt.of(NOT_FOUND))) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void changeStatus(@NotNull String projectKey, @NotNull String testCaseKey, @NotNull String statusName) {
        LOG.info("Attempting to change status for test case {} to '{}'", testCaseKey, statusName);
        var statusId = testCaseStatusIdOf(projectKey, statusName);
        var testCaseUrl = testCaseUrl(testCaseKey);
        var testCase = readTestCase(testCaseUrl);
        testCase.putObject(STATUS).set(ID, statusId);
        update(testCaseUrl, testCase);
        LOG.info("Successfully changed status of test case {} to '{}'.", testCaseKey, statusName);
    }

    @Override
    public @NotNull List<ListedTestCase> listTestCases(@NotNull String projectKey) {
        var statusNames = new HashMap<JsonNode, String>();
        for (var status : statusCatalog(projectKey)) {
            statusNames.put(status.path(ID), textOrEmpty(status, "name"));
        }
        var listed = new ArrayList<ListedTestCase>();
        int startAt = 0;
        JsonNode page;
        do {
            page = listingPage(projectKey, startAt);
            for (var testCase : arrayOrEmpty(page, VALUES, SYSTEM)) {
                listed.add(new ListedTestCase(storedTestCaseOf(testCase), statusNameOf(testCase, statusNames)));
            }
            startAt += LISTING_PAGE_SIZE;
        } while (hasMorePages(page));
        LOG.info("Listed {} test case(s) of project {}", listed.size(), projectKey);
        return listed;
    }

    @Override
    public @NotNull List<StoredTestCase> readyForExecution(@NotNull String projectKey, @NotNull List<String> labels) {
        LOG.info("Fetching test cases with labels {} for project {}", labels, projectKey);
        var readyStatusId = testCaseStatusIdOf(projectKey, READY_FOR_EXECUTION_STATUS);
        var ready = new ArrayList<StoredTestCase>();
        int startAt = 0;
        int pageSize = LISTING_PAGE_SIZE;
        JsonNode page;
        do {
            page = listingPage(projectKey, startAt);
            pageSize = pageSizeOf(page, pageSize);
            for (var testCase : arrayOrEmpty(page, VALUES, SYSTEM)) {
                if (isReady(testCase, readyStatusId, labels)) {
                    ready.add(storedTestCaseOf(testCase));
                }
            }
            startAt += pageSize;
        } while (hasMorePages(page));
        LOG.info("Fetched {} test case(s) ready for execution with labels {} in project {}", ready.size(), labels, projectKey);
        return List.copyOf(ready);
    }

    @Override
    public @NotNull StoredTestCase testCaseByKey(@NotNull String testCaseKey) {
        var testCaseUrl = testCaseUrl(testCaseKey);
        LOG.info("Fetching test case: {} from {}", testCaseKey, testCaseUrl);
        try {
            return storedTestCaseOf(readTestCase(testCaseUrl, lookupPolicy));
        } catch (HttpCallException e) {
            if (e.statusCode().equals(OptionalInt.of(NOT_FOUND))) {
                throw new TestCaseNotFoundException(testCaseKey, e);
            }
            throw e;
        }
    }

    @Override
    public @NotNull Optional<String> createTestPlan(@NotNull String projectKey, @NotNull String name) {
        LOG.info("Creating test cycle: {} for project {}", name, projectKey);
        var cycle = new TestCycle(projectKey, name, NEW_CYCLE_STATUS);
        var request = postJson(authorized("%s/testcycles".formatted(baseUrl)), cycle).build();
        var created = readJson(send(request, callPolicy).body(), JsonNode.class);
        var key = created.path(KEY).isTextual() ? created.path(KEY).textValue() : "";
        if (key.isEmpty()) {
            throw new IllegalStateException("Failed to retrieve test cycle key from Zephyr API response.");
        }
        LOG.info("Successfully created test cycle with key: {}", key);
        return Optional.of(key);
    }

    @Override
    public void createTestExecutions(@NotNull List<TestCaseRun> results, @NotNull String projectKey, @NotNull String testPlanKey) {
        for (var result : results) {
            LOG.info("Creating test execution for test case: {} with status: {}", result.testCaseName(), result.testExecutionStatus());
            var scriptResults = scriptResultsOf(result);
            var status = result.testExecutionStatus() == PASSED ? PASS : FAIL;
            var comment = ExecutionComments.of(result, COMMENT_PARAGRAPH_BREAK);
            var execution = new TestExecution(projectKey, result.testCaseKey(), testPlanKey, status, comment, scriptResults,
                    executionTimeOf(result.startTimestamp()), executionTimeOf(result.endTimestamp()));
            var request = postJson(authorized("%s/testexecutions".formatted(baseUrl)), execution).build();
            var created = readJson(send(request, callPolicy).body(), JsonNode.class);
            var executionId = executionIdOf(created);
            LOG.info("Test execution created with ID: {}", executionId.orElse(null));
            if (executionId.isPresent() && result.incidentCreationResult() != null) {
                linkIssues(executionId.get(), result.incidentCreationResult());
            }
        }
    }

    HttpCallPolicy callPolicy() {
        return callPolicy;
    }

    HttpCallPolicy lookupPolicy() {
        return lookupPolicy;
    }

    private JsonNode listingPage(String projectKey, int startAt) {
        var url = "%s/testcases?projectKey=%s&maxResults=%d&startAt=%d".formatted(baseUrl, URLEncoder.encode(projectKey, UTF_8),
                LISTING_PAGE_SIZE, startAt);
        var page = readJson(send(authorized(url, readTimeout).GET().build(), callPolicy).body(), JsonNode.class);
        return requiredObject(page, "page", SYSTEM);
    }

    // The next page starts after as many test cases as Zephyr says it put on a page, which may differ from the requested size.
    private static int pageSizeOf(JsonNode page, int previousPageSize) {
        if (!page.has(MAX_RESULTS)) {
            throw new IllegalStateException("Zephyr answered a listing page without its '%s'".formatted(MAX_RESULTS));
        }
        var pageSize = page.get(MAX_RESULTS);
        return pageSize.canConvertToInt() && pageSize.intValue() > 0 ? pageSize.intValue() : previousPageSize;
    }

    private static boolean isReady(JsonNode testCase, JsonNode readyStatusId, List<String> labels) {
        return objectOrMissing(testCase, STATUS, SYSTEM).path(ID).equals(readyStatusId)
                && texts(testCase, LABELS, SYSTEM).stream().anyMatch(labels::contains);
    }

    private List<ScriptResult> scriptResultsOf(TestCaseRun result) {
        var scriptResults = new ArrayList<ScriptResult>();
        for (var step : result.stepResults()) {
            var actualResult = step.errorMessage().isEmpty() ? step.actualResults() : step.errorMessage();
            scriptResults.add(new ScriptResult(step.executionStatus() == SUCCESS ? PASS : FAIL, actualResult, executionTimeOf(step.executionStartTimestamp()),
                    executionTimeOf(step.executionEndTimestamp())));
        }
        var stepCount = stepValuesOf(result.testCaseKey()).size();
        while (scriptResults.size() < stepCount) {
            scriptResults.add(NOT_EXECUTED_STEP);
        }
        return scriptResults;
    }

    private static @Nullable String executionTimeOf(@Nullable Instant time) {
        return time == null ? null : EXECUTION_TIME.format(time);
    }

    // An execution identifier that is empty or zero counts as none.
    private static Optional<String> executionIdOf(JsonNode created) {
        var id = created.path(ID);
        if (id.isIntegralNumber()) {
            return id.asLong() == 0 ? Optional.empty() : Optional.of(id.asText());
        }
        return id.isTextual() && !id.textValue().isEmpty() ? Optional.of(id.textValue()) : Optional.empty();
    }

    private void linkIssues(String executionId, IncidentCreationResult incident) {
        var incidentId = incident.incidentId();
        if (incidentId != null && incidentId != 0) {
            linkIssue(executionId, incidentId);
        }
        for (var duplicate : incident.duplicates()) {
            if (duplicate.issueId() != null && !duplicate.issueId().isEmpty()) {
                linkIssue(executionId, duplicate.issueId());
            }
        }
    }

    private void linkIssue(String executionId, Object issueId) {
        var url = "%s/testexecutions/%s/links/issues".formatted(baseUrl, pathSegment(executionId));
        LOG.info("Linking issue {} to test execution {} via {}", issueId, executionId, url);
        send(postJson(authorized(url), new ExecutionLink(issueId)).build(), callPolicy);
        LOG.info("Successfully linked issue {} to test execution {}", issueId, executionId);
    }

    private StoredTestCase storedTestCaseOf(JsonNode testCase) {
        var key = requiredText(testCase, KEY, SYSTEM);
        var labels = texts(testCase, LABELS, SYSTEM);
        var stepValues = stepValuesOf(key).stream().map(step -> requiredObject(step, "step", SYSTEM)).toList();
        LOG.debug("Read {} step(s) of test case {}", stepValues.size(), key);
        var steps = stepValues.stream().filter(step -> !isCallToTest(step))
                .map(step -> stepOf(objectOrMissing(step, INLINE_STEP, SYSTEM))).toList();
        var row = calledTestParametersOf(stepValues);
        return new StoredTestCase(key, labels, textOrEmpty(testCase, "name"), textOrEmpty(testCase, "objective"), "",
                testCase.path("precondition").textValue(), steps, null, row.isEmpty() ? List.of() : List.of(row));
    }

    // Zephyr Essential keeps no data table of a test case; the parameters its call-to-test steps pass are its one row.
    private static List<DataEntry> calledTestParametersOf(List<JsonNode> stepValues) {
        return stepValues.stream().filter(ZephyrClient::isCallToTest)
                .flatMap(step -> arrayOrEmpty(objectOrMissing(step, CALLED_TEST_CASE, SYSTEM), "parameters", SYSTEM).stream())
                .map(parameter -> new DataEntry(requiredText(parameter, "name", SYSTEM), textOrEmpty(parameter, "value")))
                .toList();
    }

    // Zephyr answers every step with both fields, the one the step does not use being null.
    private static boolean isCallToTest(JsonNode step) {
        return step.hasNonNull(CALLED_TEST_CASE);
    }

    private List<JsonNode> stepValuesOf(String testCaseKey) {
        var url = "%s/teststeps?maxResults=%d".formatted(testCaseUrl(testCaseKey), MAX_STEPS);
        var answer = requiredObject(readJson(send(authorized(url, readTimeout).GET().build(), callPolicy).body(), JsonNode.class), "steps",
                SYSTEM);
        return arrayOrEmpty(answer, VALUES, SYSTEM);
    }

    private static TestStep stepOf(JsonNode inline) {
        var testData = List.of(LINE_BREAKS.split(textOrEmpty(inline, "testData"), -1));
        return new TestStep(textOrEmpty(inline, "description"), testData, textOrEmpty(inline, "expectedResult").replace(LINE_BREAK, "\n"));
    }

    private static String statusNameOf(JsonNode testCase, Map<JsonNode, String> statusNames) {
        return statusNames.getOrDefault(testCase.path(STATUS).path(ID), "");
    }

    // A page that does not say whether it is the last one is taken as the last.
    private static boolean hasMorePages(JsonNode page) {
        return page.has("isLast") && !page.path("isLast").asBoolean();
    }

    private JsonNode statusCatalog(String projectKey) {
        var url = "%s/statuses?projectKey=%s&statusType=TEST_CASE&maxResults=%d&startAt=0".formatted(baseUrl,
                URLEncoder.encode(projectKey, UTF_8), MAX_STATUSES);
        var statuses = readJson(send(authorized(url, readTimeout).GET().build(), callPolicy).body(), JsonNode.class).path(VALUES);
        LOG.debug("Found {} statuses", statuses.size());
        return statuses;
    }

    private JsonNode testCaseStatusIdOf(String projectKey, String statusName) {
        var statuses = statusCatalog(projectKey);
        var wantedName = statusName.toLowerCase(Locale.ROOT);
        return StreamSupport.stream(statuses.spliterator(), false)
                .filter(status -> status.path("name").asText().toLowerCase(Locale.ROOT).equals(wantedName))
                .filter(status -> !status.path("archived").asBoolean())
                .findFirst()
                .map(status -> status.path(ID))
                .filter(id -> !id.isMissingNode() && !id.isNull())
                .orElseThrow(() -> new IllegalArgumentException("Status '%s' is not a valid test case status.".formatted(statusName)));
    }

    private ObjectNode readTestCase(String testCaseUrl) {
        return readTestCase(testCaseUrl, callPolicy);
    }

    private ObjectNode readTestCase(String testCaseUrl, HttpCallPolicy policy) {
        if (readJson(send(authorized(testCaseUrl).GET().build(), policy).body(), JsonNode.class) instanceof ObjectNode testCase) {
            return testCase;
        }
        throw new IllegalStateException("Zephyr answered with no test case object for %s".formatted(testCaseUrl));
    }

    private void update(String testCaseUrl, ObjectNode testCase) {
        LOG.debug("Updating test case using {}.", testCaseUrl);
        send(putJson(authorized(testCaseUrl), testCase).build(), callPolicy);
    }

    private String testCaseUrl(String testCaseKey) {
        return "%s/testcases/%s".formatted(baseUrl, pathSegment(testCaseKey));
    }

    private static TestSteps stepsOf(List<TestStep> steps) {
        return new TestSteps(steps.stream().map(step -> new InlineStep(new StepContent(step.stepDescription(),
                requireNonNullElse(step.expectedResults(), "").replace("\n", LINE_BREAK),
                String.join(LINE_BREAK, requireNonNullElse(step.testData(), List.of())).replace("\n", ""))))
                .toList());
    }

    private HttpRequest.Builder authorized(String url) {
        return authorized(url, TIMEOUT);
    }

    private HttpRequest.Builder authorized(String url, Duration timeout) {
        return request(url, timeout).header(AUTHORIZATION, authorization);
    }

    @JsonInclude(NON_NULL)
    private record IssueLink(long issueId, @Nullable String type) {
    }

    private record TestCaseCreation(@NotNull String projectKey, @NotNull String name, @NotNull String objective,
                                    @Nullable String precondition) {
    }

    private record TestSteps(@NotNull String mode, @NotNull List<InlineStep> items) {
        TestSteps(List<InlineStep> items) {
            this("OVERWRITE", items);
        }
    }

    private record InlineStep(@NotNull StepContent inline) {
    }

    private record StepContent(@NotNull String description, @NotNull String expectedResult, @NotNull String testData) {
    }

    private record TestCycle(@NotNull String projectKey, @NotNull String name, @NotNull String statusName) {
    }

    @JsonInclude(NON_NULL)
    private record TestExecution(@NotNull String projectKey, @NotNull String testCaseKey, @NotNull String testCycleKey,
                                 @NotNull String statusName, @NotNull String comment, @NotNull List<ScriptResult> testScriptResults,
                                 @Nullable String actualStartDate, @Nullable String actualEndDate) {
    }

    @JsonInclude(NON_NULL)
    private record ScriptResult(@NotNull String statusName, @NotNull String actualResult, @Nullable String actualStartDate,
                                @Nullable String actualEndDate) {
    }

    // The incident's id goes out as a number and a duplicate's as the text Jira gave for it.
    private record ExecutionLink(@NotNull Object issueId) {
    }
}
