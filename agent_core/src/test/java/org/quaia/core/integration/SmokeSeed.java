// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.dto.TestCaseRun;
import org.quaia.core.dto.TestCaseRun.StepRun;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.integration.JiraRestDouble.CustomFieldValue;
import org.quaia.core.utils.JsonMappers;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedMap;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.unmodifiableSequencedMap;
import static java.util.stream.Collectors.joining;

/** The project, story, test cases, documents and failed run the smoke stacks and the smoke mocks of the A/B stack are seeded with. */
public final class SmokeSeed {
    public static final String PROJECT_KEY = "HARNESS";
    public static final String STORY_KEY = "HARNESS-1";
    public static final String CLOSED_ISSUE_KEY = "HARNESS-2";
    public static final String STORY = """
            {"key": "HARNESS-1", "id": "10001", "fields": {"project": {"key": "HARNESS", "id": "10000"}, "issuetype": {"name": "Story"},
             "summary": "User can reset their password via an emailed link",
             "description": "As a registered user I want to reset my password through a link sent to my email so that I can regain \
            access when I forget it.\\n\\nProject Key: HARNESS\\nIssue ID (numeric): 10001\\n\\nAcceptance Criteria:\\n1. Submitting a \
            registered email address on the 'Forgot password' form sends an email with a single-use password-reset link that is valid \
            for 60 minutes.\\n2. Opening a reset link more than 60 minutes after it was sent shows the message 'This reset link has \
            expired' and a 'Request a new link' button.",
             "attachment": [{"filename": "reset-policy.md", "mimeType": "text/plain"},
                            {"filename": "reset-request.json", "mimeType": "application/json"}]}}""";
    public static final String POLICY_ATTACHMENT_NAME = "reset-policy.md";
    public static final String POLICY_ATTACHMENT = """
            Password reset policy
            - A reset link stays valid for 60 minutes.
            - At most 3 reset requests per account per hour.
            """;
    public static final String JSON_ATTACHMENT_NAME = "reset-request.json";
    public static final String JSON_ATTACHMENT = "{\"email\": \"user@example.com\", \"locale\": \"en-GB\"}";
    /** A story whose description names its only attachment and which has a value in the first configured additional field. */
    public static final String DISPLAY_NAME_STORY_KEY = "HARNESS-3";
    public static final String DISPLAY_NAME_ATTACHMENT_NAME = "display-name-rules.md";
    public static final String DISPLAY_NAME_ATTACHMENT = """
            Display name rules
            - 3 to 30 characters.
            - Letters, digits, spaces and hyphens only.
            """;
    public static final String BUSINESS_RULES_FIELD_ID = "customfield_10101";
    public static final String BUSINESS_RULES_VALUE = "A display name must be unique within the workspace, ignoring letter case.";
    public static final String COMPLIANCE_NOTES_FIELD_ID = "customfield_10202";
    /** A story with a summary and an empty description. */
    public static final String UNDESCRIBED_STORY_KEY = "HARNESS-4";
    /**
     * The story the A/B suite designs test cases for. Lists under Context and Notes, a comment and an attachment hold no acceptance
     * criteria; the two lists under the upper-case heading hold eight: nested items and a length limit (1), a count limit with a message
     * only the attachment states (2), a Given/When/Then scenario (3), value classes (4), two contradictions (3 and 5, 6 and 7) and a
     * permission scenario (8). A configured additional field states a rule of criterion 1.
     */
    public static final String DESIGN_STORY_KEY = "HARNESS-5";
    public static final String DESIGN_ATTACHMENT_NAME = "address-rules.md";
    public static final String DESIGN_ATTACHMENT = """
            Address book rules
            - Message when the limit of saved addresses is reached: 'You can save up to 5 addresses. Delete one to add another.'
            - The 'Save address' button stays disabled until every mandatory field of the 'Add address' form is filled.
            """;
    public static final String DESIGN_BUSINESS_RULE = "An address label may contain letters, digits and spaces only.";
    /** A comment on the design story that asks for more than its criteria do; a design never reads comments. */
    public static final String DESIGN_STORY_COMMENT = "Please also let customers export their saved addresses as a CSV file.";
    private static final String PROJECT_ID = "10000";
    private static final String DESIGN_STORY_ID = "10005";
    private static final String DESIGN_STORY_SUMMARY = "Customer can manage saved delivery addresses";
    private static final String DESIGN_STORY_DESCRIPTION = """
            As a customer I want to manage my saved delivery addresses so that I can check out faster.

            Context:
            - The address book is opened from the account menu.
            - The checkout uses the saved addresses; it is not part of this story.

            ACCEPTANCE CRITERIA
            Adding an address:
            1. A customer can add a delivery address on the 'Add address' form:
               - street, city and postal code are mandatory;
               - the label is optional and has at most 20 characters;
               - the saved address appears in the address list.
            2. A customer can save at most 5 addresses; saving a sixth one is refused with the message that %s defines.
            3. Given a customer with two saved addresses, when they mark the second one as default, then it is shown first in the \
            address list and the first one is no longer marked as default.
            4. The postal code is accepted when it has exactly 5 digits and rejected in any other format with the message 'Enter a \
            valid postal code'.

            Managing the address list:
            1. The address list shows the most recently added address first.
            2. A customer can delete any saved address after confirming the 'Delete this address?' dialog.
            3. The default address cannot be deleted.
            4. Only the customer who saved an address can change it: opening the edit page of another customer's address shows the \
            message 'You cannot change this address'.

            Notes:
            - Validation of addresses by the postal service is planned for a later story.
            - The mobile app gets the address book in a later release.""".formatted(DESIGN_ATTACHMENT_NAME);
    /**
     * The story whose acceptance criteria list is the value of its additional field named "Acceptance criteria": four criteria, the
     * second with nested items; the lists under Context and Notes in its description hold none.
     */
    public static final String FIELD_CRITERIA_STORY_KEY = "HARNESS-6";
    public static final String ACCEPTANCE_CRITERIA_FIELD_ID = "customfield_10303";
    public static final String ACCEPTANCE_CRITERIA_FIELD_NAME = "Acceptance criteria";
    public static final String FIELD_CRITERIA = """
            1. A customer can enter a discount code on the 'Payment' page and apply it with the 'Apply' button.
            2. A valid code reduces the order total by its percentage and adds a 'Discount' line to the order summary:
               - the percentage of a code is between 5 and 50;
               - the 'Discount' line shows the code and the amount taken off.
            3. An expired code is refused with the message 'This code has expired' and leaves the order total unchanged.
            4. An order takes at most one code: applying a second code replaces the first one.""";
    /** The test data of the story with the "Acceptance criteria" field, a workbook whose values carry number formats. */
    public static final String FIELD_CRITERIA_ATTACHMENT_NAME = "discount-codes.xlsx";
    /**
     * The workbook as its conversion gives it to the agents, every value as the spreadsheet displays it: the discounts are stored as
     * 0.3 and 0.1 in the format 0%, the price as 2500 in the format #,##0.00, and the EAN is a number in the General format.
     */
    public static final String FIELD_CRITERIA_ATTACHMENT = """
            ## Sheet 1: Codes

            | Row | A | B | C |
            |-----|---|---|---|
            | 1 | Code | Discount | Status |
            | 2 | SPRING30 | 30% | active |
            | 3 | WINTER10 | 10% | expired |

            ## Sheet 2: Order

            | Row | A | B | C |
            |-----|---|---|---|
            | 1 | EAN | Product | Price |
            | 2 | 4006381333931 | Espresso machine | 2,500.00 |

            The workbook has 2 worksheet(s), of which the first 2 are shown.""";
    private static final String WORKBOOK_MEDIA_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String FIELD_CRITERIA_STORY_ID = "10006";
    private static final String FIELD_CRITERIA_STORY_SUMMARY = "Customer can apply a discount code at checkout";
    private static final String FIELD_CRITERIA_STORY_DESCRIPTION = """
            As a customer I want to apply a discount code at checkout so that I pay the promoted price.

            Context:
            - Discount codes are created by the marketing team in the back office.
            - Gift cards are paid on the same page; they are not part of this story.

            Notes:
            - Codes for free shipping follow in a later story.
            - The mobile app gets discount codes in a later release.""";
    public static final String EXECUTABLE_TEST_CASE_KEY = "HARNESS-T100";
    public static final String EXECUTABLE_TEST_CASE_TYPE = "api";
    public static final String UNTYPED_TEST_CASE_KEY = "HARNESS-T101";
    public static final List<String> TEST_CASE_KEYS = List.of(EXECUTABLE_TEST_CASE_KEY, UNTYPED_TEST_CASE_KEY);
    public static final List<String> EXISTING_DESIGN_TEST_CASE_KEYS = List.of("HARNESS-T110", "HARNESS-T111");
    public static final String SPACE_KEY = "HARNESSDOC";
    public static final String SPACE_ID = "9001";
    public static final String PAGE_ID = "6606";
    public static final String PAGE_TITLE = "Password Reset Requirements";
    public static final String DRIVE_ID = "drive-harness";
    /** A second space whose six invoice-export pages, one of them with seven sections, exceed the limits of a review's documentation. */
    public static final String LIMITS_SPACE_KEY = "HARNESSLIMITS";
    public static final String LIMITS_SPACE_ID = "9002";
    public static final String SHAREPOINT_FILE_NAME = "password-reset-policy.pdf";
    public static final String FAILED_STEP_ERROR = "AssertionError: expected response status 200 but received 500";
    /** Recorded before the story changed the postal code rule, so its result contradicts the story's AC-4 and must not be reused. */
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAGE_BODY = """
            <p>Overview of the password reset feature.</p><h2>Reset Link Policy</h2><ul><li>A reset link stays valid for 30 minutes.</li>\
            <li>At most 3 reset requests per account per hour.</li></ul><h2>Security Considerations</h2>\
            <ac:structured-macro ac:name="info"><ac:rich-text-body><p>Reset links are single-use and bound to the requesting session.</p>\
            </ac:rich-text-body></ac:structured-macro><h2>Rate Limits</h2><table><tr><th>Scenario</th><th>Limit</th></tr>\
            <tr><td>Requests per hour</td><td>3</td></tr></table>""";
    private static final Map<String, String> LIMITS_PAGE_BODIES = limitsPageBodies();
    private static final String PDF_NAME = "reset-policy.pdf";
    private static final String PNG_NAME = "flow-diagram.png";
    private static final long FAILED_RUN_SECONDS = 15;

    /** An issue linked to the executable test case, with its Jira ID, key, summary, type and status. */
    public record IncidentCandidate(long id, @NotNull String key, @NotNull String summary, @NotNull String type, @NotNull String status) {
    }

    public static final IncidentCandidate LINKED_OPEN_BUG = new IncidentCandidate(10301, "HARNESS-301",
            "Password reset email is not queued for accounts created today", "Bug", "In Progress");
    public static final IncidentCandidate SECOND_LINKED_OPEN_BUG = new IncidentCandidate(10302, "HARNESS-302",
            "Password reset email shows the wrong sender name", "Bug", "To Do");
    public static final List<IncidentCandidate> LINKED_CLOSED_BUGS = List.of(
            new IncidentCandidate(10311, "HARNESS-311", "Password reset link expires at once", "Bug", "Closed"),
            new IncidentCandidate(10312, "HARNESS-312", "Password reset page shows no logo", "Bug", "Done"),
            new IncidentCandidate(10313, "HARNESS-313", "Password reset email has a broken link", "Bug", "Duplicate"),
            new IncidentCandidate(10314, "HARNESS-314", "Password reset accepts an empty email", "Bug", "Rejected"),
            new IncidentCandidate(10315, "HARNESS-315", "Password reset button has a typo", "Bug", "Won't Fix"),
            new IncidentCandidate(10316, "HARNESS-316", "Password reset times out once a week", "Bug", "Cannot Reproduce"),
            new IncidentCandidate(10317, "HARNESS-317", "Password reset email goes to spam", "Bug", "Resolved"));
    public static final IncidentCandidate LINKED_STORY = new IncidentCandidate(10320, "HARNESS-320",
            "User can reset their password by SMS", "Story", "To Do");
    private static final String CANDIDATE_UPDATED = "2026-02-01T00:00:00.000+0000";
    private SmokeSeed() {
    }

    /** The IDs of the issues linked to the executable test case, in their order. */
    public static @NotNull List<Long> linkedIssueIds() {
        return linkedCandidates().stream().map(IncidentCandidate::id).toList();
    }

    /** The issues linked to the executable test case in the shape of Jira's search. */
    public static @NotNull List<Map<String, Object>> linkedIssues() {
        return linkedCandidates().stream().map(candidate -> issue(String.valueOf(candidate.id()), candidate.key(), candidate.summary(),
                descriptionOf(candidate), candidate.status(), candidate.type(), CANDIDATE_UPDATED)).toList();
    }

    private static List<IncidentCandidate> linkedCandidates() {
        var linked = new ArrayList<IncidentCandidate>(List.of(LINKED_OPEN_BUG, SECOND_LINKED_OPEN_BUG));
        linked.addAll(LINKED_CLOSED_BUGS);
        linked.add(LINKED_STORY);
        return List.copyOf(linked);
    }

    // Without the summary, so that a candidate handed to the duplicate check shows its summary once.
    private static String descriptionOf(IncidentCandidate candidate) {
        return "A %s of project %s, reported by the QA team.".formatted(candidate.type().toLowerCase(Locale.ROOT), PROJECT_KEY);
    }

    /** The story and the bug of the project in the shape of Jira's search, as every JQL search of the Jira sync finds them. */
    public static @NotNull List<Map<String, Object>> jiraIssues() {
        return List.of(
                issue("10001", STORY_KEY, "User can reset their password via an emailed link", """
                        As a registered user I want to reset my password through a link sent to my email so that I can regain access \
                        when I forget it.""", "To Do", "Story", "2026-01-01T00:00:00.000+0000"),
                issue("10002", CLOSED_ISSUE_KEY, "Password reset emails were sent twice",
                        "Every password reset request sent two identical emails; fixed in the mail service.", "Closed", "Bug",
                        "2026-01-02T00:00:00.000+0000"));
    }

    /** The story's two attachments, by file name, in their order. */
    public static @NotNull SequencedMap<String, String> attachments() {
        var attachments = new LinkedHashMap<String, String>();
        attachments.put(POLICY_ATTACHMENT_NAME, POLICY_ATTACHMENT);
        attachments.put(JSON_ATTACHMENT_NAME, JSON_ATTACHMENT);
        return unmodifiableSequencedMap(attachments);
    }

    /** Attaches the story's policy and JSON attachments in Jira. */
    public static void attachToStory(@NotNull JiraRestDouble jira) {
        jira.attach(STORY_KEY, POLICY_ATTACHMENT_NAME, "text/plain", POLICY_ATTACHMENT.getBytes(UTF_8));
        jira.attach(STORY_KEY, JSON_ATTACHMENT_NAME, "application/json", JSON_ATTACHMENT.getBytes(UTF_8));
    }

    /** Gives the story over REST the ID, summary and description it has over MCP, which the review reads before it reviews. */
    public static void describeStory(@NotNull JiraRestDouble jira) {
        var story = json(STORY);
        var fields = story.path("fields");
        jira.describe(STORY_KEY, story.path("id").asText(), fields.path("summary").asText(), fields.path("description").asText());
    }

    /**
     * Gives the stories that only the requirements review reads their content over REST: the display name story with its attachment and
     * its additional fields (the second one empty), and the story without a description.
     */
    public static void describeReviewStories(@NotNull JiraRestDouble jira) {
        jira.describe(DISPLAY_NAME_STORY_KEY, "10003", "User can change their display name", """
                        As a registered user I want to change my display name so that other users recognise me.

                        Acceptance Criteria:
                        1. Saving a display name that follows the rules of %s shows it on the profile page.
                        2. Saving a display name that breaks these rules shows the message 'This display name is not allowed'."""
                        .formatted(DISPLAY_NAME_ATTACHMENT_NAME),
                List.of(new CustomFieldValue(BUSINESS_RULES_FIELD_ID, "Business rules", BUSINESS_RULES_VALUE),
                        new CustomFieldValue(COMPLIANCE_NOTES_FIELD_ID, "Compliance notes", null)));
        jira.attach(DISPLAY_NAME_STORY_KEY, DISPLAY_NAME_ATTACHMENT_NAME, "text/plain", DISPLAY_NAME_ATTACHMENT.getBytes(UTF_8));
        jira.describe(UNDESCRIBED_STORY_KEY, "10004", "User can export their profile", "");
    }

    /** The design story as the Jira MCP server returns it, with its attachment named, its additional field and its comment. */
    public static @NotNull String designStory() {
        var fields = JSON.createObjectNode();
        fields.putObject("project").put("key", PROJECT_KEY).put("id", PROJECT_ID);
        fields.putObject("issuetype").put("name", "Story");
        fields.put("summary", DESIGN_STORY_SUMMARY).put("description", DESIGN_STORY_DESCRIPTION);
        fields.putArray("attachment").addObject().put("filename", DESIGN_ATTACHMENT_NAME).put("mimeType", "text/plain");
        fields.putObject(BUSINESS_RULES_FIELD_ID).put("value", DESIGN_BUSINESS_RULE);
        var story = JSON.createObjectNode().put("key", DESIGN_STORY_KEY).put("id", DESIGN_STORY_ID);
        story.set("fields", fields);
        story.putArray("comments").addObject().put("body", DESIGN_STORY_COMMENT).putObject("author").put("display_name", "Product owner");
        return story.toString();
    }

    /** The design story's attachment, by file name. */
    public static @NotNull SequencedMap<String, String> designAttachments() {
        var attachments = new LinkedHashMap<String, String>();
        attachments.put(DESIGN_ATTACHMENT_NAME, DESIGN_ATTACHMENT);
        return unmodifiableSequencedMap(attachments);
    }

    /** Gives the design story over REST the content it has over MCP, with its additional field and its attachment. */
    public static void describeDesignStory(@NotNull JiraRestDouble jira) {
        jira.describe(DESIGN_STORY_KEY, DESIGN_STORY_ID, DESIGN_STORY_SUMMARY, DESIGN_STORY_DESCRIPTION,
                List.of(new CustomFieldValue(BUSINESS_RULES_FIELD_ID, "Business rules", DESIGN_BUSINESS_RULE),
                        new CustomFieldValue("comment", "Comment", Map.of("comments", List.of(Map.of("body", DESIGN_STORY_COMMENT))))));
        jira.attach(DESIGN_STORY_KEY, DESIGN_ATTACHMENT_NAME, "text/plain", DESIGN_ATTACHMENT.getBytes(UTF_8));
    }

    /**
     * The story with the "Acceptance criteria" field as the Jira MCP server returns it with the custom fields under their names and its
     * workbook named.
     */
    public static @NotNull String fieldCriteriaStory() {
        var fields = JSON.createObjectNode();
        fields.putObject("project").put("key", PROJECT_KEY).put("id", PROJECT_ID);
        fields.putObject("issuetype").put("name", "Story");
        fields.put("summary", FIELD_CRITERIA_STORY_SUMMARY).put("description", FIELD_CRITERIA_STORY_DESCRIPTION);
        fields.putArray("attachment").addObject().put("filename", FIELD_CRITERIA_ATTACHMENT_NAME).put("mimeType", WORKBOOK_MEDIA_TYPE);
        fields.putObject(ACCEPTANCE_CRITERIA_FIELD_NAME).put("value", FIELD_CRITERIA);
        var story = JSON.createObjectNode().put("key", FIELD_CRITERIA_STORY_KEY).put("id", FIELD_CRITERIA_STORY_ID);
        story.set("fields", fields);
        return story.toString();
    }

    /** The workbook of the story with the "Acceptance criteria" field, by file name, as its conversion gives it to the agents. */
    public static @NotNull SequencedMap<String, String> fieldCriteriaAttachments() {
        var attachments = new LinkedHashMap<String, String>();
        attachments.put(FIELD_CRITERIA_ATTACHMENT_NAME, FIELD_CRITERIA_ATTACHMENT);
        return unmodifiableSequencedMap(attachments);
    }

    /** Gives the story with the "Acceptance criteria" field over REST the content it has over MCP, with its workbook. */
    public static void describeFieldCriteriaStory(@NotNull JiraRestDouble jira) {
        jira.describe(FIELD_CRITERIA_STORY_KEY, FIELD_CRITERIA_STORY_ID, FIELD_CRITERIA_STORY_SUMMARY, FIELD_CRITERIA_STORY_DESCRIPTION,
                List.of(new CustomFieldValue(ACCEPTANCE_CRITERIA_FIELD_ID, ACCEPTANCE_CRITERIA_FIELD_NAME, FIELD_CRITERIA)));
        jira.attach(FIELD_CRITERIA_STORY_KEY, FIELD_CRITERIA_ATTACHMENT_NAME, WORKBOOK_MEDIA_TYPE,
                resource(FIELD_CRITERIA_ATTACHMENT_NAME));
    }

    /**
     * The project's existing test cases about saved addresses, which the A/B stack indexes and stores in Zephyr, each as the sync indexes
     * a test case: the first fully covers AC-8 of the design story, the second covers its AC-4 in part.
     */
    public static @NotNull List<JsonNode> existingDesignTestCases() {
        var testCases = storedExistingDesignTestCases();
        return List.of(indexedTestCase("8f9d2f7a-5d1e-4b8a-9a43-0f6c2a7e1b10", testCases.getFirst()),
                indexedTestCase("3b6e9c41-7a2d-4f05-8c1e-5d9a0b2f6e21", testCases.getLast()));
    }

    /** Stores in Zephyr the project's existing test cases about saved addresses that the A/B stack's index holds. */
    public static void storeExistingDesignTestCases(@NotNull ZephyrDouble zephyr) {
        storedExistingDesignTestCases().forEach(zephyr::storeTestCase);
    }

    private static List<JsonNode> storedExistingDesignTestCases() {
        return List.of(testCase(EXISTING_DESIGN_TEST_CASE_KEYS.getFirst(), 1110, "Only the customer who saved an address can change it",
                        "Verify that the customer who saved an address can change it, and that the edit page of an address saved by "
                                + "another customer shows the message 'You cannot change this address'.",
                        "Two customers are registered and each has a saved delivery address.", List.of(),
                        step("Log in as the first customer, open the edit page of the first customer's own address, change its street "
                                        + "and save",
                                "The edit page opens without a message, and the address list shows the address with the changed street",
                                "street: 7 Elm Street"),
                        step("Open the edit page of the second customer's address",
                                "The message 'You cannot change this address' is shown and the address can't be changed", "")),
                testCase(EXISTING_DESIGN_TEST_CASE_KEYS.getLast(), 1111, "Postal code with exactly 5 digits is accepted",
                        "Verify that the 'Add address' form accepts a postal code of exactly 5 digits.",
                        "A customer is logged in and has no saved address.", List.of(),
                        step("Open the 'Add address' form, fill in the street and the city, enter the postal code and save",
                                "The address is saved and appears in the address list", "postal code: 10115")));
    }

    // The text the sync indexes for a test case.
    private static JsonNode indexedTestCase(String pointId, JsonNode testCase) {
        var steps = testCase.path("steps").valueStream()
                .map(step -> "- Action: %s; Data: %s; Expected: %s".formatted(step.path("description").asText(),
                        step.path("testData").asText(), step.path("expectedResult").asText()))
                .collect(joining("\n"));
        var text = "Name: %s\n\nObjective: %s\n\nPreconditions: %s\n\n%s".formatted(testCase.path("name").asText(),
                testCase.path("objective").asText(), testCase.path("precondition").asText(), steps);
        var point = JSON.createObjectNode().put("id", pointId);
        point.putObject("payload").put("source", "test_case").put("projectKey", "HARNESS")
                .put("testCaseKey", testCase.path("key").asText()).put("text", text)
                .put("contentHash", Integer.toHexString(text.hashCode())).put("indexedAt", "2026-12-01T00:00:00Z");
        return point;
    }

    /** Stores the project's two approved test cases: the executable API test case and one without a test type. */
    public static void storeTestCases(@NotNull ZephyrDouble zephyr) {
        zephyr.storeTestCase(testCase(EXECUTABLE_TEST_CASE_KEY, 1100, "Password reset email is sent for a registered address",
                "Verify the API queues a reset email when given a registered address.", "A user account exists for the test email address.",
                List.of("automated", EXECUTABLE_TEST_CASE_TYPE), step("Send POST /api/password-reset with a registered email address",
                        "HTTP 200 and a password-reset email is queued", "email=registered@example.com")));
        zephyr.storeTestCase(testCase(UNTYPED_TEST_CASE_KEY, 1101, "Password reset link opens the reset form",
                "Verify the emailed reset link opens the password reset form.", "A password reset email was received.",
                List.of("automated"), step("Open the reset link from the email", "The password reset form is shown", "")));
    }

    /** Adds the documentation space with its requirements page, whose PDF and PNG attachments are served for download. */
    public static void seedDocumentation(@NotNull ConfluenceDouble confluence) {
        confluence.addSpace(SPACE_KEY, SPACE_ID);
        confluence.putPage(page(PAGE_ID, PAGE_TITLE, SPACE_ID, 4, PAGE_BODY, "/spaces/HARNESSDOC/pages/6606"));
        var pdf = resource(PDF_NAME);
        var png = resource(PNG_NAME);
        confluence.putAttachments(PAGE_ID, List.of(attachment("att-1", PDF_NAME, PAGE_ID, "application/pdf", pdf.length),
                attachment("att-2", PNG_NAME, PAGE_ID, "image/png", png.length)));
        confluence.serveDownload(PDF_NAME, pdf, "application/pdf");
        confluence.serveDownload(PNG_NAME, png, "image/png");
    }

    /** Adds the limits space with its six invoice-export pages, none with attachments. */
    public static void seedLimitsDocumentation(@NotNull ConfluenceDouble confluence) {
        confluence.addSpace(LIMITS_SPACE_KEY, LIMITS_SPACE_ID);
        int pageId = 7701;
        for (var page : LIMITS_PAGE_BODIES.entrySet()) {
            var id = String.valueOf(pageId++);
            var webUi = "/spaces/%s/pages/%s".formatted(LIMITS_SPACE_KEY, id);
            confluence.putPage(page(id, page.getKey(), LIMITS_SPACE_ID, 1, page.getValue(), webUi));
            confluence.putAttachments(id, List.of());
        }
    }

    private static Map<String, String> limitsPageBodies() {
        var bodies = new LinkedHashMap<String, String>();
        bodies.put("Invoice Export Rules", """
                <p>Rules for exporting invoices from the billing workspace.</p>\
                <h2>Export Format</h2><p>An invoice export is a CSV file with one row per invoice line.</p>\
                <h2>Export Columns</h2><p>Every invoice export lists the invoice number, the customer, the net amount, the tax and the \
                gross amount.</p>\
                <h2>Export Period</h2><p>An invoice export covers one calendar month of invoices.</p>\
                <h2>Export Currency</h2><p>An invoice export states every amount in the invoice currency.</p>\
                <h2>Export Rounding</h2><p>Invoice export amounts are rounded to two decimal places.</p>\
                <h2>Export File Name</h2><p>An invoice export file is named invoices-year-month.csv.</p>\
                <h2>Export Encoding</h2><p>Invoice export files are encoded in UTF-8 and start with a header row.</p>""");
        bodies.put("Invoice Export Scheduling", "<p>Invoice exports run automatically on the first day of every month at 02:00.</p>");
        bodies.put("Invoice Export Permissions", "<p>Only billing administrators may start an invoice export.</p>");
        bodies.put("Invoice Export Retention", "<p>Invoice export files are kept for ten years.</p>");
        bodies.put("Invoice Export Notifications", "<p>The billing team gets an email when an invoice export is ready.</p>");
        bodies.put("Invoice Export Errors", "<p>A failed invoice export is retried three times before an error is reported.</p>");
        return bodies;
    }

    /** Lists the drive's root, its docs folder and the policy PDF in it, whose content is served. */
    public static void seedDrive(@NotNull GraphDouble graph) {
        var pdf = resource(PDF_NAME);
        graph.listItems(List.of(
                json("""
                        {"id": "root-folder", "name": "root", "folder": {"childCount": 0}, "parentReference": {"driveId": "drive-harness"},
                         "root": {}}"""),
                json("""
                        {"id": "docs-folder", "name": "Docs", "folder": {"childCount": 0},
                         "parentReference": {"id": "root-folder", "driveId": "drive-harness"}}"""),
                json("""
                        {"id": "file-pdf", "name": "%s", "file": {"mimeType": "application/pdf"}, "size": %d, "cTag": "c:{file-pdf},1",
                         "eTag": "\\"{file-pdf},1\\"", "parentReference": {"id": "docs-folder", "driveId": "drive-harness"}}"""
                        .formatted(SHAREPOINT_FILE_NAME, pdf.length))));
        graph.serveContent("file-pdf", pdf);
    }

    /**
     * The run an execution agent reports for the executable test case, as JSON: its one step failed with HTTP 500 instead of 200, and
     * the key, the environment and the agent are left to the orchestrator.
     */
    public static @NotNull String failedExecutionReport() {
        var ended = Instant.now();
        var started = ended.minusSeconds(FAILED_RUN_SECONDS);
        var step = new StepRun("Send POST /api/password-reset with a registered email address", List.of(),
                "HTTP 200 and a password-reset email is queued", "HTTP 500 Internal Server Error; no email was queued",
                TestStepResultStatus.FAILURE, FAILED_STEP_ERROR, started.plusSeconds(5), started.plusSeconds(13));
        return JsonMappers.toJson(new TestCaseRun(List.of(step), "", "", TestExecutionStatus.FAILED, "", List.of(), started, ended,
                null, null, null, null, List.of()));
    }

    /** A Confluence page in the shape of its v2 API, with its storage body and its web link. */
    public static @NotNull JsonNode page(@NotNull String id, @NotNull String title, @NotNull String spaceId, int version,
                                         @NotNull String body, @NotNull String webUi) {
        return JSON.valueToTree(Map.of("id", id, "status", "current", "title", title, "spaceId", spaceId,
                "version", Map.of("createdAt", "2026-09-01T10:00:00Z", "number", version),
                "body", Map.of("storage", Map.of("representation", "storage", "value", body)), "_links", Map.of("webui", webUi)));
    }

    /** A Confluence attachment of the page in the shape of its v2 API, downloaded under its title. */
    public static @NotNull JsonNode attachment(@NotNull String id, @NotNull String title, @NotNull String pageId, @NotNull String mediaType,
                                               int size) {
        return JSON.valueToTree(Map.of("id", id, "status", "current", "title", title, "pageId", pageId, "mediaType", mediaType,
                "fileSize", size, "version", Map.of("number", 1), "downloadLink", "/download/%s".formatted(title)));
    }

    /** The bytes of a document of the seed's resources. */
    public static byte @NotNull [] resource(@NotNull String name) {
        try (InputStream content = SmokeSeed.class.getResourceAsStream("/integration/%s".formatted(name))) {
            return Objects.requireNonNull(content, name).readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, Object> issue(String id, String key, String summary, String description, String status, String type,
                                             String updated) {
        var fields = Map.of("summary", summary, "description", description, "status", Map.of("name", status),
                "issuetype", Map.of("name", type), "updated", updated);
        return Map.of("id", id, "key", key, "fields", fields);
    }

    @SafeVarargs
    private static JsonNode testCase(String key, int id, String name, String objective, String precondition, List<String> labels,
                                     Map<String, String>... steps) {
        return JSON.valueToTree(Map.of("key", key, "id", id, "name", name, "objective", objective, "precondition", precondition,
                "labels", labels, "status", Map.of("id", 2, "name", "Approved"), "customFields", Map.of("Review Comments", ""),
                "steps", List.of(steps)));
    }

    private static Map<String, String> step(String description, String expectedResult, String testData) {
        return Map.of("description", description, "expectedResult", expectedResult, "testData", testData);
    }

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
