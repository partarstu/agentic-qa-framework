// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Provider;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.agents.ApiPreconditionActionAgent;
import org.quaia.agents.ApiTestStepActionAgent;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestCase.Precondition;
import org.quaia.core.dto.TestCase.TestStep;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.core.dto.TestExecutionResult.PreconditionResult;
import org.quaia.core.dto.TestExecutionResult.TestExecutionStatus;
import org.quaia.core.dto.TestExecutionResult.TestStepResult;
import org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.utils.LogCapture;

import java.time.Instant;
import java.util.List;

import static java.time.Instant.now;
import static java.util.Optional.ofNullable;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.ERROR;
import static org.quaia.core.dto.TestExecutionResult.TestExecutionStatus.PASSED;
import static org.quaia.core.dto.TestExecutionResult.TestStepResult.TestStepResultStatus.*;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.PRECONDITION;
import static org.quaia.core.model.TestExecutionContext.ContextEntry.StepType.TEST_STEP;
import static org.quaia.core.model.TestExecutionContext.EXECUTION_CONTEXT_DATA_LABEL;
import static org.quaia.core.model.TestExecutionContext.PRECONDITION_DATA_LABEL;
import static org.quaia.core.utils.CommonUtils.isCancellation;
import static org.quaia.core.utils.CommonUtils.isNotBlank;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;

@ApiAgentRequestScope
public class ApiTestAgent {
    private static final Logger LOG = LoggerFactory.getLogger(ApiTestAgent.class);

    private final ApiTestAgentConfig apiTestAgentConfig;
    private final TestExecutionContext executionContext;
    private final LogCapture logCapture;
    private final Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider;
    private final Provider<ApiTestStepActionAgent> testStepActionAgentProvider;

    public ApiTestAgent(ApiTestAgentConfig apiTestAgentConfig, TestExecutionContext executionContext, LogCapture logCapture,
                        Provider<ApiPreconditionActionAgent> preconditionActionAgentProvider,
                        Provider<ApiTestStepActionAgent> testStepActionAgentProvider) {
        this.apiTestAgentConfig = apiTestAgentConfig;
        this.executionContext = executionContext;
        this.logCapture = logCapture;
        this.preconditionActionAgentProvider = preconditionActionAgentProvider;
        this.testStepActionAgentProvider = testStepActionAgentProvider;
    }

    public TestExecutionResult executeTestCase(TestCase testCase) {
        LOG.info("Starting execution of the API test case '{}'", testCase.name());
        logCapture.start();
        executionContext.seedFromDataTable(testCase.testData());
        var testExecutionStartTimestamp = now();

        try {
            if (!testCase.preconditions().isEmpty()) {
                executePreconditions(testCase, executionContext, preconditionActionAgentProvider.get());
            }
            if (!executionContext.hasPreconditionFailures()) {
                executeTestSteps(testCase, executionContext, testStepActionAgentProvider.get());
            }
            var outcome = executionContext.outcome();
            if (outcome.status() != PASSED) {
                LOG.error("The API test case '{}' ended with {}: {}", testCase.name(), outcome.status(), outcome.errorMessage());
            }
            return resultOf(testCase.name(), outcome.status(), outcome.errorMessage(), testExecutionStartTimestamp);
        } catch (Exception e) {
            // Without this boundary the exception would leave the agent without any result, and the captured logs -
            // the only record of what the run did before it broke - would never reach the caller.
            // A cancelled run still answers with its ERROR result, which the executor drops.
            if (isCancellation(e)) {
                LOG.info("The execution of the API test case '{}' was cancelled: {}", testCase.name(), e.getMessage());
            } else {
                LOG.error("Unexpected error during the execution of the API test case '{}'", testCase.name(), e);
            }
            return resultOf(testCase.name(), ERROR, "Unexpected error during test case execution: %s".formatted(e.getMessage()),
                    testExecutionStartTimestamp);
        } finally {
            LOG.info("Finished execution of the test case '{}'", testCase.name());
            logCapture.stop();
        }
    }

    private void executePreconditions(TestCase testCase, TestExecutionContext executionContext,
                                      ApiPreconditionActionAgent preconditionActionAgent) {
        LOG.info("Executing and verifying preconditions for test case: {}", testCase.name());
        for (Precondition precondition : testCase.preconditions()) {
            var description = precondition.description();
            executionContext.startStep(PRECONDITION, description, precondition.relevantData());
            var executionStartTimestamp = now();
            executionContext.getEventEmitter().emitPreconditionStarted(description);
            LOG.info("Executing precondition: {}", description);
            var executionResult = preconditionActionAgent.executeWithRetry(
                    () -> preconditionActionAgent.execute(userMessageContents(buildPreconditionUserMessage(description,
                            precondition.relevantData(), executionContext.renderSharedData()))),
                    r -> r == null || !r.success(), apiTestAgentConfig.getActionRetryPolicy());

            if (!executionResult.isSuccess()) {
                var errorMessage = "Failure while executing precondition '%s'. Root cause: %s".formatted(
                        description, executionResult.getMessage());
                executionContext.addPreconditionResult(
                        new PreconditionResult(description, false, errorMessage, executionStartTimestamp,
                                now()));
                return;
            }

            var verificationResult = executionResult.getResultPayload();
            if (verificationResult == null) {
                var errorMessage = "Precondition execution failed. Got no result from the model.";
                executionContext.addPreconditionResult(
                        new PreconditionResult(description, false, errorMessage,
                                executionStartTimestamp, now()));
                return;
            }
            if (!verificationResult.success()) {
                var errorMessage = "Precondition verification failed. %s"
                        .formatted(verificationResult.message());
                executionContext.addPreconditionResult(
                        new PreconditionResult(description, false, errorMessage,
                                executionStartTimestamp, now()));
                return;
            }
            executionContext.addPreconditionResult(new PreconditionResult(description, true, null,
                    executionStartTimestamp, now()));
            LOG.info("Precondition '{}' is met.", description);
        }
        LOG.info("All preconditions are met for test case: {}", testCase.name());
    }

    static String buildPreconditionUserMessage(String description, List<String> relevantData, String sharedData) {
        return joinSections(
                section(SECTION_LEVEL, "Precondition", description),
                section(SECTION_LEVEL, PRECONDITION_DATA_LABEL, bulletList(relevantData)),
                section(SECTION_LEVEL, EXECUTION_CONTEXT_DATA_LABEL, sharedData));
    }

    static String buildTestStepUserMessage(String action, String expectedResults, List<String> testData, String sharedData) {
        return joinSections(
                section(SECTION_LEVEL, "Test step action", action),
                section(SECTION_LEVEL, "Expected results to verify", expectedResults),
                section(SECTION_LEVEL, "Data related to the test step", bulletList(testData)),
                section(SECTION_LEVEL, EXECUTION_CONTEXT_DATA_LABEL, sharedData));
    }

    private void executeTestSteps(TestCase testCase, TestExecutionContext executionContext, ApiTestStepActionAgent testStepActionAgent) {
        for (TestStep testStep : testCase.testSteps()) {
            var actionInstruction = testStep.stepDescription();
            var testData = ofNullable(testStep.testData()).orElse(List.of());
            executionContext.startStep(TEST_STEP, actionInstruction, testData);
            var verificationInstruction = testStep.expectedResults();

            try {
                var executionStartTimestamp = now();
                executionContext.getEventEmitter().emitStepStarted(testStep);
                LOG.info("Executing test step: {}", actionInstruction);
                var expectedResults = isNotBlank(verificationInstruction) ? verificationInstruction : "";

                var executionResult = testStepActionAgent.executeWithRetry(
                        () -> testStepActionAgent.execute(userMessageContents(buildTestStepUserMessage(actionInstruction,
                                expectedResults, testData, executionContext.renderSharedData()))),
                        result -> result == null || !result.success(), apiTestAgentConfig.getActionRetryPolicy());

                if (!executionResult.isSuccess()) {
                    var errorMessage = "Error while executing test step '%s'. Root cause: %s"
                            .formatted(actionInstruction, executionResult.getMessage());
                    addFailedTestStep(executionContext, testStep, errorMessage, null, executionStartTimestamp, now(),
                            TestStepResultStatus.ERROR);
                    return;
                }
                LOG.info("Test step executed successfully.");

                var verificationResult = executionResult.getResultPayload();
                if (verificationResult == null) {
                    var errorMessage = "Test step execution failed. Got no result from the model.";
                    addFailedTestStep(executionContext, testStep, errorMessage, null, executionStartTimestamp, now(),
                            TestStepResultStatus.ERROR);
                    return;
                }
                if (!verificationResult.success()) {
                    var failureDetails = isNotBlank(verificationResult.message()) ? verificationResult.message() : "No failure details provided";
                    var errorMessage = "Verification failed. %s".formatted(failureDetails);
                    addFailedTestStep(executionContext, testStep, errorMessage, failureDetails, executionStartTimestamp,
                            now(), FAILURE);
                    return;
                }
                LOG.info("Verification passed.");
                LOG.info("Test step execution and verification complete.");
                var message = verificationResult.message();
                var actualResult = isNotBlank(message) ? message : "Execution successful";
                executionContext.addStepResult(new TestStepResult(testStep, SUCCESS, null, actualResult, executionStartTimestamp, now()));
            } catch (Exception e) {
                rethrowIfCancelled("The test step '%s'".formatted(testStep.stepDescription()), e);
                LOG.error("Unexpected error while executing the test step: '{}'", testStep.stepDescription(), e);
                addFailedTestStep(executionContext, testStep, e.getMessage(), null, now(), now(), TestStepResultStatus.ERROR);
                return;
            }
        }
    }


    private TestExecutionResult resultOf(String testCaseName, TestExecutionStatus status, @Nullable String errorMessage,
                                         Instant testExecutionStartTimestamp) {
        return new TestExecutionResult(testCaseName, status, executionContext.getPreconditionExecutionHistory(),
                executionContext.getTestStepExecutionHistory(), testExecutionStartTimestamp, now(), errorMessage, null,
                logCapture.getLogs());
    }

    private void addFailedTestStep(TestExecutionContext context, TestStep testStep, String errorMessage,
                                   String actualResult,
                                   Instant executionStartTimestamp, Instant executionEndTimestamp, TestStepResultStatus status) {
        context.addStepResult(
                new TestStepResult(testStep, status, errorMessage, actualResult, executionStartTimestamp, executionEndTimestamp));
    }

}
