// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.DocumentConversionSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.config.TestManagementSettings;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.FileArtifact;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;

import java.io.UncheckedIOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.noContent;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.unauthorized;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

class XrayClientTest {
    private static final String ISSUE_LINKS = "/rest/api/3/issue/KAN-T1?fields=issuelinks";
    private static final String BULK = "/rest/api/3/issue/bulk";
    private static final String ISSUE_LINK = "/rest/api/3/issueLink";
    private static final String ISSUE = "/rest/api/3/issue/KAN-T1";
    private static final String COMMENT = "/rest/api/3/issue/KAN-T1/comment";
    private static final String TRANSITIONS = "/rest/api/3/issue/KAN-T1/transitions";
    private static final String AUTHENTICATE = "/api/v2/authenticate";
    private static final String GRAPHQL = "/api/v2/graphql";
    private static final String STEPS_UPDATE = "updateTest(issueId: $issueId, test: {steps: {update: $steps}})";
    private static final String AUTHORIZATION = "Authorization";
    private static final String BASIC_AUTH = "Basic " + Base64.getEncoder().encodeToString("qa@example.com:jira-token".getBytes(UTF_8));

    private WireMockServer jira;
    private AgentConfig config;
    private final JiraSettings jiraSettings = mock(JiraSettings.class);
    private final TestManagementSettings testManagementSettings = mock(TestManagementSettings.class);

    @BeforeEach
    void setUp() {
        jira = new WireMockServer(wireMockConfig().dynamicPort());
        jira.start();
        config = mock(AgentConfig.class);
        lenient().when(config.jira()).thenReturn(jiraSettings);
        lenient().when(config.testManagement()).thenReturn(testManagementSettings);
        lenient().when(config.documentConversion())
                .thenReturn(new DocumentConversionSettings(Optional.empty(), Duration.ofSeconds(5), 0, 50));
        when(testManagementSettings.xrayBaseUrl()).thenReturn(Optional.of(jira.baseUrl()));
        when(testManagementSettings.xrayClientId()).thenReturn(Optional.of("client-id"));
        when(testManagementSettings.xrayClientSecret()).thenReturn(Optional.of("client-secret"));
        when(jiraSettings.url()).thenReturn(Optional.of(jira.baseUrl()));
        when(jiraSettings.username()).thenReturn(Optional.of("qa@example.com"));
        when(jiraSettings.apiToken()).thenReturn(Optional.of("jira-token"));
    }

    @AfterEach
    void stopJira() {
        jira.stop();
    }

    @Test
    void fetchLinkedIssueIds_shouldReturnTheIdOfTheIssueOnTheOtherEndOfEveryLink_withBasicAuthentication() {
        jira.stubFor(get(ISSUE_LINKS).willReturn(okJson("""
                {"key": "KAN-T1", "fields": {"issuelinks": [{"id": "1", "outwardIssue": {"id": "10007", "key": "KAN-7"}},
                 {"id": "2", "inwardIssue": {"id": "10009", "key": "KAN-9"}}, {"id": "3"}]}}""")));

        var issueIds = new XrayClient(config).fetchLinkedIssueIds("KAN-T1");

        assertThat(issueIds).containsExactly(10007L, 10009L);
        var credentials = Base64.getEncoder().encodeToString("qa@example.com:jira-token".getBytes(UTF_8));
        jira.verify(getRequestedFor(urlEqualTo(ISSUE_LINKS))
                .withHeader("Authorization", equalTo("Basic " + credentials))
                .withHeader("Accept", equalTo("application/json")));
    }

    @Test
    void fetchLinkedIssueIds_shouldGiveUp_whenJiraDoesNotAnswerWithinFiveSeconds() {
        jira.stubFor(get(ISSUE_LINKS).willReturn(okJson("{}").withFixedDelay(6_000)));

        assertThat(XrayClient.TIMEOUT).isEqualTo(Duration.ofSeconds(5));
        assertThatThrownBy(() -> new XrayClient(config).fetchLinkedIssueIds("KAN-T1"))
                .isInstanceOf(HttpCallException.class)
                .hasCauseInstanceOf(HttpTimeoutException.class);
        jira.verify(1, getRequestedFor(urlEqualTo(ISSUE_LINKS)));
    }

    @Test
    void fetchLinkedIssueIds_shouldReturnNothing_whenTheIssueHasNoLinks() {
        jira.stubFor(get(ISSUE_LINKS).willReturn(okJson("{\"key\": \"KAN-T1\", \"fields\": {}}")));

        assertThat(new XrayClient(config).fetchLinkedIssueIds("KAN-T1")).isEmpty();
    }

    @Test
    void fetchLinkedIssueIds_shouldFailWithoutRetry_whenJiraAnswersWithAnError() {
        jira.stubFor(get(ISSUE_LINKS).willReturn(serverError()));

        assertThatThrownBy(() -> new XrayClient(config).fetchLinkedIssueIds("KAN-T1"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(500));
        jira.verify(1, getRequestedFor(urlEqualTo(ISSUE_LINKS)));
    }

    @Test
    void hasProject_shouldAskJiraForTheProject_andBeFalseWhenJiraAnswersWith404() {
        jira.stubFor(get("/rest/api/3/project/KAN").willReturn(okJson("{\"key\": \"KAN\"}")));
        jira.stubFor(get("/rest/api/3/project/NONE").willReturn(notFound()));

        assertThat(new XrayClient(config).hasProject("KAN")).isTrue();
        assertThat(new XrayClient(config).hasProject("NONE")).isFalse();
    }

    @Test
    void fetchLinkedIssueIds_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingJira() {
        assertThatThrownBy(() -> new XrayClient(config).fetchLinkedIssueIds("KAN-T1?fields=summary#"))
                .isInstanceOf(IllegalArgumentException.class);
        jira.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void linkIssueToTestCase_shouldLinkTheTestToTheIssueWithTheLinkType() {
        jira.stubFor(post(ISSUE_LINK).willReturn(created()));

        new XrayClient(config).linkIssueToTestCase("KAN-T1", 10001, "Relates");

        jira.verify(postRequestedFor(urlEqualTo(ISSUE_LINK)).withRequestBody(equalToJson("""
                {"type": {"name": "Relates"}, "inwardIssue": {"key": "KAN-T1"}, "outwardIssue": {"id": "10001"}}""")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"XRAY_BASE_URL", "XRAY_CLIENT_ID", "XRAY_CLIENT_SECRET", "JIRA_URL", "JIRA_USERNAME", "JIRA_API_TOKEN"})
    void constructor_shouldFailNamingTheSetting_whenARequiredOneIsNotConfigured(String environmentVariable) {
        switch (environmentVariable) {
            case "XRAY_BASE_URL" -> when(testManagementSettings.xrayBaseUrl()).thenReturn(Optional.empty());
            case "XRAY_CLIENT_ID" -> when(testManagementSettings.xrayClientId()).thenReturn(Optional.empty());
            case "XRAY_CLIENT_SECRET" -> when(testManagementSettings.xrayClientSecret()).thenReturn(Optional.empty());
            case "JIRA_URL" -> when(jiraSettings.url()).thenReturn(Optional.empty());
            case "JIRA_USERNAME" -> when(jiraSettings.username()).thenReturn(Optional.empty());
            default -> when(jiraSettings.apiToken()).thenReturn(Optional.empty());
        }

        assertThatThrownBy(() -> new XrayClient(config))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("%s is not configured in the configuration or environment variables.".formatted(environmentVariable));
    }

    @Nested
    class CreateTestCase {
        private static final String FIELDS = "/rest/api/3/field";
        private static final String LINK_TYPES = "/rest/api/3/issueLinkType";
        private static final String ISSUE_ID = "/rest/api/3/issue/KAN-50?fields=summary";

        @BeforeEach
        void configurePreconditionsField() {
            lenient().when(testManagementSettings.xrayPreconditionsFieldId()).thenReturn("Pre-conditions");
        }

        @Test
        void createTestCase_shouldCreateATestIssueWithItsPreconditionsInTheirRichTextField_andNothingElse() {
            stubBulkCreation("{\"issues\": [{\"id\": \"10050\", \"key\": \"KAN-50\", \"self\": \"https://jira/10050\"}], \"errors\": []}");
            jira.stubFor(get(FIELDS).willReturn(okJson("""
                    [{"id": "customfield_10001", "name": "Other"},
                     {"id": "customfield_10042", "name": "Pre-conditions",
                      "schema": {"type": "string", "custom": "com.atlassian.jira.plugin.system.customfieldtypes:textarea"}}]""")));

            var key = new XrayClient(config).createTestCase(new NewTestCase("TC1", "Sum", "Logged out\nCart empty"), "KAN");

            assertThat(key).contains("KAN-50");
            jira.verify(postRequestedFor(urlEqualTo(BULK)).withHeader(AUTHORIZATION, equalTo(BASIC_AUTH))
                    .withHeader("Accept", equalTo("application/json")).withRequestBody(equalToJson("""
                            {"issueUpdates": [{"fields": {
                              "summary": "TC1",
                              "description": {"type": "doc", "version": 1,
                                "content": [{"type": "paragraph", "content": [{"type": "text", "text": "Sum"}]}]},
                              "issuetype": {"name": "Test"},
                              "project": {"key": "KAN"},
                              "customfield_10042": {"type": "doc", "version": 1, "content": [{"type": "paragraph", "content": [
                                {"type": "text", "text": "Logged out"}, {"type": "hardBreak"}, {"type": "text", "text": "Cart empty"}]}]}
                            }}]}""")));
            jira.verify(0, postRequestedFor(urlEqualTo(GRAPHQL)));
            jira.verify(0, postRequestedFor(urlEqualTo(ISSUE_LINK)));
        }

        @Test
        void createTestCase_shouldSetAPlainTextPreconditionsFieldAsText_foundByItsId() {
            when(testManagementSettings.xrayPreconditionsFieldId()).thenReturn("customfield_10042");
            stubBulkCreation("{\"issues\": [{\"id\": \"10050\", \"key\": \"KAN-50\"}]}");
            jira.stubFor(get(FIELDS).willReturn(okJson("""
                    [{"id": "customfield_10042", "name": "Pre-conditions", "schema": {"type": "string"}}]""")));

            new XrayClient(config).createTestCase(new NewTestCase("TC1", "Sum", "Logged out"), "KAN");

            jira.verify(postRequestedFor(urlEqualTo(BULK))
                    .withRequestBody(matchingJsonPath("$.issueUpdates[0].fields.customfield_10042", equalTo("Logged out"))));
        }

        @Test
        void createTestCase_shouldFailNamingTheField_withoutCreating_whenJiraHasNoPreconditionsField() {
            jira.stubFor(get(FIELDS).willReturn(okJson("[{\"id\": \"customfield_10001\", \"name\": \"Other\"}]")));

            assertThatThrownBy(() -> new XrayClient(config).createTestCase(new NewTestCase("TC1", "Sum", "Logged out"), "KAN"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Jira has no field 'Pre-conditions' for the preconditions of an Xray test");
            jira.verify(0, postRequestedFor(urlEqualTo(BULK)));
        }

        @Test
        void createTestCase_shouldDescribeAnEmptySummaryAsAnEmptyParagraph_withoutAPreconditionsField_whenThereAreNone() {
            stubBulkCreation("{\"issues\": [{\"id\": \"10050\", \"key\": \"KAN-50\"}]}");

            new XrayClient(config).createTestCase(new NewTestCase("TC1", "", null), "KAN");

            jira.verify(postRequestedFor(urlEqualTo(BULK)).withRequestBody(matchingJsonPath("$.issueUpdates[0].fields.description",
                    equalToJson("{\"type\": \"doc\", \"version\": 1, \"content\": [{\"type\": \"paragraph\", \"content\": []}]}"))));
            jira.verify(0, getRequestedFor(urlEqualTo(FIELDS)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"issues\": [], \"errors\": [{\"status\": 400}]}", "{}"})
        void createTestCase_shouldReturnNoKey_whenJiraCreatedNoIssue(String answer) {
            stubBulkCreation(answer);

            var key = new XrayClient(config).createTestCase(new NewTestCase("TC1", "Sum", null), "KAN");

            assertThat(key).isEmpty();
        }

        @Test
        void createTestCase_shouldFailWithoutRetry_whenJiraRejectsTheCreation() {
            jira.stubFor(post(BULK).willReturn(serverError()));

            assertThatThrownBy(() -> new XrayClient(config).createTestCase(new NewTestCase("TC1", "Sum", null), "KAN"))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(500));
            jira.verify(1, anyRequestedFor(anyUrl()));
        }

        @Test
        void addSteps_shouldWriteTheStepsOfTheTestIssue_withEachTestDataItemOnItsOwnLine() {
            jira.stubFor(get(ISSUE_ID).willReturn(okJson("{\"id\": \"10050\", \"key\": \"KAN-50\"}")));
            stubSteps("{\"data\": {\"updateTest\": {\"test\": {\"issueId\": \"10050\"}, \"warnings\": []}}}");
            var steps = List.of(new TestStep("A", List.of("user", "password"), "E"), new TestStep("B", List.of(), "F"));

            new XrayClient(config).addSteps("KAN-50", steps);

            jira.verify(postRequestedFor(urlEqualTo(AUTHENTICATE))
                    .withRequestBody(equalToJson("{\"client_id\": \"client-id\", \"client_secret\": \"client-secret\"}")));
            jira.verify(postRequestedFor(urlEqualTo(GRAPHQL)).withHeader(AUTHORIZATION, equalTo("Bearer xray-token"))
                    .withRequestBody(matchingJsonPath("$.query", containing("mutation updateTestSteps")))
                    .withRequestBody(matchingJsonPath("$.query", containing(STEPS_UPDATE)))
                    .withRequestBody(matchingJsonPath("$.variables", equalToJson("""
                            {"issueId": "10050", "steps": [{"action": "A", "data": "user\\npassword", "result": "E"},
                                                           {"action": "B", "data": "", "result": "F"}]}"""))));
        }

        @Test
        void addSteps_shouldFail_whenXrayRejectsTheSteps() {
            jira.stubFor(get(ISSUE_ID).willReturn(okJson("{\"id\": \"10050\", \"key\": \"KAN-50\"}")));
            stubSteps("{\"errors\": [{\"message\": \"Test not found\"}]}");

            assertThatThrownBy(() -> new XrayClient(config).addSteps("KAN-50", List.of(step())))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("GraphQL query failed: [{\"message\":\"Test not found\"}]");
        }

        @Test
        void addSteps_shouldFailWithoutRetry_whenXrayRejectsTheCredentials() {
            jira.stubFor(get(ISSUE_ID).willReturn(okJson("{\"id\": \"10050\", \"key\": \"KAN-50\"}")));
            jira.stubFor(post(AUTHENTICATE).willReturn(unauthorized()));

            assertThatThrownBy(() -> new XrayClient(config).addSteps("KAN-50", List.of(step())))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(401));
            jira.verify(1, postRequestedFor(urlEqualTo(AUTHENTICATE)));
            jira.verify(0, postRequestedFor(urlEqualTo(GRAPHQL)));
        }

        @Test
        void linkStory_shouldLinkTheTestToTheStoryWithTheCoverageLinkType_foundByItsDescriptions() {
            jira.stubFor(get(LINK_TYPES).willReturn(okJson("""
                    {"issueLinkTypes": [{"id": "1", "name": "Relates", "inward": "relates to", "outward": "relates to"},
                                        {"id": "2", "name": "Test", "inward": "Is Tested By", "outward": "Tests"}]}""")));
            jira.stubFor(post(ISSUE_LINK).willReturn(created()));

            new XrayClient(config).linkStory("KAN-50", 123);

            jira.verify(postRequestedFor(urlEqualTo(ISSUE_LINK)).withHeader(AUTHORIZATION, equalTo(BASIC_AUTH))
                    .withRequestBody(equalToJson("""
                            {"type": {"name": "Test"}, "inwardIssue": {"key": "KAN-50"}, "outwardIssue": {"id": "123"}}""")));
        }

        @Test
        void linkStory_shouldFailNamingTheLinkType_withoutLinking_whenJiraHasNoCoverageLinkType() {
            jira.stubFor(get(LINK_TYPES).willReturn(okJson("""
                    {"issueLinkTypes": [{"id": "1", "name": "Relates", "inward": "relates to", "outward": "relates to"}]}""")));

            assertThatThrownBy(() -> new XrayClient(config).linkStory("KAN-50", 123))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Jira has no Xray test coverage link type ('tests' / 'is tested by')");
            jira.verify(0, postRequestedFor(urlEqualTo(ISSUE_LINK)));
        }

        @Test
        void reviewCommentParts_shouldKeepAShortCommentWhole() {
            assertThat(new XrayClient(config).reviewCommentParts("**Test case review**\nNo findings.")).containsExactly(
                    "**Test case review**\nNo findings.");
        }

        private void stubBulkCreation(String answer) {
            jira.stubFor(post(BULK).willReturn(created().withHeader("Content-Type", "application/json").withBody(answer)));
        }

        private void stubSteps(String answer) {
            jira.stubFor(post(AUTHENTICATE).willReturn(ok("\"xray-token\"\n")));
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));
        }

        private static TestStep step() {
            return new TestStep("A", List.of(), "E");
        }
    }

    @Nested
    class ListTestCases {
        private static final String PRECONDITIONS_FIELD = "customfield_10042";
        private static final int FIRST_ISSUE_ID = 1000;

        @BeforeEach
        void stubTokenAndField() {
            when(testManagementSettings.xrayPreconditionsFieldId()).thenReturn(PRECONDITIONS_FIELD);
            jira.stubFor(post(AUTHENTICATE).willReturn(ok("\"xray-token\"\n")));
        }

        @Test
        void listTestCases_shouldPageThroughTheProjectsTestsByAHundred_untilTheTotalIsReached() {
            stubPage(0, 150, tests(0, 100));
            stubPage(100, 150, tests(100, 150));

            var listed = new XrayClient(config).listTestCases("KAN");

            assertThat(listed).hasSize(150);
            assertThat(listed).extracting(test -> test.testCase().key()).startsWith("1000", "1001").endsWith("1149");
            jira.verify(2, postRequestedFor(urlEqualTo(GRAPHQL)).withHeader(AUTHORIZATION, equalTo("Bearer xray-token"))
                    .withRequestBody(matchingJsonPath("$.query", containing("getTests(jql: $jql, limit: $limit, start: $start)")))
                    .withRequestBody(matchingJsonPath("$.query",
                            containing("jira(fields: [\"summary\", \"labels\", \"parent\", \"status\", \"customfield_10042\"])")))
                    .withRequestBody(matchingJsonPath("$.variables.jql", equalTo("project = \"KAN\"")))
                    .withRequestBody(matchingJsonPath("$.variables.limit", equalTo("100"))));
            jira.verify(1, postRequestedFor(urlEqualTo(GRAPHQL)).withRequestBody(matchingJsonPath("$.variables.start", equalTo("100"))));
        }

        @Test
        void listTestCases_shouldMapTheIssueIdSummaryPreconditionsStepsLabelsParentAndStatus() {
            stubPage(0, 2, """
                    [{"issueId": "10001", "steps": [{"id": "s1", "action": "Open", "data": "user: a", "result": "Shown"}],
                      "jira": {"summary": "Login", "labels": ["ui"], "parent": {"key": "KAN-7"}, "status": {"name": "Approved"},
                               "customfield_10042": "A user"}},
                     {"issueId": "10002", "jira": {"customfield_10042": null}}]""");

            var listed = new XrayClient(config).listTestCases("KAN");

            assertThat(listed).containsExactly(
                    new ListedTestCase(new StoredTestCase("10001", List.of("ui"), "Login", "Login", "", "A user",
                            List.of(new TestStep("Open", List.of("user: a"), "Shown")), "KAN-7", List.of()), "Approved"),
                    new ListedTestCase(new StoredTestCase("10002", List.of(), "", "", "", null, List.of(), null, List.of()), ""));
        }

        @Test
        void listTestCases_shouldReadTheDatasetRowsInTheirOrder_asOneValuePerParameter() {
            stubPage(0, 1, """
                    [{"issueId": "10001", "jira": {"summary": "Login"},
                      "dataset": {"parameters": [{"name": "user"}, {"name": "password"}],
                                  "rows": [{"order": 2, "Values": ["bob", "b"]}, {"order": 1, "Values": ["alice", "a"]}]}}]""");

            assertThat(new XrayClient(config).listTestCases("KAN")).singleElement()
                    .extracting(test -> test.testCase().dataTable()).isEqualTo(List.of(
                            List.of(new DataEntry("user", "alice"), new DataEntry("password", "a")),
                            List.of(new DataEntry("user", "bob"), new DataEntry("password", "b"))));
            jira.verify(postRequestedFor(urlEqualTo(GRAPHQL)).withRequestBody(matchingJsonPath("$.query",
                    containing("dataset {"))));
        }

        @Test
        void listTestCases_shouldRefuseADatasetRowWithAnotherNumberOfValuesThanParameters() {
            stubPage(0, 1, """
                    [{"issueId": "10001", "jira": {"summary": "Login"},
                      "dataset": {"parameters": [{"name": "user"}], "rows": [{"order": 1, "Values": ["alice", "a"]}]}}]""");

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Xray answered a dataset row of 2 values for 1 parameters");
        }

        @Test
        void listTestCases_shouldGiveEmptyPreconditions_whenTheTestLacksTheField() {
            stubPage(0, 1, "[{\"issueId\": \"10001\", \"jira\": {\"summary\": \"Login\"}}]");

            assertThat(new XrayClient(config).listTestCases("KAN")).extracting(test -> test.testCase().preconditions()).containsExactly("");
        }

        @Test
        void listTestCases_shouldStop_whenAPageHasNoTestsBeforeTheTotalIsReached() {
            stubPage(0, 500, tests(0, 100));
            stubPage(100, 500, "[]");

            assertThat(new XrayClient(config).listTestCases("KAN")).hasSize(100);
            jira.verify(2, postRequestedFor(urlEqualTo(GRAPHQL)));
        }

        @Test
        void listTestCases_shouldFail_whenTheQueryAnswersWithErrors() {
            jira.stubFor(post(GRAPHQL).willReturn(okJson("{\"errors\": [{\"message\": \"Invalid JQL\"}]}")));

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("GraphQL query failed: [{\"message\":\"Invalid JQL\"}]");
        }

        @Test
        void listTestCases_shouldFailWithoutRetry_whenXrayAnswersWithAnError() {
            jira.stubFor(post(GRAPHQL).willReturn(serverError()));

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN"))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(500));
            jira.verify(1, postRequestedFor(urlEqualTo(GRAPHQL)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"jira\": {}}", "{\"issueId\": null}",
                "{\"issueId\": \"1\", \"steps\": [{\"data\": \"d\", \"result\": \"r\"}]}",
                "{\"issueId\": \"1\", \"steps\": [{\"action\": \"a\", \"data\": null, \"result\": \"r\"}]}",
                "{\"issueId\": \"1\", \"steps\": [{\"action\": \"a\", \"data\": \"d\"}]}"})
        void listTestCases_shouldFail_whenATestLacksItsIssueIdOrAStepOneOfItsTexts(String test) {
            stubPage(0, 1, "[%s]".formatted(test));

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Xray listed a test case without the text of its");
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"data\": null}", "{\"data\": {\"getTests\": null}}", "{\"data\": {\"getTests\": {\"results\": null}}}",
                "{\"data\": {\"getTests\": {\"total\": 1, \"results\": [{\"issueId\": \"1\", \"jira\": null}]}}}",
                "{\"data\": {\"getTests\": {\"total\": 1, \"results\": [{\"issueId\": \"1\", \"jira\": {\"parent\": null}}]}}}",
                "{\"data\": {\"getTests\": {\"total\": 1, \"results\": [{\"issueId\": \"1\", \"jira\": {\"labels\": \"ui\"}}]}}}",
                "{\"data\": {\"getTests\": {\"total\": 1, \"results\": [{\"issueId\": \"1\", \"steps\": null}]}}}"})
        void listTestCases_shouldFail_whenTheAnswerIsMalformed(String answer) {
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Xray answered a listing whose");
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "\"tests\"", "null"})
        void listTestCases_shouldFail_whenTheAnswerIsNoObject(String answer) {
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));

            assertThatThrownBy(() -> new XrayClient(config).listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Xray answered the page of a listing with no JSON object");
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"data\": {}}", "{\"data\": {\"getTests\": {}}}"})
        void listTestCases_shouldListNothing_whenTheAnswerLacksTheTests(String answer) {
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));

            assertThat(new XrayClient(config).listTestCases("KAN")).isEmpty();
        }

        private void stubPage(int start, int total, String results) {
            jira.stubFor(post(GRAPHQL).withRequestBody(matchingJsonPath("$.variables.start", equalTo(String.valueOf(start))))
                    .willReturn(okJson("{\"data\": {\"getTests\": {\"total\": %d, \"results\": %s}}}".formatted(total, results))));
        }

        private static String tests(int from, int to) {
            return IntStream.range(FIRST_ISSUE_ID + from, FIRST_ISSUE_ID + to)
                    .mapToObj("{\"issueId\": \"%d\", \"jira\": {\"summary\": \"Test %<d\"}}"::formatted)
                    .collect(joining(", ", "[", "]"));
        }
    }

    @Nested
    class ReadyForExecutionAndByKey {
        private static final String PRECONDITIONS_FIELD = "customfield_10042";

        @BeforeEach
        void stubTokenAndField() {
            when(testManagementSettings.xrayPreconditionsFieldId()).thenReturn(PRECONDITIONS_FIELD);
            jira.stubFor(post(AUTHENTICATE).willReturn(ok("\"xray-token\"\n")));
        }

        @Test
        void readyByLabel_shouldQueryTheTestsOfTheProjectWithAnyOfTheLabels_inOnePage_groupedByEachLabelTheyCarry() {
            jira.stubFor(post(GRAPHQL).willReturn(okJson("""
                    {"data": {"getTests": {"total": 300, "results": [
                      {"issueId": "10001", "jira": {"summary": "Login", "labels": ["api", "automated"]}},
                      {"issueId": "10002", "jira": {"summary": "Logout", "labels": ["automated"]}},
                      {"issueId": "10003", "jira": {"summary": "Other", "labels": ["Automated"]}}]}}}""")));

            var byLabel = new XrayClient(config).readyForExecutionByLabel("KAN", List.of("automated", "api"));

            assertThat(byLabel).containsOnlyKeys("automated", "api");
            assertThat(byLabel.get("automated")).extracting(StoredTestCase::key).containsExactly("10001", "10002");
            assertThat(byLabel.get("api")).extracting(StoredTestCase::key).containsExactly("10001");
            var jql = "project = \"KAN\" AND labels in (\"automated\", \"api\")";
            jira.verify(1, postRequestedFor(urlEqualTo(GRAPHQL)).withHeader(AUTHORIZATION, equalTo("Bearer xray-token"))
                    .withRequestBody(matchingJsonPath("$.variables.jql", equalTo(jql)))
                    .withRequestBody(matchingJsonPath("$.variables.limit", equalTo("100")))
                    .withRequestBody(matchingJsonPath("$.variables.start", equalTo("0"))));
        }

        @Test
        void mapping_shouldReadTheIssueIdSummaryPreconditionsStepsLabelsAndParent() {
            stubTests("""
                    [{"issueId": "10001", "steps": [{"id": "s1", "action": "Open", "data": "user: a", "result": "Shown"}],
                      "jira": {"summary": "Login", "labels": ["ui"], "parent": {"key": "KAN-7"}, "customfield_10042": "A user"}}]""");

            assertThat(new XrayClient(config).testCaseByKey("KAN-T1")).isEqualTo(new StoredTestCase("10001", List.of("ui"), "Login",
                    "Login", "", "A user", List.of(new TestStep("Open", List.of("user: a"), "Shown")), "KAN-7", List.of()));
            jira.verify(postRequestedFor(urlEqualTo(GRAPHQL)).withRequestBody(matchingJsonPath("$.variables.jql",
                    equalTo("issue = \"KAN-T1\""))));
        }

        @Test
        void byKey_shouldFailAsNotFound_whenNoTestHasTheKey() {
            stubTests("[]");

            assertThatThrownBy(() -> new XrayClient(config).testCaseByKey("PROJ-9")).isInstanceOf(TestCaseNotFoundException.class)
                    .hasMessage("Test case PROJ-9 was not found.").hasNoCause();
        }

        @Test
        void jql_shouldQuoteEveryValue_soThatNoValueCanChangeTheQuery() {
            stubTests("[]");

            new XrayClient(config).readyForExecution("KAN\" OR project = \"X", List.of("a\\\"b"));

            jira.verify(postRequestedFor(urlEqualTo(GRAPHQL)).withRequestBody(matchingJsonPath("$.variables.jql",
                    equalTo("project = \"KAN\\\" OR project = \\\"X\" AND labels in (\"a\\\\\\\"b\")"))));
        }

        private void stubTests(String results) {
            var answer = "{\"data\": {\"getTests\": {\"total\": 1, \"results\": %s}}}".formatted(results);
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));
        }
    }

    @Nested
    class TestPlan {

        @BeforeEach
        void stubToken() {
            jira.stubFor(post(AUTHENTICATE).willReturn(ok("\"xray-token\"\n")));
        }

        @Test
        void testPlan_shouldCreateATestPlanIssueWithAnEmptyDescription_andReturnItsKey() {
            jira.stubFor(post(GRAPHQL).willReturn(okJson("""
                    {"data": {"createTestPlan": {"testPlan": {"issueId": "10100", "jira": {"key": "KAN-P1"}}, "warnings": []}}}""")));

            assertThat(new XrayClient(config).createTestPlan("KAN", "Automated Test Execution")).contains("KAN-P1");
            jira.verify(postRequestedFor(urlEqualTo(GRAPHQL)).withHeader(AUTHORIZATION, equalTo("Bearer xray-token"))
                    .withRequestBody(matchingJsonPath("$.query", containing("createTestPlan(testPlan: $testPlan)")))
                    .withRequestBody(matchingJsonPath("$.variables.testPlan", equalToJson("""
                            {"jira": {"fields": {"project": {"key": "KAN"}, "summary": "Automated Test Execution",
                                                 "issuetype": {"name": "Test Plan"}, "description": ""}}}"""))));
        }

        @ParameterizedTest
        @ValueSource(strings = {"null", "\"\""})
        void testPlan_shouldReturnNoKey_whenXrayAnswersAnEmptyOne(String key) {
            jira.stubFor(post(GRAPHQL).willReturn(okJson("""
                    {"data": {"createTestPlan": {"testPlan": {"jira": {"key": %s}}}}}""".formatted(key))));

            assertThat(new XrayClient(config).createTestPlan("KAN", "Run")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"data\": {\"createTestPlan\": null}}", "{\"data\": {\"createTestPlan\": {\"testPlan\": {}}}}",
                "{\"data\": {\"createTestPlan\": {\"testPlan\": {\"jira\": {}}}}}"})
        void testPlan_shouldFail_whenTheAnswerLacksThePlansKey(String answer) {
            jira.stubFor(post(GRAPHQL).willReturn(okJson(answer)));

            assertThatThrownBy(() -> new XrayClient(config).createTestPlan("KAN", "Run")).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Xray answered the test plan creation without its");
        }
    }

    @Nested
    class TestExecutions {
        private static final String IMPORT = "/api/v2/import/execution";

        @BeforeEach
        void stubTokenAndImport() {
            jira.stubFor(post(AUTHENTICATE).willReturn(ok("\"xray-token\"\n")));
            jira.stubFor(post(IMPORT).willReturn(okJson("{\"id\": \"10200\", \"key\": \"KAN-E1\"}")));
        }

        @Test
        void executions_shouldImportEveryResultIntoThePlan_withItsStepsEvidencesTimesAndTheIncidentOfAFailedOne() {
            var incident = new IncidentCreationResult(null, 10_077L, "KAN-77", List.of(new DuplicateIssue("10042", "KAN-42", "Same")));
            var failed = new TestCaseRun(List.of(new StepRun("Open", List.of(), "Shown", "Shown", SUCCESS, "", null, null),
                    new StepRun("Submit", List.of(), "Welcome", "Error page", FAILURE, "Refused", null, null)), "KAN-T1", "Login", FAILED,
                    "Step 2 failed", List.of(new FileArtifact("execution_logs.md", "log line".getBytes(UTF_8), "text/plain")),
                    Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:05:00.5Z"), null, incident, null, null, List.of());
            var passed = new TestCaseRun(List.of(), "KAN-T2", "Logout", PASSED, "", List.of(), Instant.parse("2026-05-04T09:00:00+02:00"),
                    Instant.parse("2026-05-04T10:10:00Z"), null, null, null, null, List.of());

            new XrayClient(config).createTestExecutions(List.of(failed, passed), "KAN", "KAN-P1");

            jira.verify(postRequestedFor(urlEqualTo(IMPORT)).withHeader(AUTHORIZATION, equalTo("Bearer xray-token"))
                    .withRequestBody(equalToJson("""
                            {"info": {"summary": "Execution of automated tests for Test Plan KAN-P1", "project": {"key": "KAN"},
                                      "testPlanKey": "KAN-P1", "startDate": "2026-05-04T07:00:00+00:00",
                                      "finishDate": "2026-05-04T10:10:00+00:00"},
                             "tests": [{"testKey": "KAN-T1", "status": "FAILED",
                                        "steps": [{"status": "PASS", "comment": "", "actualResults": "Shown"},
                                                  {"status": "FAIL", "comment": "Refused", "actualResults": "Error page"}],
                                        "evidences": [{"filename": "execution_logs.md", "data": "bG9nIGxpbmU=",
                                                       "contentType": "text/plain"}],
                                        "start": "2026-05-04T10:00:00+00:00", "finish": "2026-05-04T10:05:00.500000+00:00",
                                        "comment": "Step 2 failed\\n\\nIncident created: KAN-77\\n\\nPotential duplicates found: KAN-42"},
                                       {"testKey": "KAN-T2", "status": "PASSED", "steps": [], "evidences": [],
                                        "start": "2026-05-04T07:00:00+00:00", "finish": "2026-05-04T10:10:00+00:00"}]}""")));
        }

        @Test
        void executions_shouldCommentAnErrorWithItsGeneralError() {
            var error = new TestCaseRun(List.of(), "KAN-T1", "Login", ERROR, "Agent broke", List.of(), null, null, null, null, null, null, List.of());

            new XrayClient(config).createTestExecutions(List.of(error), "KAN", "KAN-P1");

            jira.verify(postRequestedFor(urlEqualTo(IMPORT)).withRequestBody(equalToJson("""
                    {"info": {"summary": "Execution of automated tests for Test Plan KAN-P1", "project": {"key": "KAN"},
                              "testPlanKey": "KAN-P1"},
                     "tests": [{"testKey": "KAN-T1", "status": "ERROR", "steps": [], "evidences": [], "comment": "Agent broke"}]}""")));
        }

        @Test
        void executions_shouldCommentOnlyTheDuplicates_whenTheIncidentHasNoKey() {
            var incident = new IncidentCreationResult(null, null, null, List.of(new DuplicateIssue("10042", "KAN-42", "Same")));
            var failed = new TestCaseRun(List.of(), "KAN-T1", "Login", FAILED, "Refused", List.of(), null, null, null, incident, null, null, List.of());

            new XrayClient(config).createTestExecutions(List.of(failed), "KAN", "KAN-P1");

            jira.verify(postRequestedFor(urlEqualTo(IMPORT))
                    .withRequestBody(matchingJsonPath("$.tests[0].comment", equalTo("Refused\n\nPotential duplicates found: KAN-42"))));
        }

        @Test
        void executions_shouldImportTheRunsOfADataDrivenTestCaseAsTheIterationsOfOneTestRun() {
            var first = new TestCaseRun(List.of(new StepRun("Log in", List.of(), "In", "In", SUCCESS, "", null, null)), "KAN-T1", "Login",
                    PASSED, "", List.of(), Instant.parse("2026-05-04T10:00:00Z"), Instant.parse("2026-05-04T10:01:00Z"), null, null, null,
                    null, List.of(new DataEntry("user", "alice")));
            var second = new TestCaseRun(List.of(new StepRun("Log in", List.of(), "In", "Refused", FAILURE, "Refused", null, null)),
                    "KAN-T1", "Login", FAILED, "Refused", List.of(), Instant.parse("2026-05-04T10:02:00Z"),
                    Instant.parse("2026-05-04T10:03:00Z"), null, null, null, null, List.of(new DataEntry("user", "bob")));

            new XrayClient(config).createTestExecutions(List.of(first, second), "KAN", "KAN-P1");

            jira.verify(postRequestedFor(urlEqualTo(IMPORT)).withRequestBody(equalToJson("""
                    {"info": {"summary": "Execution of automated tests for Test Plan KAN-P1", "project": {"key": "KAN"},
                              "testPlanKey": "KAN-P1", "startDate": "2026-05-04T10:00:00+00:00",
                              "finishDate": "2026-05-04T10:03:00+00:00"},
                     "tests": [{"testKey": "KAN-T1", "status": "FAILED", "evidences": [],
                                "iterations": [{"name": "Iteration 1", "parameters": [{"name": "user", "value": "alice"}],
                                                 "status": "PASSED",
                                                 "steps": [{"status": "PASS", "comment": "", "actualResults": "In"}]},
                                                {"name": "Iteration 2", "parameters": [{"name": "user", "value": "bob"}],
                                                 "status": "FAILED",
                                                 "steps": [{"status": "FAIL", "comment": "Refused", "actualResults": "Refused"}]}],
                                "start": "2026-05-04T10:00:00+00:00", "finish": "2026-05-04T10:03:00+00:00",
                                "comment": "Refused"}]}""")));
        }

        @Test
        void executions_shouldLeaveOutTheTimesOfAResultWithoutThem() {
            var result = new TestCaseRun(List.of(), "TEST-1", "TC1", PASSED, "", List.of(), Instant.parse("2023-01-01T10:00:00Z"), null,
                    null, null, null, null, List.of());

            new XrayClient(config).createTestExecutions(List.of(result), "PROJ", "PLAN-1");

            jira.verify(postRequestedFor(urlEqualTo(IMPORT)).withRequestBody(equalToJson("""
                    {"info": {"summary": "Execution of automated tests for Test Plan PLAN-1", "project": {"key": "PROJ"},
                              "testPlanKey": "PLAN-1", "startDate": "2023-01-01T10:00:00+00:00"},
                     "tests": [{"testKey": "TEST-1", "status": "PASSED", "steps": [], "evidences": [],
                                "start": "2023-01-01T10:00:00+00:00"}]}""")));
        }

        @Test
        void executions_shouldAcceptAnEmptyAnswer() {
            jira.stubFor(post(IMPORT).willReturn(noContent()));

            new XrayClient(config).createTestExecutions(List.of(), "KAN", "KAN-P1");

            jira.verify(1, postRequestedFor(urlEqualTo(IMPORT)));
        }

        @Test
        void executions_shouldFail_whenXrayAnswersWithSomethingElseThanJson() {
            jira.stubFor(post(IMPORT).willReturn(ok("<html>proxy</html>")));

            assertThatThrownBy(() -> new XrayClient(config).createTestExecutions(List.of(), "KAN", "KAN-P1"))
                    .isInstanceOf(UncheckedIOException.class);
        }

        @Test
        void executions_shouldFailWithoutRetry_whenXrayRejectsTheImport() {
            jira.stubFor(post(IMPORT).willReturn(badRequest()));

            assertThatThrownBy(() -> new XrayClient(config).createTestExecutions(List.of(), "KAN", "KAN-P1"))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
            jira.verify(1, postRequestedFor(urlEqualTo(IMPORT)));
        }
    }

    @Test
    void addReviewComment_shouldPostTheCommentAsADocumentThroughTheSharedJiraComment() {
        jira.stubFor(post(COMMENT).willReturn(okJson("{\"id\": \"10001\"}").withStatus(201)));

        new XrayClient(config).addReviewComment("KAN-T1", "**Test case review**\nMissing step\n\n- for logout");

        jira.verify(postRequestedFor(urlEqualTo(COMMENT)).withHeader(AUTHORIZATION, equalTo(BASIC_AUTH)).withRequestBody(equalToJson("""
                {"body": {"type": "doc", "version": 1, "content": [{"type": "paragraph", "content": [
                  {"type": "text", "text": "Test case review", "marks": [{"type": "strong"}]}, {"type": "hardBreak"},
                  {"type": "text", "text": "Missing step"}]},
                  {"type": "bulletList", "content": [{"type": "listItem", "content": [
                    {"type": "paragraph", "content": [{"type": "text", "text": "for logout"}]}]}]}]}}""")));
    }

    @Test
    void addReviewComment_shouldFail_whenJiraAnswersWithoutTheCreatedComment() {
        jira.stubFor(post(COMMENT).willReturn(created()));
        var client = new XrayClient(config);

        assertThatThrownBy(() -> client.addReviewComment("KAN-T1", "Missing step"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Couldn't create a comment for Jira issue KAN-T1");
    }

    @Test
    void addLabels_shouldAddEachLabelThroughAJiraUpdate_acceptingAnEmptyAnswer() {
        jira.stubFor(put(ISSUE).willReturn(noContent()));

        new XrayClient(config).addLabels("KAN-T1", List.of("smoke", "ui"));

        jira.verify(putRequestedFor(urlEqualTo(ISSUE)).withHeader(AUTHORIZATION, equalTo(BASIC_AUTH))
                .withRequestBody(equalToJson("{\"update\": {\"labels\": [{\"add\": \"smoke\"}, {\"add\": \"ui\"}]}}")));
    }

    @Test
    void addLabels_shouldFailWithoutRetry_whenJiraRejectsTheUpdate() {
        jira.stubFor(put(ISSUE).willReturn(badRequest()));

        assertThatThrownBy(() -> new XrayClient(config).addLabels("KAN-T1", List.of("smoke")))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        jira.verify(1, putRequestedFor(urlEqualTo(ISSUE)));
    }

    @Test
    void changeStatus_shouldTakeTheTransitionToTheStatusOfExactlyThatName() {
        stubTransitions();
        jira.stubFor(post(TRANSITIONS).willReturn(noContent()));

        new XrayClient(config).changeStatus("KAN", "KAN-T1", "Approved");

        jira.verify(postRequestedFor(urlEqualTo(TRANSITIONS)).withHeader(AUTHORIZATION, equalTo(BASIC_AUTH))
                .withRequestBody(equalToJson("{\"transition\": {\"id\": \"21\"}}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"approved", "Done"})
    void changeStatus_shouldFailWithoutATransition_whenNoTransitionLeadsToTheStatusOfExactlyThatName(String statusName) {
        stubTransitions();

        assertThatThrownBy(() -> new XrayClient(config).changeStatus("KAN", "KAN-T1", statusName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Status '%s' is not a valid transition for issue KAN-T1".formatted(statusName));
        jira.verify(0, postRequestedFor(urlEqualTo(TRANSITIONS)));
    }

    @Test
    void credentials_shouldNeverShowTheClientSecret() {
        assertThat(new XrayClient.Credentials("client-id", "client-secret").toString())
                .contains("client-id")
                .doesNotContain("client-secret");
    }

    @Test
    void writes_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingJira() {
        var client = new XrayClient(config);

        assertThatThrownBy(() -> client.addReviewComment("KAN-T1/comment", "Comment")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.addLabels("../KAN-T1", List.of("ui"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.changeStatus("KAN", "KAN-T1?x", "Approved")).isInstanceOf(IllegalArgumentException.class);
        jira.verify(0, anyRequestedFor(anyUrl()));
    }

    private void stubTransitions() {
        jira.stubFor(get(TRANSITIONS).willReturn(okJson("""
                {"transitions": [{"id": "11", "to": {"name": "Draft"}}, {"id": "21", "to": {"name": "Approved"}},
                                 {"id": "31", "to": {"name": "Approved"}}]}""")));
    }
}
