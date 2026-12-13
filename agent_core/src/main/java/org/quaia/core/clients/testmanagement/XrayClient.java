// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.jira.JiraComments;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.jira.JiraRestClient.FieldDefinition;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;
import org.quaia.core.utils.IsoTimestamps;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static io.javalin.http.Header.AUTHORIZATION;
import static java.util.Comparator.naturalOrder;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;
import static org.quaia.core.clients.HttpCalls.postJson;
import static org.quaia.core.clients.HttpCalls.readJson;
import static org.quaia.core.clients.HttpCalls.request;
import static org.quaia.core.clients.HttpCalls.send;
import static org.quaia.core.clients.jira.JiraRestClient.IssueKeySource.CALLER;
import static org.quaia.core.clients.testmanagement.RequiredSettings.notConfigured;
import static org.quaia.core.clients.testmanagement.TestCaseJson.arrayOrEmpty;
import static org.quaia.core.clients.testmanagement.TestCaseJson.objectOrMissing;
import static org.quaia.core.clients.testmanagement.TestCaseJson.requiredObject;
import static org.quaia.core.clients.testmanagement.TestCaseJson.requiredText;
import static org.quaia.core.clients.testmanagement.TestCaseJson.textOrEmpty;
import static org.quaia.core.clients.testmanagement.TestCaseJson.texts;

/**
 * The client of Xray Cloud, whose test cases are Jira issues of the type {@code Test}: they are created, commented, labelled and moved
 * through the Jira REST API, and their steps written through Xray's GraphQL API.
 */
public final class XrayClient implements TestManagementClient {
    private static final Logger LOG = LoggerFactory.getLogger(XrayClient.class);
    static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final String TEST_ISSUE_TYPE = "Test";
    // Xray names its coverage link type "Test" or "Tests" and an administrator may rename it, so it is found by its descriptions.
    static final String COVERAGE_OUTWARD = "tests";
    static final String COVERAGE_INWARD = "is tested by";
    private static final HttpCallPolicy CALL_POLICY = HttpCallPolicy.noRetries("Xray API");
    // The GraphQL API rejects a larger page.
    private static final int TESTS_PAGE_LIMIT = 100;
    private static final String SYSTEM = "Xray";
    private static final String JIRA = "jira";
    private static final String KEY = "key";
    private static final String INWARD_ISSUE = "inwardIssue";
    private static final String OUTWARD_ISSUE = "outwardIssue";
    private static final Pattern NUMERIC_ID = Pattern.compile("\\d+");
    private static final String RESULTS = "results";
    private static final String TEST_PLAN_ISSUE_TYPE = "Test Plan";
    private static final String PASS = "PASS";
    private static final String FAIL = "FAIL";
    private static final String INCIDENT_SEPARATOR = "\n\n";
    private static final int NO_CONTENT = 204;
    private static final String TESTS_QUERY = """
            query getTests($jql: String!, $limit: Int!, $start: Int!) {
                getTests(jql: $jql, limit: $limit, start: $start) {
                    total
                    results {
                        issueId
                        steps {
                            id
                            action
                            data
                            result
                        }
                        dataset {
                            parameters {
                                name
                            }
                            rows {
                                order
                                Values
                            }
                        }
                        jira(fields: ["summary", "labels", "parent", "status", "%s"])
                    }
                }
            }""";
    private static final String UPDATE_STEPS_MUTATION = """
            mutation updateTestSteps($issueId: String!, $steps: [TestStepInput!]!) {
                updateTest(issueId: $issueId, test: {steps: {update: $steps}}) {
                    test {
                        issueId
                    }
                    warnings
                }
            }""";
    private static final String CREATE_TEST_PLAN_MUTATION = """
            mutation CreateTestPlan($testPlan: TestPlanInput!) {
                createTestPlan(testPlan: $testPlan) {
                    testPlan {
                        issueId
                        jira(fields: ["key"])
                    }
                    warnings
                }
            }""";

    private final JiraRestClient jira;
    private final String xrayUrl;
    private final String clientId;
    private final String clientSecret;
    private final String preconditionsFieldId;

    XrayClient(@NotNull AgentConfig config) {
        this.xrayUrl = config.testManagement().xrayBaseUrl().orElseThrow(() -> notConfigured("XRAY_BASE_URL"));
        this.clientId = config.testManagement().xrayClientId().orElseThrow(() -> notConfigured("XRAY_CLIENT_ID"));
        this.clientSecret = config.testManagement().xrayClientSecret().orElseThrow(() -> notConfigured("XRAY_CLIENT_SECRET"));
        this.preconditionsFieldId = config.testManagement().xrayPreconditionsFieldId();
        config.jira().url().orElseThrow(() -> notConfigured("JIRA_URL"));
        config.jira().username().orElseThrow(() -> notConfigured("JIRA_USERNAME"));
        config.jira().apiToken().orElseThrow(() -> notConfigured("JIRA_API_TOKEN"));
        this.jira = new JiraRestClient(config.jira(), new DocumentConversionClient(config));
        LOG.debug("Xray Base URL: {}", xrayUrl);
    }

    @Override
    public @NotNull List<Long> fetchLinkedIssueIds(@NotNull String testCaseKey) {
        LOG.info("Fetching linked issues for test case {}", testCaseKey);
        return jira.issueLinks(testCaseKey, TIMEOUT).stream()
                .map(link -> link.has(INWARD_ISSUE) ? link.path(INWARD_ISSUE) : link.path(OUTWARD_ISSUE))
                .map(issue -> issue.path("id").asText())
                .filter(id -> NUMERIC_ID.matcher(id).matches())
                .map(Long::parseLong)
                .toList();
    }

    @Override
    public void linkIssueToTestCase(@NotNull String testCaseKey, long issueId, @NotNull String linkType) {
        LOG.info("Linking issue {} to test case {} with type {}", issueId, testCaseKey, linkType);
        jira.linkIssues(linkType, testCaseKey, issueId, TIMEOUT);
    }

    @Override
    public @NotNull Optional<String> createTestCase(@NotNull NewTestCase testCase, @NotNull String projectKey) {
        LOG.info("Creating test case '{}' in project {}", testCase.name(), projectKey);
        var preconditions = requireNonNullElse(testCase.preconditions(), "");
        var textFields = preconditions.isBlank() || preconditionsFieldId.isBlank()
                ? Map.<FieldDefinition, String>of()
                : Map.of(preconditionsField(), preconditions);
        var created = jira.createIssue(projectKey, TEST_ISSUE_TYPE, testCase.name(), testCase.summary(), textFields, TIMEOUT);
        if (created.isEmpty()) {
            LOG.warn("Jira created no issue for test case '{}'", testCase.name());
            return Optional.empty();
        }
        LOG.info("Created test case {}", created.get().key());
        return Optional.of(created.get().key());
    }

    @Override
    public void addSteps(@NotNull String testCaseKey, @NotNull List<TestStep> steps) {
        LOG.info("Adding {} steps to test case {}", steps.size(), testCaseKey);
        var stepInputs = steps.stream().map(step -> new StepInput(step.stepDescription(),
                String.join("\n", requireNonNullElse(step.testData(), List.of())), step.expectedResults())).toList();
        graphQl(new GraphQlRequest(UPDATE_STEPS_MUTATION, new StepsUpdate(jira.issueId(testCaseKey, TIMEOUT), stepInputs)));
    }

    @Override
    public void linkStory(@NotNull String testCaseKey, long storyIssueId) {
        var linkType = jira.linkTypeName(COVERAGE_OUTWARD, COVERAGE_INWARD, TIMEOUT).orElseThrow(() -> new IllegalStateException(
                "Jira has no Xray test coverage link type ('%s' / '%s')".formatted(COVERAGE_OUTWARD, COVERAGE_INWARD)));
        linkIssueToTestCase(testCaseKey, storyIssueId, linkType);
    }

    @Override
    public @NotNull List<String> reviewCommentParts(@NotNull String comment) {
        return JiraComments.parts(comment, JiraComments.MAX_LENGTH);
    }

    @Override
    public void addReviewComment(@NotNull String testCaseKey, @NotNull String comment) {
        LOG.info("Adding comment to test case {}", testCaseKey);
        jira.addComment(testCaseKey, CALLER, comment);
    }

    private FieldDefinition preconditionsField() {
        return jira.field(preconditionsFieldId, TIMEOUT).orElseThrow(() -> new IllegalStateException(
                "Jira has no field '%s' for the preconditions of an Xray test".formatted(preconditionsFieldId)));
    }

    @Override
    public void addLabels(@NotNull String testCaseKey, @NotNull List<String> labels) {
        LOG.info("Adding labels {} to test case {}", labels, testCaseKey);
        jira.addLabels(testCaseKey, labels, TIMEOUT);
    }

    @Override
    public void changeStatus(@NotNull String projectKey, @NotNull String testCaseKey, @NotNull String statusName) {
        LOG.info("Changing status of {} to {}", testCaseKey, statusName);
        jira.transitionTo(testCaseKey, statusName, TIMEOUT);
    }

    @Override
    public boolean hasProject(@NotNull String projectKey) {
        return jira.hasProject(projectKey, TIMEOUT);
    }

    @Override
    public @NotNull List<ListedTestCase> listTestCases(@NotNull String projectKey) {
        var jql = "project = %s".formatted(jqlText(projectKey));
        var tests = new ArrayList<JsonNode>();
        while (true) {
            var page = testsPage(jql, tests.size());
            var results = arrayOrEmpty(page, RESULTS, SYSTEM);
            tests.addAll(results);
            if (results.isEmpty() || tests.size() >= page.path("total").asInt(0)) {
                break;
            }
        }
        LOG.info("Listed {} test case(s) of project {}", tests.size(), projectKey);
        return tests.stream().map(this::listedTestCaseOf).toList();
    }

    @Override
    public @NotNull List<StoredTestCase> readyForExecution(@NotNull String projectKey, @NotNull List<String> labels) {
        var labelTexts = labels.stream().map(XrayClient::jqlText).collect(joining(", "));
        LOG.info("Fetching test cases with labels {} for project {}", labels, projectKey);
        return testsOf("project = %s AND labels in (%s)".formatted(jqlText(projectKey), labelTexts));
    }

    @Override
    public @NotNull StoredTestCase testCaseByKey(@NotNull String testCaseKey) {
        LOG.info("Fetching test case {}", testCaseKey);
        var testCases = testsOf("issue = %s".formatted(jqlText(testCaseKey)));
        if (testCases.isEmpty()) {
            throw new TestCaseNotFoundException(testCaseKey, null);
        }
        return testCases.getFirst();
    }

    @Override
    public @NotNull Optional<String> createTestPlan(@NotNull String projectKey, @NotNull String name) {
        LOG.info("Creating test plan '{}' in project {}", name, projectKey);
        var fields = new TestPlanFields(new ProjectReference(projectKey), name, new IssueType(TEST_PLAN_ISSUE_TYPE), "");
        var creation = new TestPlanCreation(new TestPlanInput(new IssueInput(fields)));
        var answer = graphQl(new GraphQlRequest(CREATE_TEST_PLAN_MUTATION, creation));
        var key = testPlanKeyOf(answer);
        LOG.info("Successfully created test plan with key: {}", key.orElse(null));
        return key;
    }

    @Override
    public void createTestExecutions(@NotNull List<TestCaseRun> results, @NotNull String projectKey, @NotNull String testPlanKey) {
        LOG.info("Creating test execution for test plan {}", testPlanKey);
        var runsByTestCase = results.stream().collect(groupingBy(TestCaseRun::testCaseKey, LinkedHashMap::new, toList()));
        var tests = runsByTestCase.values().stream().map(XrayClient::executedTestOf).toList();
        var summary = "Execution of automated tests for Test Plan %s".formatted(testPlanKey);
        var info = new ExecutionInfo(summary, new ProjectReference(projectKey), testPlanKey, earliestStartOf(results), latestEndOf(results));
        var request = postJson(request("%s/api/v2/import/execution".formatted(xrayUrl), TIMEOUT), new ExecutionImport(info, tests))
                .header(AUTHORIZATION, bearerAuthorization(token()))
                .build();
        var response = send(request, CALL_POLICY);
        // An answer that is no JSON fails the upload, as an unexpected answer of the import endpoint is no confirmation.
        if (response.statusCode() != NO_CONTENT) {
            readJson(response.body(), JsonNode.class);
        }
    }

    private List<StoredTestCase> testsOf(String jql) {
        return arrayOrEmpty(testsPage(jql, 0), RESULTS, SYSTEM).stream().map(this::storedTestCaseOf).toList();
    }

    private JsonNode testsPage(String jql, int start) {
        var query = TESTS_QUERY.formatted(preconditionsFieldId);
        var answer = requiredObject(graphQl(new GraphQlRequest(query, new TestsPage(jql, TESTS_PAGE_LIMIT, start))), "page", SYSTEM);
        return objectOrMissing(objectOrMissing(answer, "data", SYSTEM), "getTests", SYSTEM);
    }

    private ListedTestCase listedTestCaseOf(JsonNode test) {
        var status = textOrEmpty(objectOrMissing(test, JIRA, SYSTEM).path("status"), "name");
        return new ListedTestCase(storedTestCaseOf(test), status);
    }

    private StoredTestCase storedTestCaseOf(JsonNode test) {
        var fields = objectOrMissing(test, JIRA, SYSTEM);
        var summary = textOrEmpty(fields, "summary");
        var steps = new ArrayList<TestStep>();
        for (var step : arrayOrEmpty(test, "steps", SYSTEM)) {
            steps.add(new TestStep(requiredText(step, "action", SYSTEM), List.of(requiredText(step, "data", SYSTEM)),
                    requiredText(step, "result", SYSTEM)));
        }
        var preconditions = fields.has(preconditionsFieldId) ? fields.get(preconditionsFieldId).textValue() : "";
        return new StoredTestCase(requiredText(test, "issueId", SYSTEM), texts(fields, "labels", SYSTEM), summary, summary, "",
                preconditions, steps, objectOrMissing(fields, "parent", SYSTEM).path("key").textValue(), dataTableOf(test));
    }

    // A dataset row holds one value per parameter, in the order of the parameters.
    private static List<List<DataEntry>> dataTableOf(JsonNode test) {
        var dataset = objectOrMissing(test, "dataset", SYSTEM);
        var names = arrayOrEmpty(dataset, "parameters", SYSTEM).stream().map(parameter -> requiredText(parameter, "name", SYSTEM))
                .toList();
        var rows = new ArrayList<>(arrayOrEmpty(dataset, "rows", SYSTEM));
        rows.sort(Comparator.comparingInt(row -> row.path("order").asInt()));
        return rows.stream().map(row -> rowOf(names, texts(row, "Values", SYSTEM))).toList();
    }

    private static List<DataEntry> rowOf(List<String> names, List<String> values) {
        if (values.size() != names.size()) {
            throw new IllegalStateException("Xray answered a dataset row of %d values for %d parameters".formatted(values.size(),
                    names.size()));
        }
        return IntStream.range(0, names.size()).mapToObj(index -> new DataEntry(names.get(index), values.get(index))).toList();
    }

    // A value is written as a quoted JQL string, so that no key or label can change the query around it.
    private static String jqlText(String value) {
        return "\"%s\"".formatted(value.replace("\\", "\\\\").replace("\"", "\\\""));
    }

    private static Optional<String> testPlanKeyOf(JsonNode answer) {
        var node = answer;
        for (var field : List.of("data", "createTestPlan", "testPlan", JIRA)) {
            node = node.path(field);
            if (!node.isObject()) {
                throw new IllegalStateException("Xray answered the test plan creation without its '%s'".formatted(field));
            }
        }
        if (!node.has(KEY)) {
            throw new IllegalStateException("Xray answered the test plan creation without its '%s'".formatted(KEY));
        }
        var key = node.get(KEY);
        var keyText = key.isNull() ? "" : key.asText();
        return keyText.isEmpty() ? Optional.empty() : Optional.of(keyText);
    }

    /** The runs of one test case: one run as it is, the runs of a data-driven test case as the iterations of one test run. */
    private static ExecutedTest executedTestOf(List<TestCaseRun> runs) {
        var first = runs.getFirst();
        var evidences = runs.stream().flatMap(run -> run.artifacts().stream())
                .map(file -> new Evidence(file.name(), Base64.getEncoder().encodeToString(file.content()), file.mediaType()))
                .toList();
        var start = earliestStartOf(runs);
        var finish = latestEndOf(runs);
        var failedRun = runs.stream().filter(run -> run.testExecutionStatus() != PASSED).findFirst();
        var status = failedRun.map(TestCaseRun::testExecutionStatus).orElse(PASSED).name();
        var comments = runs.stream().filter(run -> run.testExecutionStatus() != PASSED)
                .map(run -> ExecutionComments.of(run, INCIDENT_SEPARATOR)).toList();
        var comment = comments.isEmpty() ? null : String.join(INCIDENT_SEPARATOR, comments);
        if (first.dataRow().isEmpty()) {
            return new ExecutedTest(first.testCaseKey(), status, executedStepsOf(first), null, evidences, start, finish, comment);
        }
        var iterations = IntStream.range(0, runs.size()).mapToObj(index -> iterationOf(index + 1, runs.get(index))).toList();
        return new ExecutedTest(first.testCaseKey(), status, null, iterations, evidences, start, finish, comment);
    }

    private static Iteration iterationOf(int number, TestCaseRun run) {
        var parameters = run.dataRow().stream().map(entry -> new IterationParameter(entry.key(), entry.value())).toList();
        return new Iteration("Iteration %d".formatted(number), parameters, run.testExecutionStatus().name(), executedStepsOf(run));
    }

    private static List<ExecutedStep> executedStepsOf(TestCaseRun run) {
        return run.stepResults().stream().map(XrayClient::executedStepOf).toList();
    }

    private static @Nullable String earliestStartOf(List<TestCaseRun> runs) {
        return runs.stream().map(TestCaseRun::startTimestamp).filter(Objects::nonNull).min(naturalOrder()).map(IsoTimestamps::isoUtc)
                .orElse(null);
    }

    private static @Nullable String latestEndOf(List<TestCaseRun> runs) {
        return runs.stream().map(TestCaseRun::endTimestamp).filter(Objects::nonNull).max(naturalOrder()).map(IsoTimestamps::isoUtc)
                .orElse(null);
    }

    private static ExecutedStep executedStepOf(StepRun step) {
        return step.executionStatus() == SUCCESS
                ? new ExecutedStep(PASS, "", step.actualResults())
                : new ExecutedStep(FAIL, step.errorMessage(), step.actualResults());
    }

    private JsonNode graphQl(GraphQlRequest query) {
        var request = postJson(request(xrayUrl + "/api/v2/graphql", TIMEOUT), query)
                .header(AUTHORIZATION, bearerAuthorization(token()))
                .build();
        var answer = readJson(send(request, CALL_POLICY).body(), JsonNode.class);
        if (answer.has("errors")) {
            throw new IllegalStateException("GraphQL query failed: %s".formatted(answer.get("errors")));
        }
        return answer;
    }

    private String token() {
        var credentials = new Credentials(clientId, clientSecret);
        var answer = send(postJson(request(xrayUrl + "/api/v2/authenticate", TIMEOUT), credentials).build(), CALL_POLICY).body();
        return answer.strip().replace("\"", "");
    }

    private record GraphQlRequest(@NotNull String query, @NotNull GraphQlVariables variables) {
    }

    private sealed interface GraphQlVariables permits TestsPage, StepsUpdate, TestPlanCreation {
    }

    private record TestPlanCreation(@NotNull TestPlanInput testPlan) implements GraphQlVariables {
    }

    private record TestPlanInput(@NotNull IssueInput jira) {
    }

    private record IssueInput(@NotNull TestPlanFields fields) {
    }

    private record TestPlanFields(@NotNull ProjectReference project, @NotNull String summary, @NotNull IssueType issuetype,
                                  @NotNull String description) {
    }

    private record ProjectReference(@NotNull String key) {
    }

    private record IssueType(@NotNull String name) {
    }

    private record ExecutionImport(@NotNull ExecutionInfo info, @NotNull List<ExecutedTest> tests) {
    }

    @JsonInclude(NON_NULL)
    private record ExecutionInfo(@NotNull String summary, @NotNull ProjectReference project, @NotNull String testPlanKey,
                                 @Nullable String startDate, @Nullable String finishDate) {
    }

    @JsonInclude(NON_NULL)
    private record ExecutedTest(@NotNull String testKey, @NotNull String status, @Nullable List<ExecutedStep> steps,
                                @Nullable List<Iteration> iterations, @NotNull List<Evidence> evidences, @Nullable String start,
                                @Nullable String finish, @Nullable String comment) {
    }

    private record Iteration(@NotNull String name, @NotNull List<IterationParameter> parameters, @NotNull String status,
                             @NotNull List<ExecutedStep> steps) {
    }

    private record IterationParameter(@NotNull String name, @NotNull String value) {
    }

    private record ExecutedStep(@NotNull String status, @NotNull String comment, @NotNull String actualResults) {
    }

    private record Evidence(@NotNull String filename, @NotNull String data, @NotNull String contentType) {
    }

    private record TestsPage(@NotNull String jql, int limit, int start) implements GraphQlVariables {
    }

    private record StepsUpdate(@NotNull String issueId, @NotNull List<StepInput> steps) implements GraphQlVariables {
    }

    private record StepInput(@NotNull String action, @NotNull String data, @Nullable String result) {
    }

    record Credentials(@JsonProperty("client_id") @NotNull String clientId,
                       @JsonProperty("client_secret") @NotNull String clientSecret) {
        @Override
        public @NotNull String toString() {
            return "Credentials[clientId=%s]".formatted(clientId);
        }
    }
}
