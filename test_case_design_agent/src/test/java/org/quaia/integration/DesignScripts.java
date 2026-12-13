// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.integration;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.integration.FakeChatModel.Script;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.core.integration.SmokeSeed;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.unmodifiableSequencedMap;
import static org.quaia.core.integration.A2aTaskEvents.readJson;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;

/**
 * The story and test cases of the design integration tests, and the scripted decisions of every model of the design, which carry the
 * values of the task and of the tool results as a real model does.
 */
final class DesignScripts {
    static final String STORY_KEY = SmokeSeed.STORY_KEY;
    static final long STORY_ID = 10001;
    static final String PROJECT_KEY = SmokeSeed.PROJECT_KEY;
    static final List<String> ADDITIONAL_FIELD_IDS = List.of("customfield_10101", "customfield_10202");
    static final String STORY = SmokeSeed.STORY;
    static final String BUSINESS_RULE = "A reset link can be used once.";
    static final String STORY_COMMENT = "Could we also send the reset link by SMS?";
    static final SequencedMap<String, List<TestStep>> TEST_STEPS = sequencedMap(
            "AC-1", List.of(
                    new TestStep("Open the 'Forgot password' form and submit the registered email address",
                            List.of("Email: registered.user@example.com"), "The form confirms that a password-reset email was sent"),
                    new TestStep("Open the password-reset email in the mailbox of the registered email address", List.of(),
                            "The email contains a single-use password-reset link")),
            "AC-2", List.of(
                    new TestStep("Request a password-reset link for the registered email address",
                            List.of("Email: registered.user@example.com"), "A password-reset email with a reset link arrives"),
                    new TestStep("Open the reset link 61 minutes after it was sent", List.of("Delay: 61 minutes"),
                            "The message 'This reset link has expired' and a 'Request a new link' button are shown")));
    static final SequencedMap<String, String> TEST_CASE_NAMES = sequencedMap(
            "AC-1", "Reset link is emailed for a registered email address",
            "AC-2", "Expired reset link shows the expiry message");
    static final List<String> CLASSIFICATION_LABELS = List.of("ui", "manual");
    // The saved test cases of the project that the test case sync has indexed, which every duplicate search finds.
    static final List<Map<String, Object>> INDEXED_TEST_CASES = List.of(
            Map.of("testCaseKey", "HARNESS-T100", "projectKey", PROJECT_KEY, "text", """
                    Name: Password reset email is sent for a registered address

                    Objective: Verify the API queues a reset email when given a registered address."""),
            Map.of("testCaseKey", "HARNESS-T101", "projectKey", PROJECT_KEY, "text", """
                    Name: Password reset link opens the reset form

                    Objective: Verify the emailed reset link opens the password reset form."""));

    private static final String RESULT_TOOL = "endExecutionAndGetFinalResult";
    private static final String PRECONDITIONS = "A user account is registered with the email address registered.user@example.com.";
    private static final String FIRST_CRITERION = """
            Submitting a registered email address on the 'Forgot password' form sends an email with a single-use password-reset link \
            that is valid for 60 minutes.""";
    private static final String FIRST_CRITERION_INFO = "The attached reset policy allows at most 3 reset requests per account per hour.";
    private static final String SECOND_CRITERION = """
            Opening a reset link more than 60 minutes after it was sent shows the message 'This reset link has expired' and a 'Request \
            a new link' button.""";
    private static final String HIGH_FINDING_DESCRIPTION = """
            The expected result of the first step names no observable outcome, so a tester could pass it without the reset email ever \
            being sent.""";
    private static final Pattern TEST_CASE_TO_FIX = Pattern.compile("^## Test case to fix \\(ID [^)]+\\)\\n(?<testCase>\\{.*})$",
            Pattern.MULTILINE);
    private static final Pattern TEST_CASE_UNDER_REVIEW = Pattern.compile("Test case under review \\(ID (?<id>[^)]+)\\)");
    private static final Pattern DUPLICATE_CANDIDATE = Pattern.compile("^### Candidate (?<key>\\S+)$", Pattern.MULTILINE);
    private static final Pattern CLASSIFIED_TEST_CASES = Pattern.compile("^## Test cases\\n(?<testCases>\\[.*])$", Pattern.MULTILINE);
    private static final Pattern TEST_STEP_SEQUENCES = Pattern.compile("## Test step sequences\\n(?<sequences>\\[.*])", Pattern.DOTALL);

    private DesignScripts() {
    }

    /** The script of the models of the operation, as the factory creates them. */
    static Script scriptOf(String operation) {
        return switch (operation) {
            case "design_test_cases (lead)" -> (_, round, results) -> design(round, results);
            case "classify_test_cases" -> (userText, _, results) -> classify(userText, results);
            case "extract_acceptance_criteria" -> (_, _, _) -> toolCall(RESULT_TOOL, Map.of("result", Map.of("items", List.of(
                    Map.of("id", "AC-1", "text", FIRST_CRITERION, "additionalInfo", FIRST_CRITERION_INFO),
                    Map.of("id", "AC-2", "text", SECOND_CRITERION, "additionalInfo", "")))));
            case "generate_test_steps" -> (_, _, _) -> toolCall(RESULT_TOOL, Map.of("result", Map.of("sequences",
                    TEST_STEPS.entrySet().stream().map(sequence -> Map.of("acceptanceCriterionId", sequence.getKey(), "steps",
                            sequence.getValue().stream().map(DesignScripts::stepArguments).toList())).toList())));
            case "create_test_cases" -> (userText, _, _) -> toolCall("returnGeneratedTestCases", Map.of("result", Map.of("testCases",
                    readJson(group(TEST_STEP_SEQUENCES, userText, "sequences")).valueStream().map(DesignScripts::createdTestCase)
                            .toList())));
            case "fix_test_case" -> (userText, _, _) -> toolCall("returnFixedTestCase", Map.of("testCase", fixedTestCase(userText)));
            case "review_test_cases_with_attachments" -> (userText, _, _) -> toolCall("returnTestCaseReview",
                    Map.of("review", Map.of("findings", List.of(highFinding(group(TEST_CASE_UNDER_REVIEW, userText, "id"))))));
            case "review_test_suite" -> (_, _, _) -> toolCall("returnTestSuiteReview", Map.of("review", Map.of("findings", List.of())));
            case "judge_test_case_duplicates" -> (userText, _, _) -> toolCall(RESULT_TOOL, Map.of("result", Map.of("overlappingTestCases",
                    DUPLICATE_CANDIDATE.matcher(userText).results().limit(1).map(candidate -> Map.of("testCaseKey", candidate.group(1),
                            "overlapExplanation", "Both test cases request a password reset for a registered email address.",
                            "fullyCovers", false)).toList())));
            default -> throw new IllegalArgumentException("No script for the operation %s".formatted(operation));
        };
    }

    private static ScriptedToolCall design(int round, List<ToolExecutionResultMessage> results) {
        if (round == 0) {
            return toolCall("generateTestCases", Map.of());
        }
        var lastResult = results.getLast().text();
        if (lastResult.startsWith("Extracted") || lastResult.startsWith("Modified test cases")) {
            return toolCall("reviewTestCases", Map.of());
        }
        if (lastResult.endsWith("fix next.")) {
            return toolCall("fixTestCases", Map.of());
        }
        if (lastResult.endsWith("publish next.") || lastResult.endsWith("Publish the test cases again to resume.")) {
            return toolCall("publishTestCases", Map.of());
        }
        if (lastResult.startsWith("Published")) {
            return toolCall("returnDesignResult", Map.of());
        }
        throw new IllegalStateException("The scripted design has no next step after: %s".formatted(lastResult));
    }

    private static ScriptedToolCall classify(String userText, List<ToolExecutionResultMessage> results) {
        var testCases = readJson(group(CLASSIFIED_TEST_CASES, userText, "testCases"));
        if (results.isEmpty()) {
            var labelCalls = testCases.valueStream()
                    .map(testCase -> toolCall("addLabels", Map.of("testCaseKey", testCase.path("key").asText(), "labels",
                            CLASSIFICATION_LABELS)))
                    .toList();
            return labelCalls.stream().skip(1).reduce(labelCalls.getFirst(), ScriptedToolCall::batchedWith);
        }
        var classified = testCases.valueStream()
                .map(testCase -> Map.of("issueKey", testCase.path("key").asText(), "name", testCase.path("name").asText(), "testType", "UI",
                        "automationCapability", "MANUAL", "labels", CLASSIFICATION_LABELS, "toolUseComment", "Labelled once"))
                .toList();
        return toolCall(RESULT_TOOL, Map.of("result", Map.of("testCases", classified)));
    }

    // One test case per generated sequence, with the sequence's steps as the generation handed them over.
    private static Map<String, Object> createdTestCase(JsonNode sequence) {
        var criterionId = sequence.path("acceptanceCriterionId").asText();
        var steps = sequence.path("steps").valueStream()
                .map(step -> Map.of("stepDescription", step.path("stepDescription").asText(), "testData", texts(step.path("testData")),
                        "expectedResults", step.path("expectedResults").asText()))
                .toList();
        return Map.of("labels", List.of(), "name", TEST_CASE_NAMES.getOrDefault(criterionId, "Verify %s".formatted(criterionId)),
                "summary", "Verifies %s of the password reset story.".formatted(criterionId), "comment", "", "preconditions",
                PRECONDITIONS, "steps", steps, "acceptanceCriteriaIds", List.of(criterionId));
    }

    // Makes the expected result of the first step precise, as the forced finding of every review asks.
    private static Map<String, Object> fixedTestCase(String userText) {
        var testCase = readJson(group(TEST_CASE_TO_FIX, userText, "testCase"));
        var steps = new ArrayList<Map<String, Object>>();
        for (var step : testCase.path("steps")) {
            var expectedResults = step.path("expectedResults").asText();
            steps.add(Map.of("stepDescription", step.path("stepDescription").asText(), "testData", texts(step.path("testData")),
                    "expectedResults", steps.isEmpty() ? "%s, naming the exact screen and message shown".formatted(expectedResults)
                            : expectedResults));
        }
        return Map.of("labels", texts(testCase.path("labels")), "name", testCase.path("name").asText(), "summary",
                testCase.path("summary").asText(), "comment", testCase.path("comment").asText(), "preconditions",
                testCase.path("preconditions").asText(), "steps", steps, "acceptanceCriteriaIds",
                texts(testCase.path("acceptanceCriteriaIds")));
    }

    private static Map<String, Object> highFinding(String testCaseId) {
        return Map.of("ownerTestCaseId", testCaseId, "action", "MODIFY", "severity", "HIGH", "category", "EXPECTED_RESULT",
                "description", HIGH_FINDING_DESCRIPTION,
                "suggestedFix", "State the exact confirmation message and that the email arrives in the registered mailbox.",
                "relatedTestCaseIds", List.of());
    }

    static Map<String, Object> stepArguments(TestStep step) {
        return Map.of("stepDescription", step.stepDescription(), "testData", step.testData(), "expectedResults", step.expectedResults());
    }

    static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNode::asText).toList();
    }

    static String group(Pattern pattern, String text, String group) {
        Matcher matcher = pattern.matcher(text);
        if (!matcher.find()) {
            throw new IllegalStateException("No match of %s in %s".formatted(pattern, text));
        }
        return matcher.group(group);
    }

    private static <V> SequencedMap<String, V> sequencedMap(String firstKey, V firstValue, String secondKey, V secondValue) {
        var map = new LinkedHashMap<String, V>();
        map.put(firstKey, firstValue);
        map.put(secondKey, secondValue);
        return unmodifiableSequencedMap(map);
    }
}
