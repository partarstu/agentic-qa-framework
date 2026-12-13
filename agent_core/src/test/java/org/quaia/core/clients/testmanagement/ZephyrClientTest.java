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
import org.quaia.core.config.TestManagementSettings;
import org.quaia.core.dto.IncidentCreationResult;
import org.quaia.core.dto.IncidentCreationResult.DuplicateIssue;
import org.quaia.core.dto.TestCase.DataEntry;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.testmanagement.TestManagementClient.ListedTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.NewTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.StoredTestCase;
import org.quaia.core.clients.testmanagement.TestManagementClient.TestCaseNotFoundException;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.badRequest;
import static com.github.tomakehurst.wiremock.client.WireMock.created;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.FAILED;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.FAILURE;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.SUCCESS;

class ZephyrClientTest {
    private static final RetryPolicy QUICK_RETRIES = new RetryPolicy(2, 1, 0, 2);
    private static final String LINKS = "/testcases/KAN-T1/links";
    private static final String TEST_CASE = "/testcases/KAN-T1";
    private static final String STEPS = "/testcases/KAN-T5/teststeps";
    private static final String STORY_LINK = "/testcases/KAN-T5/links/issues";
    private static final String AUTHORIZATION = "Authorization";
    private static final String BEARER = "Bearer zephyr-token";
    private static final String STATUSES = "/statuses?projectKey=KAN&statusType=TEST_CASE&maxResults=1000&startAt=0";
    private static final String FIRST_PAGE = "/testcases?projectKey=KAN&maxResults=100&startAt=0";
    private static final String SECOND_PAGE = "/testcases?projectKey=KAN&maxResults=100&startAt=100";

    private WireMockServer zephyr;
    private AgentConfig config;
    private final TestManagementSettings testManagementSettings = mock(TestManagementSettings.class);

    @BeforeEach
    void setUp() {
        zephyr = new WireMockServer(wireMockConfig().dynamicPort());
        zephyr.start();
        config = mock(AgentConfig.class);
        lenient().when(config.testManagement()).thenReturn(testManagementSettings);
        when(testManagementSettings.zephyrBaseUrl()).thenReturn(Optional.of(zephyr.baseUrl()));
        when(testManagementSettings.zephyrApiToken()).thenReturn(Optional.of("zephyr-token"));
    }

    @AfterEach
    void stopZephyr() {
        zephyr.stop();
    }

    @Test
    void fetchLinkedIssueIds_shouldReturnTheJiraIdOfEveryLinkedIssue_withTheBearerToken() {
        zephyr.stubFor(get(LINKS).willReturn(okJson("""
                {"issues": [{"id": 1, "issueId": 10001, "type": "COVERAGE"}, {"id": 2, "issueId": 10002, "type": "COVERAGE"}],
                 "webLinks": [{"url": "https://x"}]}""")));

        var issueIds = new ZephyrClient(testManagementSettings, QUICK_RETRIES).fetchLinkedIssueIds("KAN-T1");

        assertThat(issueIds).containsExactly(10001L, 10002L);
        zephyr.verify(getRequestedFor(urlEqualTo(LINKS)).withHeader("Authorization", equalTo("Bearer zephyr-token")));
    }

    @Test
    void fetchLinkedIssueIds_shouldReturnNothing_whenTheTestCaseHasNoLinkedIssues() {
        zephyr.stubFor(get(LINKS).willReturn(okJson("{\"webLinks\": []}")));

        assertThat(new ZephyrClient(testManagementSettings, QUICK_RETRIES).fetchLinkedIssueIds("KAN-T1")).isEmpty();
    }

    @Test
    void linkIssueToTestCase_shouldPostTheIssueIdAndTheLinkType() {
        zephyr.stubFor(post("/testcases/KAN-T1/links/issues").willReturn(created()));

        new ZephyrClient(testManagementSettings, QUICK_RETRIES).linkIssueToTestCase("KAN-T1", 10001, "Relates");

        zephyr.verify(postRequestedFor(urlEqualTo("/testcases/KAN-T1/links/issues"))
                .withHeader("Authorization", equalTo("Bearer zephyr-token"))
                .withRequestBody(equalToJson("{\"issueId\": 10001, \"type\": \"Relates\"}")));
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 429, 500, 502, 503, 504})
    void fetchLinkedIssueIds_shouldRetry_whenZephyrAnswersWithATransientStatus(int status) {
        zephyr.stubFor(get(LINKS).inScenario("flaky").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(status)).willSetStateTo("recovered"));
        zephyr.stubFor(get(LINKS).inScenario("flaky").whenScenarioStateIs("recovered").willReturn(okJson("{\"issues\": [{\"issueId\": 10001}]}")));

        assertThat(new ZephyrClient(testManagementSettings, QUICK_RETRIES).fetchLinkedIssueIds("KAN-T1")).containsExactly(10001L);
        zephyr.verify(2, getRequestedFor(urlEqualTo(LINKS)));
    }

    @Test
    void fetchLinkedIssueIds_shouldFailAfterThreeAttempts_whenZephyrKeepsFailing() {
        zephyr.stubFor(get(LINKS).willReturn(notFound()));

        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings, QUICK_RETRIES).fetchLinkedIssueIds("KAN-T1"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
        zephyr.verify(3, getRequestedFor(urlEqualTo(LINKS)));
    }

    @Test
    void hasProject_shouldBeTrueForAProjectZephyrShows_andFalseAtTheFirst404() {
        zephyr.stubFor(get("/projects/KAN").willReturn(okJson("{\"id\": 10000, \"key\": \"KAN\"}")));
        zephyr.stubFor(get("/projects/NONE").willReturn(notFound()));
        var client = new ZephyrClient(testManagementSettings, QUICK_RETRIES);

        assertThat(client.hasProject("KAN")).isTrue();
        assertThat(client.hasProject("NONE")).isFalse();
        zephyr.verify(1, getRequestedFor(urlEqualTo("/projects/NONE")));
    }

    @Test
    void hasProject_shouldFail_whenZephyrKeepsAnsweringWithAnotherError() {
        zephyr.stubFor(get("/projects/KAN").willReturn(aResponse().withStatus(401)));

        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings, QUICK_RETRIES).hasProject("KAN"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(401));
    }

    @Test
    void linkIssueToTestCase_shouldFailAtOnce_whenZephyrRejectsTheRequest() {
        zephyr.stubFor(post("/testcases/KAN-T1/links/issues").willReturn(badRequest()));

        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings, QUICK_RETRIES).linkIssueToTestCase("KAN-T1", 1, "Relates"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        zephyr.verify(1, postRequestedFor(urlEqualTo("/testcases/KAN-T1/links/issues")));
    }

    @Test
    void fetchLinkedIssueIds_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingZephyr() {
        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings, QUICK_RETRIES).fetchLinkedIssueIds("../projects"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings, QUICK_RETRIES).linkIssueToTestCase("KAN-T1/links", 1, "Relates"))
                .isInstanceOf(IllegalArgumentException.class);
        zephyr.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void constructor_shouldCallZephyrWithThreeAttempts5And10SecondsApart_andA15SecondTimeout() {
        var policy = new ZephyrClient(testManagementSettings).callPolicy();

        assertThat(policy.retryPolicy()).isEqualTo(ZephyrClient.RETRY_POLICY);
        assertThat(policy.retryPolicy().maxRetries() + 1).isEqualTo(3);
        assertThat(policy.retryPolicy().delayBeforeRetry(0)).isEqualTo(5_000);
        assertThat(policy.retryPolicy().delayBeforeRetry(1)).isEqualTo(10_000);
        assertThat(policy.retryableStatusCodes()).containsExactlyInAnyOrder(404, 429, 500, 502, 503, 504);
        assertThat(policy.honoursRetryAfter()).isFalse();
        assertThat(ZephyrClient.TIMEOUT).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void constructor_shouldFailNamingTheBaseUrl_whenItIsNotConfigured() {
        when(testManagementSettings.zephyrBaseUrl()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ZEPHYR_BASE_URL is not configured in the configuration or environment variables.");
    }

    @Test
    void constructor_shouldFailNamingTheToken_whenItIsNotConfigured() {
        when(testManagementSettings.zephyrApiToken()).thenReturn(Optional.empty());

        assertThatThrownBy(() -> new ZephyrClient(testManagementSettings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ZEPHYR_API_TOKEN is not configured in the configuration or environment variables.");
    }

    @Nested
    class CreateTestCase {
        @Test
        void createTestCase_shouldCreateOnlyTheTestCase_withItsObjectiveAndPrecondition() {
            stubCreation("{\"key\": \"KAN-T5\", \"id\": 100}");

            var key = client().createTestCase(new NewTestCase("TC1", "Sum", "Logged out"), "KAN");

            assertThat(key).contains("KAN-T5");
            zephyr.verify(postRequestedFor(urlEqualTo("/testcases")).withHeader(AUTHORIZATION, equalTo(BEARER))
                    .withRequestBody(equalToJson("""
                            {"projectKey": "KAN", "name": "TC1", "objective": "Sum", "precondition": "Logged out"}""")));
            zephyr.verify(1, anyRequestedFor(anyUrl()));
        }

        @Test
        void createTestCase_shouldSendANullPrecondition_whenTheTestCaseHasNone() {
            stubCreation("{\"key\": \"KAN-T5\"}");

            client().createTestCase(new NewTestCase("TC1", "Sum", null), "KAN");

            zephyr.verify(postRequestedFor(urlEqualTo("/testcases")).withRequestBody(equalToJson("""
                    {"projectKey": "KAN", "name": "TC1", "objective": "Sum", "precondition": null}""")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"id\": 100}", "{\"key\": \"\"}", "{\"key\": null}"})
        void createTestCase_shouldReturnNoKey_whenZephyrAnswersWithoutAKey(String answer) {
            stubCreation(answer);

            var key = client().createTestCase(new NewTestCase("TC1", "Sum", null), "KAN");

            assertThat(key).isEmpty();
        }

        @Test
        void createTestCase_shouldRejectAKeyThatIsNoSinglePathSegment() {
            stubCreation("{\"key\": \"KAN-T5/links\"}");

            assertThatThrownBy(() -> client().createTestCase(new NewTestCase("TC1", "Sum", null), "KAN"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void addSteps_shouldPostTheStepsInTheirOrder_withLineBreaksAsHtml() {
            zephyr.stubFor(post(STEPS).willReturn(created()));
            var steps = List.of(new TestStep("Open the page", List.of("user\nname", "password"), "Line 1\nLine 2"),
                    new TestStep("Log in", List.of(), "Logged in"));

            client().addSteps("KAN-T5", steps);

            zephyr.verify(postRequestedFor(urlEqualTo(STEPS)).withHeader(AUTHORIZATION, equalTo(BEARER)).withRequestBody(equalToJson("""
                    {"mode": "OVERWRITE", "items": [
                      {"inline": {"description": "Open the page", "expectedResult": "Line 1<br>Line 2",
                                  "testData": "username<br>password"}},
                      {"inline": {"description": "Log in", "expectedResult": "Logged in", "testData": ""}}]}""")));
        }

        @Test
        void linkStory_shouldPostTheStoryAsALinkedIssue() {
            zephyr.stubFor(post(STORY_LINK).willReturn(created()));

            client().linkStory("KAN-T5", 123);

            zephyr.verify(postRequestedFor(urlEqualTo(STORY_LINK)).withHeader(AUTHORIZATION, equalTo(BEARER))
                    .withRequestBody(equalToJson("{\"issueId\": 123}")));
        }

        @Test
        void addStepsAndLinkStory_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingZephyr() {
            assertThatThrownBy(() -> client().addSteps("KAN-T5/links", List.of(step()))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client().linkStory("KAN-T5/links", 123)).isInstanceOf(IllegalArgumentException.class);
            zephyr.verify(0, anyRequestedFor(anyUrl()));
        }

        private void stubCreation(String answer) {
            zephyr.stubFor(post("/testcases").willReturn(created().withHeader("Content-Type", "application/json").withBody(answer)));
        }
    }

    @Nested
    class AddReviewComment {
        @Test
        void addReviewComment_shouldSetTheField_whenItIsEmpty_keepingEveryOtherFieldOfTheTestCase() {
            stubTestCase("""
                    {"key": "KAN-T1", "name": "TC1", "customFields": {"Review Comments": "", "Area": "UI"}, "labels": ["smoke"]}""");

            client().addReviewComment("KAN-T1", "Missing step\nfor logout");

            verifyUpdate("""
                    {"key": "KAN-T1", "name": "TC1", "customFields": {"Review Comments": "<p>Missing step<br>for logout</p>", "Area": "UI"},
                     "labels": ["smoke"]}""");
        }

        @ParameterizedTest
        @ValueSource(strings = {"null", "\"\""})
        void addReviewComment_shouldSetTheField_whenItHasNoComments(String noComments) {
            stubTestCase("{\"customFields\": {\"Review Comments\": %s}}".formatted(noComments));

            client().addReviewComment("KAN-T1", "First");

            verifyUpdate("{\"customFields\": {\"Review Comments\": \"<p>First</p>\"}}");
        }

        @Test
        void addReviewComment_shouldAppendAfterOneEmptyLine_whenTheFieldHasComments_keepingThemUnchanged() {
            stubTestCase("{\"customFields\": {\"Review Comments\": \"First<br>review\"}}");

            client().addReviewComment("KAN-T1", "Second\nreview");

            verifyUpdate("{\"customFields\": {\"Review Comments\": \"First<br>review<br><br><p>Second<br>review</p>\"}}");
        }

        @Test
        void htmlOf_shouldRenderTheParagraphsNestedListsAndBoldSpans_withEveryTextEscaped() {
            var markdown = """
                    **Test case review**
                    Iterations: 2 <final>

                    - **[HIGH] Coverage** (AC-1): a & b
                      Suggested fix: add "it"
                      3. nested
                    """;

            assertThat(ZephyrClient.htmlOf(markdown)).isEqualTo("""
                    <p><b>Test case review</b><br>Iterations: 2 &lt;final&gt;</p>\
                    <ul><li><b>[HIGH] Coverage</b> (AC-1): a &amp; b<br>Suggested fix: add &quot;it&quot;\
                    <ol start="3"><li>nested</li></ol></li></ul>""");
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"key\": \"KAN-T1\"}", "{\"customFields\": {}}", "{\"customFields\": null}",
                "{\"customFields\": {\"Area\": \"UI\"}}"})
        void addReviewComment_shouldFailNamingTheField_withoutAnUpdate_whenTheTestCaseLacksTheReviewCommentsField(String testCase) {
            stubTestCase(testCase);

            assertThatThrownBy(() -> client().addReviewComment("KAN-T1", "Comment"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("The test case KAN-T1 has no 'Review Comments' field: add this custom field on the Zephyr configuration "
                            + "page.");
            zephyr.verify(0, putRequestedFor(anyUrl()));
        }

        @Test
        void addReviewComment_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingZephyr() {
            assertThatThrownBy(() -> client().addReviewComment("KAN-T1/links", "Comment")).isInstanceOf(IllegalArgumentException.class);
            zephyr.verify(0, anyRequestedFor(anyUrl()));
        }
    }

    @Nested
    class AddLabels {
        @Test
        void addLabels_shouldAddOnlyTheMissingLabelsAfterTheExistingOnes_keepingEveryOtherField() {
            stubTestCase("{\"key\": \"KAN-T1\", \"labels\": [\"smoke\", \"ui\", \"smoke\"], \"priority\": {\"id\": 3}}");

            client().addLabels("KAN-T1", List.of("ui", "api", "api"));

            verifyUpdate("{\"key\": \"KAN-T1\", \"labels\": [\"smoke\", \"ui\", \"api\"], \"priority\": {\"id\": 3}}");
        }

        @Test
        void addLabels_shouldSetTheLabels_whenTheTestCaseHasNone() {
            stubTestCase("{\"key\": \"KAN-T1\"}");

            client().addLabels("KAN-T1", List.of("regression"));

            verifyUpdate("{\"key\": \"KAN-T1\", \"labels\": [\"regression\"]}");
        }
    }

    @Nested
    class ChangeStatus {
        private static final String STATUSES = "/statuses?projectKey=KAN&statusType=TEST_CASE&maxResults=1000&startAt=0";

        @Test
        void changeStatus_shouldSetTheFirstTestCaseStatusOfTheNameInAnyCase_thatIsNotArchived() {
            stubStatuses("""
                    [{"id": 1, "name": "Approved", "archived": true}, {"id": 2, "name": "APPROVED", "archived": false},
                     {"id": 3, "name": "approved"}, {"id": 4, "name": "Draft"}]""");
            stubTestCase("{\"key\": \"KAN-T1\", \"status\": {\"id\": 4, \"self\": \"https://zephyr/statuses/4\"}, \"name\": \"TC1\"}");

            client().changeStatus("KAN", "KAN-T1", "Approved");

            zephyr.verify(getRequestedFor(urlEqualTo(STATUSES)).withHeader(AUTHORIZATION, equalTo(BEARER)));
            verifyUpdate("{\"key\": \"KAN-T1\", \"status\": {\"id\": 2}, \"name\": \"TC1\"}");
        }

        @Test
        void changeStatus_shouldEncodeTheProjectKeyInTheQuery() {
            zephyr.stubFor(get(urlPathEqualTo("/statuses")).willReturn(okJson("{\"values\": [{\"id\": 2, \"name\": \"Draft\"}]}")));
            zephyr.stubFor(get(urlPathEqualTo("/testcases/KAN-T1")).willReturn(okJson("{}")));
            zephyr.stubFor(put(urlPathEqualTo("/testcases/KAN-T1")).willReturn(ok()));

            client().changeStatus("K&N=1", "KAN-T1", "Draft");

            zephyr.verify(getRequestedFor(urlEqualTo("/statuses?projectKey=K%26N%3D1&statusType=TEST_CASE&maxResults=1000&startAt=0")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"[{\"id\": 1, \"name\": \"Approved\", \"archived\": true}, {\"id\": 2, \"name\": \"Draft\"}]", "[]",
                "[{\"name\": \"Approved\"}, {\"id\": 3, \"name\": \"Approved\"}]"})
        void changeStatus_shouldFailWithoutReadingTheTestCase_whenNoActiveStatusOfTheNameHasAnId(String statuses) {
            stubStatuses(statuses);

            assertThatThrownBy(() -> client().changeStatus("KAN", "KAN-T1", "Approved"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Status 'Approved' is not a valid test case status.");
            zephyr.verify(0, getRequestedFor(urlPathEqualTo("/testcases/KAN-T1")));
            zephyr.verify(0, putRequestedFor(anyUrl()));
        }

        @Test
        void changeStatus_shouldReadTheCatalogWithinFiveSeconds() {
            assertThat(ZephyrClient.READ_TIMEOUT).isEqualTo(Duration.ofSeconds(5));
        }

        private void stubStatuses(String values) {
            zephyr.stubFor(get(urlEqualTo(STATUSES)).willReturn(okJson("{\"values\": %s}".formatted(values))));
        }
    }

    @Nested
    class ListTestCases {

        @BeforeEach
        void stubCatalog() {
            zephyr.stubFor(get(urlEqualTo(STATUSES)).willReturn(okJson("""
                    {"values": [{"id": 1, "name": "Draft"}, {"id": 2, "name": "Approved"}]}""")));
        }

        @Test
        void listTestCases_shouldListEveryPage_withTheStepsOfEachTestCaseAndItsStatusNameFromTheCatalog() {
            stubPage(FIRST_PAGE, false, """
                    {"key": "KAN-T1", "name": "Login", "objective": "Log in", "precondition": "A user", "labels": ["ui", "smoke"],
                     "status": {"id": 2, "self": "https://zephyr/statuses/2"}}""");
            stubPage(SECOND_PAGE, true, """
                    {"key": "KAN-T2", "name": "Logout", "status": {"id": 1}}""");
            stubSteps("KAN-T1", """
                    [{"inline": {"description": "Submit", "testData": "user: a<br>password: b", "expectedResult": "Shown<br>Welcome"}},
                     {"inline": {"description": "Wait", "testData": "a<br>", "expectedResult": "Done"}}]""");
            stubSteps("KAN-T2", """
                    [{"inline": {"description": "Leave"}}, {}]""");

            var listed = client().listTestCases("KAN");

            assertThat(listed).containsExactly(
                    new ListedTestCase(new StoredTestCase("KAN-T1", List.of("ui", "smoke"), "Login", "Log in", "", "A user",
                            List.of(new TestStep("Submit", List.of("user: a", "password: b"), "Shown\nWelcome"),
                                    new TestStep("Wait", List.of("a", ""), "Done")), null, List.of()), "Approved"),
                    new ListedTestCase(new StoredTestCase("KAN-T2", List.of(), "Logout", "", "", null,
                            List.of(new TestStep("Leave", List.of(""), ""), new TestStep("", List.of(""), "")), null, List.of()), "Draft"));
            zephyr.verify(getRequestedFor(urlEqualTo(STATUSES)).withHeader(AUTHORIZATION, equalTo(BEARER)));
            zephyr.verify(getRequestedFor(urlEqualTo(FIRST_PAGE)).withHeader(AUTHORIZATION, equalTo(BEARER)));
            zephyr.verify(getRequestedFor(urlEqualTo(stepsOf("KAN-T1"))).withHeader(AUTHORIZATION, equalTo(BEARER)));
        }

        @Test
        void listTestCases_shouldTakeTheParametersOfTheCallToTestStepsAsTheOneDataRow_andNoStepOfThem() {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1", "name": "Login", "status": {"id": 2}}""");
            stubSteps("KAN-T1", """
                    [{"id": 1, "inline": null,
                      "testCase": {"testCaseKey": "KAN-T9", "parameters": [{"name": "user", "type": "MANUAL_INPUT", "value": "alice"}]}},
                     {"id": 2, "inline": {"description": "Submit", "testData": "", "expectedResult": "Shown"}, "testCase": null},
                     {"id": 3, "inline": null, "testCase": {"testCaseKey": "KAN-T8", "parameters": [{"name": "role", "type": "MANUAL_INPUT"}]}}]""");

            var testCase = client().listTestCases("KAN").getFirst().testCase();

            assertThat(testCase.steps()).containsExactly(new TestStep("Submit", List.of(""), "Shown"));
            assertThat(testCase.dataTable()).containsExactly(List.of(new DataEntry("user", "alice"), new DataEntry("role", "")));
        }

        @Test
        void listTestCases_shouldReadEveryInlineStep_whenZephyrAnswersItWithANullTestCaseAsItDoes() {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1", "name": "Login", "status": {"id": 2}}""");
            stubSteps("KAN-T1", """
                    [{"id": 1, "inline": {"description": "Open", "testData": "url: a", "expectedResult": "Shown"}, "testCase": null},
                     {"id": 2, "inline": {"description": "Submit", "testData": null, "expectedResult": "Done"}, "testCase": null}]""");

            var testCase = client().listTestCases("KAN").getFirst().testCase();

            assertThat(testCase.steps()).containsExactly(new TestStep("Open", List.of("url: a"), "Shown"),
                    new TestStep("Submit", List.of(""), "Done"));
            assertThat(testCase.dataTable()).isEmpty();
        }

        @Test
        void listTestCases_shouldNameNoStatus_whenTheCatalogHasNoStatusOfThatIdOrTheTestCaseNoStatus() {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1", "status": {"id": 9}}, {"key": "KAN-T2"}""");
            stubSteps("KAN-T1", "[]");
            stubSteps("KAN-T2", "[]");

            assertThat(client().listTestCases("KAN")).extracting(ListedTestCase::status).containsExactly("", "");
        }

        @Test
        void listTestCases_shouldReadOnePage_whenItDoesNotSayWhetherItIsTheLast() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson("{\"values\": []}")));

            assertThat(client().listTestCases("KAN")).isEmpty();
            zephyr.verify(0, getRequestedFor(urlEqualTo(SECOND_PAGE)));
        }

        @Test
        void listTestCases_shouldEncodeTheProjectKeyInTheQueries() {
            zephyr.stubFor(get(urlPathEqualTo("/statuses")).willReturn(okJson("{\"values\": []}")));
            zephyr.stubFor(get(urlPathEqualTo("/testcases")).willReturn(okJson("{\"values\": [], \"isLast\": true}")));

            client().listTestCases("K&N=1");

            zephyr.verify(getRequestedFor(urlEqualTo("/testcases?projectKey=K%26N%3D1&maxResults=100&startAt=0")));
            zephyr.verify(getRequestedFor(urlEqualTo("/statuses?projectKey=K%26N%3D1&statusType=TEST_CASE&maxResults=1000&startAt=0")));
        }

        @Test
        void listTestCases_shouldFailWithoutReadingAnySteps_whenATestCaseHasNoKey() {
            stubPage(FIRST_PAGE, true, """
                    {"name": "Login"}""");

            assertThatThrownBy(() -> client().listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Zephyr listed a test case without the text of its 'key'");
            zephyr.verify(0, getRequestedFor(urlPathMatching("/testcases/.*/teststeps")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "{\"values\": null}", "{\"values\": [{\"key\": \"KAN-T1\", \"labels\": \"ui\"}]}"})
        void listTestCases_shouldFail_whenAPageIsMalformed(String page) {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson(page)));
            stubSteps("KAN-T1", "[]");

            assertThatThrownBy(() -> client().listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Zephyr answered");
        }

        @ParameterizedTest
        @ValueSource(strings = {"null", "[\"Open\"]", "[{\"inline\": null}]", "[{\"inline\": \"Open\"}]",
                "[{\"inline\": null, \"testCase\": null}]", "[{\"inline\": null, \"testCase\": \"KAN-T9\"}]"})
        void listTestCases_shouldFail_whenTheStepsOfATestCaseAreMalformed(String steps) {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1"}""");
            stubSteps("KAN-T1", steps);

            assertThatThrownBy(() -> client().listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Zephyr answered");
        }

        @Test
        void listTestCases_shouldFail_whenTheStepsAnswerIsNoObject() {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1"}""");
            zephyr.stubFor(get(urlEqualTo(stepsOf("KAN-T1"))).willReturn(okJson("[]")));

            assertThatThrownBy(() -> client().listTestCases("KAN")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Zephyr answered the steps of a listing with no JSON object");
        }

        @Test
        void listTestCases_shouldRetryAPage_whenZephyrAnswersWithATransientStatus() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).inScenario("flaky").whenScenarioStateIs(STARTED)
                    .willReturn(aResponse().withStatus(503)).willSetStateTo("recovered"));
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).inScenario("flaky").whenScenarioStateIs("recovered")
                    .willReturn(okJson("{\"values\": [], \"isLast\": true}")));

            assertThat(client().listTestCases("KAN")).isEmpty();
            zephyr.verify(2, getRequestedFor(urlEqualTo(FIRST_PAGE)));
        }

        @Test
        void listTestCases_shouldFail_whenZephyrRefusesThePage() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(aResponse().withStatus(401)));

            assertThatThrownBy(() -> client().listTestCases("KAN"))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(401));
        }

        @Test
        void listTestCases_shouldGiveUp_whenAStepReadTakesLongerThanTheReadTimeout() {
            stubPage(FIRST_PAGE, true, """
                    {"key": "KAN-T1"}""");
            zephyr.stubFor(get(urlEqualTo(stepsOf("KAN-T1"))).willReturn(okJson("{\"values\": []}").withFixedDelay(2_000)));
            var client = new ZephyrClient(testManagementSettings, new RetryPolicy(0, 1, 0, 2), Duration.ofMillis(200));

            assertThatThrownBy(() -> client.listTestCases("KAN")).isInstanceOf(HttpCallException.class)
                    .hasRootCauseInstanceOf(HttpTimeoutException.class);
        }
    }

    @Nested
    class ReadyForExecution {
        private static final List<String> LABELS = List.of("automated", "api");

        @BeforeEach
        void stubCatalog() {
            zephyr.stubFor(get(urlEqualTo(STATUSES)).willReturn(okJson("""
                    {"values": [{"id": 1, "name": "Draft"}, {"id": 3, "name": "approved", "archived": true},
                                {"id": 2, "name": "Approved"}]}""")));
        }

        @Test
        void readyByLabel_shouldGroupTheApprovedTestCasesUnderEachGivenLabel_inTheOrderATestCaseFirstCarriedIt() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson("""
                    {"values": [{"key": "KAN-T1", "labels": ["api"], "status": {"id": 2}},
                                {"key": "KAN-T2", "labels": ["ui", "api", "automated"], "status": {"id": 2}},
                                {"key": "KAN-T3", "labels": ["automated"], "status": {"id": 1}},
                                {"key": "KAN-T4", "labels": ["automated"], "status": {"id": 3}},
                                {"key": "KAN-T5", "labels": ["ui"], "status": {"id": 2}},
                                {"key": "KAN-T6", "labels": ["automated"]}],
                     "maxResults": 100, "isLast": true}""")));
            stubSteps("KAN-T1", "[]");
            stubSteps("KAN-T2", """
                    [{"inline": {"description": "Call", "testData": "id: 1", "expectedResult": "200"}}]""");

            var byLabel = client().readyForExecutionByLabel("KAN", LABELS);

            var first = new StoredTestCase("KAN-T1", List.of("api"), "", "", "", null, List.of(), null, List.of());
            var second = new StoredTestCase("KAN-T2", List.of("ui", "api", "automated"), "", "", "", null,
                    List.of(new TestStep("Call", List.of("id: 1"), "200")), null, List.of());
            assertThat(byLabel).containsExactly(entry("api", List.of(first, second)), entry("automated", List.of(second)));
            zephyr.verify(1, getRequestedFor(urlEqualTo(stepsOf("KAN-T2"))).withHeader(AUTHORIZATION, equalTo(BEARER)));
            zephyr.verify(0, getRequestedFor(urlPathMatching("/testcases/KAN-T[3-6]/teststeps")));
            zephyr.verify(getRequestedFor(urlEqualTo(STATUSES)).withHeader(AUTHORIZATION, equalTo(BEARER)));
        }

        @Test
        void readyByLabel_shouldGiveNoLabel_whenNoReadyTestCaseCarriesOne() {
            stubPage(FIRST_PAGE, true, "{\"key\": \"KAN-T1\", \"labels\": [\"ui\"], \"status\": {\"id\": 2}}");

            assertThat(client().readyForExecutionByLabel("KAN", LABELS)).isEmpty();
        }

        @Test
        void readyByLabelPages_shouldAskForEachNextPageAfterAsManyTestCasesAsTheLastPageHeld() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson("""
                    {"values": [{"key": "KAN-T1", "labels": ["api"], "status": {"id": 2}}], "maxResults": 1, "isLast": false}""")));
            zephyr.stubFor(get(urlEqualTo("/testcases?projectKey=KAN&maxResults=100&startAt=1")).willReturn(okJson("""
                    {"values": [{"key": "KAN-T2", "labels": ["api"], "status": {"id": 2}}], "maxResults": 1, "isLast": true}""")));
            stubSteps("KAN-T1", "[]");
            stubSteps("KAN-T2", "[]");

            var byLabel = client().readyForExecutionByLabel("KAN", LABELS);

            assertThat(byLabel.get("api")).extracting(StoredTestCase::key).containsExactly("KAN-T1", "KAN-T2");
            zephyr.verify(1, getRequestedFor(urlEqualTo(FIRST_PAGE)));
        }

        @ParameterizedTest
        @ValueSource(strings = {"0", "null", "-5", "\"1\""})
        void readyByLabelPages_shouldKeepThePageSize_whenAPageNamesNoPositiveSize(String maxResults) {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson("""
                    {"values": [], "maxResults": %s, "isLast": false}""".formatted(maxResults))));
            zephyr.stubFor(get(urlEqualTo(SECOND_PAGE)).willReturn(okJson("""
                    {"values": [], "maxResults": 100, "isLast": true}""")));

            assertThat(client().readyForExecutionByLabel("KAN", LABELS)).isEmpty();
            zephyr.verify(1, getRequestedFor(urlEqualTo(SECOND_PAGE)));
        }

        @Test
        void readyByLabelPages_shouldFail_whenAPageDoesNotNameItsSize() {
            zephyr.stubFor(get(urlEqualTo(FIRST_PAGE)).willReturn(okJson("{\"values\": [], \"isLast\": true}")));

            assertThatThrownBy(() -> client().readyForExecutionByLabel("KAN", LABELS)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Zephyr answered a listing page without its 'maxResults'");
        }

        @Test
        void readyByLabel_shouldFailWithoutListing_whenTheProjectHasNoActiveApprovedStatus() {
            zephyr.stubFor(get(urlEqualTo(STATUSES)).willReturn(okJson("""
                    {"values": [{"id": 1, "name": "Draft"}, {"id": 3, "name": "Approved", "archived": true}]}""")));

            assertThatThrownBy(() -> client().readyForExecutionByLabel("KAN", LABELS)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Status 'Approved' is not a valid test case status.");
            zephyr.verify(0, getRequestedFor(urlPathEqualTo("/testcases")));
        }

        @Test
        void readyByLabel_shouldNotReadTheLabelsOfATestCaseThatIsNotReady() {
            stubPage(FIRST_PAGE, true, "{\"key\": \"KAN-T1\", \"labels\": \"api\", \"status\": {\"id\": 1}}");

            assertThat(client().readyForExecutionByLabel("KAN", LABELS)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"key\": \"KAN-T1\", \"status\": null}",
                "{\"key\": \"KAN-T1\", \"status\": {\"id\": 2}, \"labels\": \"api\"}"})
        void readyByLabel_shouldFail_whenATestCaseIsMalformed(String testCase) {
            stubPage(FIRST_PAGE, true, testCase);

            assertThatThrownBy(() -> client().readyForExecutionByLabel("KAN", LABELS)).isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Zephyr answered a listing whose");
        }
    }

    @Nested
    class TestCaseByKey {
        private static final String MISSING = "/testcases/KAN-T9";

        @Test
        void byKey_shouldReadTheTestCaseWithItsSteps() {
            zephyr.stubFor(get(TEST_CASE).willReturn(okJson("""
                    {"key": "KAN-T1", "name": "Login", "objective": "Log in", "precondition": "A user", "labels": ["api"]}""")));
            stubSteps("KAN-T1", """
                    [{"inline": {"description": "Submit", "testData": "user: a", "expectedResult": "Shown"}}]""");

            assertThat(client().testCaseByKey("KAN-T1")).isEqualTo(new StoredTestCase("KAN-T1", List.of("api"), "Login", "Log in", "",
                    "A user", List.of(new TestStep("Submit", List.of("user: a"), "Shown")), null, List.of()));
            zephyr.verify(getRequestedFor(urlEqualTo(TEST_CASE)).withHeader(AUTHORIZATION, equalTo(BEARER)));
        }

        @Test
        void byKey_shouldFailAsNotFoundAtOnce_whenZephyrHasNoTestCaseOfTheKey() {
            zephyr.stubFor(get(MISSING).willReturn(notFound()));

            assertThatThrownBy(() -> client().testCaseByKey("KAN-T9")).isInstanceOf(TestCaseNotFoundException.class)
                    .hasMessage("Test case KAN-T9 was not found.")
                    .cause().isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(404));
            zephyr.verify(1, getRequestedFor(urlEqualTo(MISSING)));
        }

        @Test
        void byKey_shouldFailWithTheHttpFailure_whenZephyrRefusesTheReadOtherwise() {
            zephyr.stubFor(get(MISSING).willReturn(aResponse().withStatus(403)));

            assertThatThrownBy(() -> client().testCaseByKey("KAN-T9"))
                    .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(403));
        }

        @Test
        void byKey_shouldRetryEveryOtherTransientStatus() {
            zephyr.stubFor(get(TEST_CASE).inScenario("flaky").whenScenarioStateIs(STARTED)
                    .willReturn(aResponse().withStatus(503)).willSetStateTo("recovered"));
            zephyr.stubFor(get(TEST_CASE).inScenario("flaky").whenScenarioStateIs("recovered").willReturn(okJson("{\"key\": \"KAN-T1\"}")));
            stubSteps("KAN-T1", "[]");

            assertThat(client().testCaseByKey("KAN-T1").key()).isEqualTo("KAN-T1");
            assertThat(client().lookupPolicy().retryableStatusCodes()).containsExactlyInAnyOrder(429, 500, 502, 503, 504);
            zephyr.verify(2, getRequestedFor(urlEqualTo(TEST_CASE)));
        }

        @Test
        void byKey_shouldRejectAKeyThatIsNoSinglePathSegment_withoutCallingZephyr() {
            assertThatThrownBy(() -> client().testCaseByKey("../KAN-T1")).isInstanceOf(IllegalArgumentException.class);
            zephyr.verify(0, anyRequestedFor(anyUrl()));
        }
    }

    @Nested
    class TestPlan {

        @Test
        void testPlan_shouldCreateANotExecutedTestCycle_andReturnItsKey() {
            zephyr.stubFor(post("/testcycles").willReturn(okJson("{\"key\": \"KAN-R1\", \"id\": 5001}")));

            assertThat(client().createTestPlan("KAN", "Automated Test Execution - 2026-05-04 10:33:56")).contains("KAN-R1");
            zephyr.verify(postRequestedFor(urlEqualTo("/testcycles")).withHeader(AUTHORIZATION, equalTo(BEARER))
                    .withRequestBody(equalToJson("""
                            {"projectKey": "KAN", "name": "Automated Test Execution - 2026-05-04 10:33:56",
                             "statusName": "Not executed"}""")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"key\": \"\"}", "{\"key\": null}", "{\"key\": 7}"})
        void testPlan_shouldFail_whenZephyrAnswersWithoutAKey(String answer) {
            zephyr.stubFor(post("/testcycles").willReturn(okJson(answer)));

            assertThatThrownBy(() -> client().createTestPlan("KAN", "Run")).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Failed to retrieve test cycle key from Zephyr API response.");
        }
    }

    @Nested
    class TestExecutions {
        private static final String EXECUTIONS = "/testexecutions";
        private static final String EXECUTION_LINKS = "/testexecutions/6001/links/issues";

        @BeforeEach
        void stubExecutions() {
            zephyr.stubFor(post(EXECUTIONS).willReturn(okJson("{\"id\": 6001}")));
            zephyr.stubFor(post(EXECUTION_LINKS).willReturn(okJson("{}")));
        }

        @Test
        void executions_shouldRecordAFailedRun_withItsStepsPaddedToTheTestCase_theIncidentInTheComment_andItsIssuesLinked() {
            stubSteps("KAN-T1", "[{}, {}, {}]");
            var incident = new IncidentCreationResult(null, 10_077L, "KAN-77",
                    List.of(new DuplicateIssue("10042", "KAN-42", "Same"), new DuplicateIssue("", "KAN-43", "Close")));
            var steps = List.of(new StepRun("Open", List.of(), "Shown", "Shown", SUCCESS, "", Instant.parse("2026-05-04T10:33:56.250+02:00"), null),
                    new StepRun("Submit", List.of("user: a"), "Welcome", "Error page", FAILURE, "Login refused", null, null));

            client().createTestExecutions(List.of(run(steps, FAILED, incident)), "KAN", "KAN-R1");

            zephyr.verify(postRequestedFor(urlEqualTo(EXECUTIONS)).withHeader(AUTHORIZATION, equalTo(BEARER))
                    .withRequestBody(equalToJson("""
                    {"projectKey": "KAN", "testCaseKey": "KAN-T1", "testCycleKey": "KAN-R1", "statusName": "Fail",
                     "comment": "Step 2 failed<br><br>Incident created: KAN-77<br><br>Potential duplicates found: KAN-42, KAN-43",
                     "testScriptResults": [
                       {"statusName": "Pass", "actualResult": "Shown", "actualStartDate": "2026-05-04T08:33:56Z"},
                       {"statusName": "Fail", "actualResult": "Login refused"},
                       {"statusName": "Not Executed", "actualResult": "This step was not executed because a previous step failed."}],
                     "actualStartDate": "2026-05-04T10:33:00Z", "actualEndDate": "2026-05-04T10:34:00Z"}""")));
            zephyr.verify(1, postRequestedFor(urlEqualTo(EXECUTION_LINKS)).withRequestBody(equalToJson("{\"issueId\": 10077}")));
            zephyr.verify(1, postRequestedFor(urlEqualTo(EXECUTION_LINKS)).withRequestBody(equalToJson("{\"issueId\": \"10042\"}")));
            zephyr.verify(2, postRequestedFor(urlEqualTo(EXECUTION_LINKS)));
        }

        @Test
        void executions_shouldRecordAPassedRunWithoutTheGeneralError_namingAnIncidentWithoutLinkingOneWithoutAnId() {
            stubSteps("KAN-T1", "[]");
            var steps = List.of(new StepRun("Open", List.of(), "Shown", "Shown", SUCCESS, "", null, null));

            client().createTestExecutions(List.of(run(steps, PASSED, new IncidentCreationResult(null, null, "KAN-77", List.of()))), "KAN",
                    "KAN-R1");

            zephyr.verify(postRequestedFor(urlEqualTo(EXECUTIONS)).withRequestBody(equalToJson("""
                    {"projectKey": "KAN", "testCaseKey": "KAN-T1", "testCycleKey": "KAN-R1", "statusName": "Pass",
                     "comment": "Incident created: KAN-77", "testScriptResults": [{"statusName": "Pass", "actualResult": "Shown"}],
                     "actualStartDate": "2026-05-04T10:33:00Z", "actualEndDate": "2026-05-04T10:34:00Z"}""")));
            zephyr.verify(0, postRequestedFor(urlEqualTo(EXECUTION_LINKS)));
        }

        @Test
        void executions_shouldLinkNeitherAnIncidentIdOfZeroNorADuplicateWithoutAnId_commentingOnlyTheDuplicatesOfAnIncidentWithoutKey() {
            stubSteps("KAN-T1", "[]");
            var incident = new IncidentCreationResult(null, 0L, null, List.of(new DuplicateIssue(null, "KAN-43", "Close")));

            client().createTestExecutions(List.of(run(List.of(), FAILED, incident)), "KAN", "KAN-R1");

            zephyr.verify(postRequestedFor(urlEqualTo(EXECUTIONS))
                    .withRequestBody(matchingJsonPath("$.comment", equalTo("Step 2 failed<br><br>Potential duplicates found: KAN-43"))));
            zephyr.verify(0, postRequestedFor(urlEqualTo(EXECUTION_LINKS)));
        }

        @Test
        void executions_shouldRecordEveryResultInItsOwnExecution_withAnErrorRunAsFailed() {
            stubSteps("KAN-T1", "[]");

            client().createTestExecutions(List.of(run(List.of(), PASSED, null), run(List.of(), ERROR, null)), "KAN", "KAN-R1");

            zephyr.verify(1, postRequestedFor(urlEqualTo(EXECUTIONS)).withRequestBody(matchingJsonPath("$.statusName", equalTo("Pass")))
                    .withRequestBody(matchingJsonPath("$.comment", equalTo(""))));
            zephyr.verify(1, postRequestedFor(urlEqualTo(EXECUTIONS)).withRequestBody(matchingJsonPath("$.statusName", equalTo("Fail")))
                    .withRequestBody(matchingJsonPath("$.comment", equalTo("Step 2 failed"))));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"id\": 0}", "{\"id\": \"\"}", "{\"id\": null}"})
        void executions_shouldLinkNoIssue_whenZephyrAnswersWithoutAnExecutionId(String answer) {
            zephyr.stubFor(post(EXECUTIONS).willReturn(okJson(answer)));
            stubSteps("KAN-T1", "[]");

            client().createTestExecutions(List.of(run(List.of(), FAILED, new IncidentCreationResult(null, 10_077L, "KAN-77", List.of()))),
                    "KAN", "KAN-R1");

            zephyr.verify(0, postRequestedFor(urlPathMatching("/testexecutions/.*/links/issues")));
        }

        @Test
        void absentTimes_shouldBeLeftOut() {
            stubSteps("KAN-T1", "[]");
            var steps = List.of(new StepRun("Step 1", List.of(), "", "OK", SUCCESS, "", null, null));
            var result = new TestCaseRun(steps, "KAN-T1", "TC1", PASSED, "", List.of(), Instant.parse("2023-01-01T10:00:00Z"), null, null,
                    null, null, null, List.of());

            client().createTestExecutions(List.of(result), "KAN", "KAN-R1");

            zephyr.verify(postRequestedFor(urlEqualTo(EXECUTIONS)).withRequestBody(equalToJson("""
                    {"projectKey": "KAN", "testCaseKey": "KAN-T1", "testCycleKey": "KAN-R1", "statusName": "Pass", "comment": "",
                     "testScriptResults": [{"statusName": "Pass", "actualResult": "OK"}], "actualStartDate": "2023-01-01T10:00:00Z"}""")));
        }

        @Test
        void stepTimestamps_shouldBeSentInUtcToTheSecond() {
            stubSteps("KAN-T1", "[]");
            var steps = List.of(new StepRun("Step 1", List.of(), "", "OK", SUCCESS, "", Instant.parse("2023-01-01T10:00:05.999Z"),
                    Instant.parse("2023-01-01T10:00:09Z")));

            client().createTestExecutions(List.of(run(steps, PASSED, null)), "KAN", "KAN-R1");

            zephyr.verify(postRequestedFor(urlEqualTo(EXECUTIONS))
                    .withRequestBody(matchingJsonPath("$.testScriptResults[0].actualStartDate", equalTo("2023-01-01T10:00:05Z")))
                    .withRequestBody(matchingJsonPath("$.testScriptResults[0].actualEndDate", equalTo("2023-01-01T10:00:09Z"))));
        }

        private static TestCaseRun run(List<StepRun> steps, TestExecutionStatus status, IncidentCreationResult incident) {
            return new TestCaseRun(steps, "KAN-T1", "Login", status, "Step 2 failed", List.of(), Instant.parse("2026-05-04T10:33:00Z"),
                    Instant.parse("2026-05-04T10:34:00Z"), null, incident, null, null, List.of());
        }
    }

    @Test
    void readModifyWrite_shouldFail_whenZephyrAnswersWithNoTestCaseObject() {
        zephyr.stubFor(get(TEST_CASE).willReturn(okJson("[]")));

        assertThatThrownBy(() -> client().addLabels("KAN-T1", List.of("ui")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no test case object");
        zephyr.verify(0, putRequestedFor(anyUrl()));
    }

    private ZephyrClient client() {
        return new ZephyrClient(testManagementSettings, QUICK_RETRIES);
    }

    private void stubPage(String url, boolean isLast, String testCases) {
        zephyr.stubFor(get(urlEqualTo(url)).willReturn(okJson("""
                {"values": [%s], "maxResults": 100, "isLast": %s}""".formatted(testCases, isLast))));
    }

    private void stubSteps(String testCaseKey, String steps) {
        zephyr.stubFor(get(urlEqualTo(stepsOf(testCaseKey))).willReturn(okJson("{\"values\": %s}".formatted(steps))));
    }

    private static String stepsOf(String testCaseKey) {
        return "/testcases/%s/teststeps?maxResults=1000".formatted(testCaseKey);
    }

    private static TestStep step() {
        return new TestStep("Open the page", List.of(), "The page is shown");
    }

    private void stubTestCase(String testCase) {
        zephyr.stubFor(get(TEST_CASE).willReturn(okJson(testCase)));
        zephyr.stubFor(put(TEST_CASE).willReturn(ok()));
    }

    private void verifyUpdate(String testCase) {
        zephyr.verify(1, putRequestedFor(urlEqualTo(TEST_CASE)).withHeader(AUTHORIZATION, equalTo(BEARER))
                .withRequestBody(equalToJson(testCase)));
    }
}
