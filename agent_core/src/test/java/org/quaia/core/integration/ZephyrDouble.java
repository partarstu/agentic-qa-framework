// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder.responseDefinition;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.request;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;

/**
 * The Zephyr Scale Cloud API: it stores the test cases created or stored through it with their steps and every update written back,
 * lists them on one page, links no issue to a test case yet, records every issue link, test cycle, test execution and execution link.
 */
public final class ZephyrDouble extends WireMockDouble {
    private static final String LINKS_PATH = "/testcases/[^/]+/links";
    private static final String ISSUE_LINKS_PATH = "/testcases/([^/]+)/links/issues";
    private static final Pattern ISSUE_LINKS = Pattern.compile(ISSUE_LINKS_PATH);
    private static final String TEST_CASES_PATH = "/testcases";
    private static final String TEST_CASE_PATH = "/testcases/([^/]+)";
    private static final String TEST_STEPS_PATH = "/testcases/([^/]+)/teststeps";
    private static final String TEST_CYCLES_PATH = "/testcycles";
    private static final String TEST_EXECUTIONS_PATH = "/testexecutions";
    private static final String EXECUTION_LINKS_PATH = "/testexecutions/([^/]+)/links/issues";
    private static final Pattern EXECUTION_LINKS = Pattern.compile(EXECUTION_LINKS_PATH);
    private static final Map<Integer, String> STATUS_NAMES_BY_ID = Map.of(1, "Draft", 2, "Approved", 3, "Review Complete");
    private static final String PROJECT_PATH = "/projects/[^/]+";
    private static final int CREATED = 201;
    private static final int NOT_FOUND = 404;
    private static final int SEEDED_PRIORITY = 1;

    private final TestCaseStore store;
    private final List<StubMapping> seededStubs = new CopyOnWriteArrayList<>();

    /** One issue link as it reached Zephyr: the test case it was posted for and its body. */
    public record IssueLink(@NotNull String testCaseKey, @NotNull JsonNode body) {
    }

    /** A stored test case as the last write left it, with its status resolved to its name. */
    public record TestCase(@NotNull String key, @NotNull String name, @NotNull String precondition, @NotNull List<Step> steps,
                           @NotNull List<String> labels, @NotNull String statusName, @NotNull String reviewComments) {
    }

    /** A test step as it was posted inline. */
    public record Step(@NotNull String description, @NotNull String expectedResult, @NotNull String testData) {
    }

    /** A test cycle as it was created, with the key the double gave it. */
    public record TestCycle(@NotNull String key, @NotNull JsonNode body) {
    }

    /** A test execution as it was created, with the id the double gave it. */
    public record TestExecution(@NotNull String id, @NotNull JsonNode body) {
    }

    /** One issue link of a test execution as it reached Zephyr: the execution it was posted for and its body. */
    public record ExecutionIssueLink(@NotNull String executionId, @NotNull JsonNode body) {
    }

    public ZephyrDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose services reach Zephyr at a fixed address. */
    public ZephyrDouble(int port) {
        this(port, new TestCaseStore());
    }

    private ZephyrDouble(int port, TestCaseStore store) {
        super(port, store);
        this.store = store;
        server.stubFor(get(urlPathMatching(LINKS_PATH)).willReturn(okJson("{\"issues\": [], \"webLinks\": []}")));
        server.stubFor(post(urlPathMatching(ISSUE_LINKS_PATH)).willReturn(okJson("{\"id\": 1}").withStatus(CREATED)));
        server.stubFor(get(urlPathEqualTo("/statuses")).willReturn(okJson(statusCatalog(STATUS_NAMES_BY_ID))));
        server.stubFor(post(urlPathEqualTo(TEST_CASES_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(get(urlPathEqualTo(TEST_CASES_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(post(urlPathMatching(TEST_STEPS_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(get(urlPathMatching(TEST_STEPS_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(get(urlPathMatching(TEST_CASE_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(put(urlPathMatching(TEST_CASE_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(post(urlPathEqualTo(TEST_CYCLES_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(post(urlPathEqualTo(TEST_EXECUTIONS_PATH)).willReturn(aResponse().withTransformers(TestCaseStore.NAME)));
        server.stubFor(post(urlPathMatching(EXECUTION_LINKS_PATH)).willReturn(okJson("{}").withStatus(CREATED)));
        server.stubFor(get(urlPathMatching(PROJECT_PATH)).willReturn(okJson("{\"id\": 10000, \"jiraProjectId\": 10000, \"enabled\": true}")));
    }

    /** From now on a read of the project answers 404, as in a Zephyr without that project. */
    public void removeProject(@NotNull String projectKey) {
        var notFound = aResponse().withStatus(NOT_FOUND).withHeader("Content-Type", "application/json")
                .withBody("{\"errorCode\": 404, \"message\": \"Project not found.\"}");
        seededStubs.add(server.stubFor(get(urlPathEqualTo("/projects/%s".formatted(projectKey))).atPriority(SEEDED_PRIORITY)
                .willReturn(notFound)));
    }

    /** Stores a test case as Zephyr reads it back, its inline steps under {@code steps}; listings and reads find it from now on. */
    public void storeTestCase(@NotNull JsonNode testCase) {
        store.put(testCase.deepCopy());
    }

    /** Forgets every test case, test cycle and test execution, stored or created. */
    public void clearStore() {
        store.clear();
    }

    /** From now on a read of the test case's links lists these Jira issue IDs, as coverage links, in their order. */
    public void linkIssues(@NotNull String testCaseKey, @NotNull List<Long> issueIds) {
        var links = instance.objectNode();
        var issues = links.putArray("issues");
        issueIds.forEach(issueId -> issues.addObject().put("issueId", issueId).put("type", "COVERAGE"));
        links.putArray("webLinks");
        server.stubFor(get(urlPathEqualTo("/testcases/%s/links".formatted(testCaseKey))).atPriority(1).willReturn(okJson(links.toString())));
    }

    /** From now on every read of the links of a test case fails with the status. */
    public void failLinkReads(int status) {
        server.stubFor(get(urlPathMatching(LINKS_PATH)).willReturn(aResponse().withStatus(status)));
    }

    /** From now on every issue link posted fails with the status, and is still recorded. */
    public void failIssueLinks(int status) {
        server.stubFor(post(urlPathMatching(ISSUE_LINKS_PATH)).willReturn(aResponse().withStatus(status)));
    }

    /**
     * From now on the next {@code times} requests of the method to a path that matches the regex fail, every one when {@code times} is
     * negative: with the status and a message, or by a reset connection when the status is 0.
     */
    public void failRequests(@NotNull String method, @NotNull String pathRegex, int status, int times) {
        var failure = status == 0 ? aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)
                : aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                .withBody(instance.objectNode().put("message", "Seeded failure %d".formatted(status)).toString());
        if (times < 0) {
            seededStubs.add(server.stubFor(request(method, urlPathMatching(pathRegex)).atPriority(SEEDED_PRIORITY).willReturn(failure)));
            return;
        }
        var scenario = "failure-%s".formatted(UUID.randomUUID());
        for (int failed = 0; failed < times; failed++) {
            var state = failed == 0 ? STARTED : "failed %d".formatted(failed);
            seededStubs.add(server.stubFor(request(method, urlPathMatching(pathRegex)).atPriority(SEEDED_PRIORITY).inScenario(scenario)
                    .whenScenarioStateIs(state).willSetStateTo("failed %d".formatted(failed + 1)).willReturn(failure)));
        }
    }

    /** From now on every request of the method to a path that matches the regex is answered as usual, but only after the delay. */
    public void delayRequests(@NotNull String method, @NotNull String pathRegex, int delayMillis) {
        seededStubs.add(server.stubFor(request(method, urlPathMatching(pathRegex)).atPriority(SEEDED_PRIORITY)
                .willReturn(aResponse().withTransformers(TestCaseStore.NAME).withFixedDelay(delayMillis))));
    }

    /** From now on the test cases created have no "Review Comments" field, as in a Zephyr where nobody added it. */
    public void createWithoutReviewCommentsField() {
        store.withoutReviewCommentsField(true);
    }

    /** From now on the project's test case statuses lack the one of the name. */
    public void removeStatus(@NotNull String statusName) {
        var statuses = new TreeMap<>(STATUS_NAMES_BY_ID);
        statuses.values().removeIf(statusName::equals);
        var catalog = okJson(statusCatalog(statuses));
        seededStubs.add(server.stubFor(get(urlPathEqualTo("/statuses")).atPriority(SEEDED_PRIORITY).willReturn(catalog)));
    }

    /**
     * Writes the text into the "Review Comments" field of the stored test case.
     *
     * @throws IllegalArgumentException when no test case of the key is stored
     */
    public void writeReviewComments(@NotNull String testCaseKey, @NotNull String reviewComments) {
        store.writeReviewComments(testCaseKey, reviewComments);
    }

    /** Takes back every failure, missing field and missing status seeded since the double started or this was last called. */
    public void clearSeededFaults() {
        seededStubs.forEach(server::removeStub);
        seededStubs.clear();
        server.resetScenarios();
        store.withoutReviewCommentsField(false);
    }

    /** Every request that writes, as its method and path, in the order they arrived. */
    public @NotNull List<String> writes() {
        return requests(anyRequestedFor(anyUrl())).stream()
                .filter(request -> !RequestMethod.GET.equals(request.getMethod()))
                .map(request -> "%s %s".formatted(request.getMethod(), request.getUrl().split("\\?", 2)[0]))
                .toList();
    }

    /** Every issue link posted, in the order they arrived. */
    public @NotNull List<IssueLink> issueLinks() {
        return requests(postRequestedFor(urlPathMatching(ISSUE_LINKS_PATH))).stream().map(ZephyrDouble::issueLinkOf).toList();
    }

    /** Every test case created through the double, in the order of creation, as the last write left it. */
    public @NotNull List<TestCase> testCases() {
        return store.snapshot().stream().map(ZephyrDouble::testCaseOf).toList();
    }

    /** Every test case of the double, stored or created, as Zephyr reads it back, in the order it first came. */
    public @NotNull List<JsonNode> storedTestCases() {
        return store.snapshot();
    }

    /** The number of test cases created, the same one created twice counted twice. */
    public int creationCount() {
        return requests(postRequestedFor(urlPathEqualTo(TEST_CASES_PATH))).size();
    }

    /** Every test cycle created, in the order of creation. */
    public @NotNull List<TestCycle> testCycles() {
        return store.cycles();
    }

    /** Every test execution created, in the order of creation. */
    public @NotNull List<TestExecution> testExecutions() {
        return store.executions();
    }

    /** Every issue link of a test execution posted, in the order they arrived. */
    public @NotNull List<ExecutionIssueLink> executionIssueLinks() {
        return requests(postRequestedFor(urlPathMatching(EXECUTION_LINKS_PATH))).stream()
                .map(request -> {
                    var matcher = EXECUTION_LINKS.matcher(request.getUrl());
                    if (!matcher.matches()) {
                        throw new IllegalStateException("Not an execution issue link URL: %s".formatted(request.getUrl()));
                    }
                    return new ExecutionIssueLink(matcher.group(1), bodyOf(request));
                })
                .toList();
    }

    private static IssueLink issueLinkOf(LoggedRequest request) {
        var matcher = ISSUE_LINKS.matcher(request.getUrl());
        if (!matcher.matches()) {
            throw new IllegalStateException("Not an issue link URL: %s".formatted(request.getUrl()));
        }
        return new IssueLink(matcher.group(1), bodyOf(request));
    }

    private static TestCase testCaseOf(JsonNode stored) {
        var steps = stored.path("steps").valueStream()
                .map(step -> new Step(step.path("description").asText(), step.path("expectedResult").asText(),
                        step.path("testData").asText()))
                .toList();
        var labels = stored.path("labels").valueStream().map(JsonNode::asText).toList();
        var statusName = STATUS_NAMES_BY_ID.getOrDefault(stored.path("status").path("id").asInt(), "");
        // A missing or null text reads as empty, never as "null".
        return new TestCase(stored.path("key").asText(""), stored.path("name").asText(""), stored.path("precondition").asText(""), steps,
                labels, statusName, stored.path("customFields").path("Review Comments").asText(""));
    }

    private static String statusCatalog(Map<Integer, String> statusNamesById) {
        var values = instance.arrayNode();
        for (var status : new TreeMap<>(statusNamesById).entrySet()) {
            values.addObject().put("id", status.getKey()).put("name", status.getValue()).put("archived", false);
        }
        return instance.objectNode().put("maxResults", values.size()).put("startAt", 0).put("total", values.size()).put("isLast", true)
                .set("values", values).toString();
    }

    /** The test cases of the double, keyed by their key: created, given their steps, read and written back. */
    private static final class TestCaseStore implements ResponseDefinitionTransformerV2 {
        static final String NAME = "zephyr-test-cases";
        private static final Pattern TEST_CASE = Pattern.compile(TEST_CASE_PATH);
        private static final Pattern TEST_STEPS = Pattern.compile(TEST_STEPS_PATH);
        private static final int FIRST_ID = 1000;
        private static final int DRAFT_STATUS_ID = 1;
        private static final int NOT_FOUND = 404;

        private static final int FIRST_CYCLE_ID = 5000;
        private static final int FIRST_EXECUTION_ID = 6000;

        private final Map<String, ObjectNode> testCases = new LinkedHashMap<>();
        private final List<TestCycle> cycles = new ArrayList<>();
        private final List<TestExecution> executions = new ArrayList<>();
        private boolean withoutReviewCommentsField;

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        // The answer is built anew, so a delay its stub sets is carried over to it.
        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            var answer = answer(serveEvent);
            var delay = serveEvent.getResponseDefinition().getFixedDelayMilliseconds();
            return delay == null ? answer : ResponseDefinitionBuilder.like(answer).withFixedDelay(delay).build();
        }

        private synchronized ResponseDefinition answer(ServeEvent serveEvent) {
            var request = serveEvent.getRequest();
            var path = request.getUrl().split("\\?", 2)[0];
            boolean isRead = RequestMethod.GET.equals(request.getMethod());
            if (path.equals(TEST_CYCLES_PATH)) {
                return createCycle(bodyOf(request));
            }
            if (path.equals(TEST_EXECUTIONS_PATH)) {
                return createExecution(bodyOf(request));
            }
            if (path.equals(TEST_CASES_PATH)) {
                return isRead ? page(testCases.values()) : create(bodyOf(request));
            }
            var steps = TEST_STEPS.matcher(path);
            if (steps.matches()) {
                return isRead ? stepsOf(steps.group(1)) : setSteps(steps.group(1), bodyOf(request));
            }
            var testCase = TEST_CASE.matcher(path);
            if (!testCase.matches() || !testCases.containsKey(testCase.group(1))) {
                return responseDefinition().withStatus(NOT_FOUND).build();
            }
            if (RequestMethod.PUT.equals(request.getMethod())) {
                testCases.put(testCase.group(1), (ObjectNode) bodyOf(request));
                return responseDefinition().withStatus(200).withBody("{}").build();
            }
            return json(testCases.get(testCase.group(1)));
        }

        synchronized List<JsonNode> snapshot() {
            return testCases.values().stream().<JsonNode>map(ObjectNode::deepCopy).toList();
        }

        synchronized void put(JsonNode testCase) {
            testCases.put(testCase.path("key").asText(), (ObjectNode) testCase);
        }

        synchronized void withoutReviewCommentsField(boolean withoutReviewCommentsField) {
            this.withoutReviewCommentsField = withoutReviewCommentsField;
        }

        synchronized void writeReviewComments(String key, String reviewComments) {
            var testCase = testCases.get(key);
            if (testCase == null) {
                throw new IllegalArgumentException("No test case %s is stored".formatted(key));
            }
            var customFields = testCase.path("customFields") instanceof ObjectNode fields ? fields : testCase.putObject("customFields");
            customFields.put("Review Comments", reviewComments);
        }

        synchronized void clear() {
            testCases.clear();
            cycles.clear();
            executions.clear();
        }

        synchronized List<TestCycle> cycles() {
            return List.copyOf(cycles);
        }

        synchronized List<TestExecution> executions() {
            return List.copyOf(executions);
        }

        private ResponseDefinition createCycle(JsonNode creation) {
            var number = cycles.size() + 1;
            var key = "%s-C%d".formatted(creation.path("projectKey").asText(), number);
            cycles.add(new TestCycle(key, creation));
            return created(instance.objectNode().put("key", key).put("id", FIRST_CYCLE_ID + number));
        }

        private ResponseDefinition createExecution(JsonNode creation) {
            var id = FIRST_EXECUTION_ID + executions.size() + 1;
            executions.add(new TestExecution(String.valueOf(id), creation));
            return created(instance.objectNode().put("id", id));
        }

        private static ResponseDefinition created(JsonNode body) {
            return responseDefinition().withStatus(CREATED).withHeader("Content-Type", "application/json").withBody(body.toString())
                    .build();
        }

        private static ResponseDefinition page(Collection<? extends JsonNode> values) {
            var page = instance.objectNode().put("maxResults", values.size()).put("startAt", 0).put("total", values.size())
                    .put("isLast", true);
            page.putArray("values").addAll(values);
            return json(page);
        }

        private ResponseDefinition stepsOf(String key) {
            var testCase = testCases.get(key);
            if (testCase == null) {
                return responseDefinition().withStatus(NOT_FOUND).build();
            }
            var steps = new ArrayList<JsonNode>();
            var id = 0;
            for (var step : testCase.path("steps")) {
                // The real Zephyr answers each step with both of its kinds, the one it does not use being null.
                steps.add(instance.objectNode().put("id", ++id).<ObjectNode>set("inline", step).putNull("testCase"));
            }
            return page(steps);
        }

        // A seeded test case keeps its own key, so the next number is the first one no stored test case has.
        private ResponseDefinition create(JsonNode creation) {
            var number = testCases.size();
            String key;
            do {
                key = "%s-T%d".formatted(creation.path("projectKey").asText(), ++number);
            } while (testCases.containsKey(key));
            var testCase = instance.objectNode()
                    .put("key", key)
                    .put("id", FIRST_ID + number)
                    .put("name", creation.path("name").asText())
                    .put("objective", creation.path("objective").asText())
                    .put("precondition", creation.path("precondition").asText(null));
            testCase.putArray("labels");
            testCase.putObject("status").put("id", DRAFT_STATUS_ID);
            var customFields = testCase.putObject("customFields");
            if (!withoutReviewCommentsField) {
                customFields.put("Review Comments", "");
            }
            testCase.putArray("steps");
            testCases.put(key, testCase);
            return responseDefinition().withStatus(CREATED).withHeader("Content-Type", "application/json")
                    .withBody(instance.objectNode().put("key", key).put("id", FIRST_ID + number).toString()).build();
        }

        private ResponseDefinition setSteps(String key, JsonNode stepsRequest) {
            var testCase = testCases.get(key);
            if (testCase == null) {
                return responseDefinition().withStatus(NOT_FOUND).build();
            }
            var steps = testCase.putArray("steps");
            for (var item : stepsRequest.path("items")) {
                steps.add(item.path("inline"));
            }
            return responseDefinition().withStatus(CREATED).withBody("{}").build();
        }

        private static ResponseDefinition json(JsonNode body) {
            return responseDefinition().withStatus(200).withHeader("Content-Type", "application/json").withBody(body.toString()).build();
        }
    }
}
