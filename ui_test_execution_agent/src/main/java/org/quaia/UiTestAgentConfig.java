// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;


import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.config.BudgetSettings;
import org.quaia.core.error.RetryPolicy;
import dev.langchain4j.data.message.ImageContent.DetailLevel;
import org.quaia.knowledge_graph.KnowledgeGraphAgentConfig;
import org.quaia.knowledge_graph.model.node.ExecutionRun.ExecutionMode;

import java.time.Duration;
import java.util.Optional;

@Singleton
public class UiTestAgentConfig extends KnowledgeGraphAgentConfig {

    @Inject
    public UiTestAgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public UiTestAgentConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.debugMode = loadPropertyAsFlag("debug.mode", "DEBUG_MODE");
        this.retrieverTopN = loadPropertyAsInteger("retriever.top.n", "RETRIEVER_TOP_N", false);
        this.verificationRetryTimeoutMillis = loadPropertyAsInteger(
                "verification.retry.timeout.millis", "VERIFICATION_RETRY_TIMEOUT_MILLIS", false);
        this.actionVerificationDelayMillis = loadPropertyAsInteger(
                "action.verification.delay.millis", "ACTION_VERIFICATION_DELAY_MILLIS", false);
        this.maxActionExecutionDurationMillis = loadPropertyAsInteger(
                "max.action.execution.duration.millis", "MAX_ACTION_EXECUTION_DURATION_MILLIS", false);
        this.screenshotsSaveFolder = loadPropertyAsString("screenshots.save.folder", "SCREENSHOTS_SAVE_FOLDER", false);
        this.executionMode = loadPropertyAsEnum("execution.mode", "EXECUTION_MODE", ExecutionMode.class);
        this.supervisedCountdownSeconds = loadPropertyAsInteger(
                "supervised.countdown.seconds", "SUPERVISED_COUNTDOWN_SECONDS", false);
        this.hdrCorrectionEnabled = loadPropertyAsFlag("hdr.color.correction.enabled", "HDR_COLOR_CORRECTION_ENABLED");
        this.screenRecordingEnabled = loadPropertyAsFlag("screen.recording.active", "SCREEN_RECORDING_ENABLED");
        this.screenRecordingFolder = loadPropertyAsString("screen.recording.output.dir", "SCREEN_RECORDING_FOLDER", false);
        this.videoBitrate = loadPropertyAsInteger("recording.bit.rate",
                "VIDEO_BITRATE", false);
        this.screenRecordingFormat = loadPropertyAsString("recording.file.format", "SCREEN_RECORDING_FORMAT", false);
        this.screenRecordingFrameRate = loadPropertyAsInteger("recording.fps",
                "SCREEN_RECORDING_FRAME_RATE", false);
        this.elementBoundingBoxColorName = getRequiredProperty(
                "element.bounding.box.color", "BOUNDING_BOX_COLOR", false);
        this.elementRetrievalMinTargetScore = loadPropertyAsDouble(
                "element.retrieval.min.target.score", "ELEMENT_RETRIEVAL_MIN_TARGET_SCORE", false);
        this.elementRetrievalMinGeneralScore = loadPropertyAsDouble(
                "element.retrieval.min.general.score", "ELEMENT_RETRIEVAL_MIN_GENERAL_SCORE", false);
        this.elementLocatorVisualSimilarityThreshold = loadPropertyAsDouble(
                "element.locator.visual.similarity.threshold", "VISUAL_SIMILARITY_THRESHOLD", false);
        this.elementLocatorTopVisualMatches = loadPropertyAsInteger(
                "element.locator.top.visual.matches",
                "TOP_VISUAL_MATCHES_TO_FIND", false);
        this.foundMatchesDimensionDeviationRatio = loadPropertyAsDouble(
                "element.locator.found.matches.dimension.deviation.ratio", "FOUND_MATCHES_DIMENSION_DEVIATION_RATIO",
                false);
        this.elementLocatorVisualGroundingVoteCount = loadPropertyAsInteger(
                "element.locator.visual.grounding.model.vote.count", "VISUAL_GROUNDING_MODEL_VOTE_COUNT", false);
        this.elementLocatorValidationVoteCount = loadPropertyAsInteger(
                "element.locator.validation.model.vote.count", "VALIDATION_MODEL_VOTE_COUNT", false);
        this.bboxClusteringMinIntersectionRatio = loadPropertyAsDouble(
                "element.locator.bbox.clustering.min.intersection.ratio", "BBOX_CLUSTERING_MIN_INTERSECTION_RATIO",
                false);
        this.bboxScreenshotLongestAllowedDimensionPixels = loadPropertyAsInteger(
                "bbox.screenshot.longest.allowed.dimension.pixels", "BBOX_SCREENSHOT_LONGEST_ALLOWED_DIMENSION_PIXELS", false);
        this.bboxScreenshotMaxSizeMegapixels = loadPropertyAsDouble(
                "bbox.screenshot.max.size.megapixels", "BBOX_SCREENSHOT_MAX_SIZE_MEGAPIXELS", false);
        this.maxModelImagePixels = loadPropertyAsInteger(
                "model.max.image.pixels", "MODEL_MAX_IMAGE_PIXELS", false);
        this.boundingBoxAlreadyNormalized = loadPropertyAsFlag("bounding.box.already.normalized", "BOUNDING_BOX_ALREADY_NORMALIZED");
        this.groundingOutputFormat = loadPropertyAsEnum(
                "element.locator.grounding.output.format", "ELEMENT_LOCATOR_GROUNDING_OUTPUT_FORMAT", GroundingOutputFormat.class);
        this.algorithmicSearchEnabled = loadPropertyAsFlag("element.locator.algorithmic.search.enabled", "ALGORITHMIC_SEARCH_ENABLED");
        this.atomicVerificationEnabled = loadPropertyAsFlag(
                "execution.verification.atomic.enabled", "EXECUTION_VERIFICATION_ATOMIC_ENABLED");
        this.verificationModelMaxRetries = loadPropertyAsInteger("verification.model.max.retries", "VERIFICATION_MODEL_MAX_RETRIES", false);
        this.skipUiElementSelectionForVision = loadPropertyAsFlag(
                "element.locator.skip.model.selection.vision.only", "SKIP_UI_ELEMENT_SELECTION_FOR_VISION");
        this.failureContextDialogCountdownSeconds = loadPropertyAsInteger(
                "failure.context.dialog.countdown.seconds", "FAILURE_CONTEXT_DIALOG_COUNTDOWN_SECONDS", false);
        this.elementResolutionMaxDurationMillis = loadPropertyAsInteger(
                "element.resolution.max.duration.millis", "ELEMENT_RESOLUTION_MAX_DURATION_MILLIS", false);
        this.mouseScrollNotchesPerAttempt = loadPropertyAsInteger(
                "mouse.scroll.notches.per.attempt", "MOUSE_SCROLL_NOTCHES_PER_ATTEMPT", false);
        this.knowledgeMaxDepth = loadPropertyAsInteger("knowledge.max.depth",
                "KNOWLEDGE_MAX_DEPTH", false);
        this.knowledgeMatchConfidenceHigh = loadPropertyAsDouble(
                "knowledge.match.confidence.high", "KNOWLEDGE_MATCH_CONFIDENCE_HIGH", false);
        this.knowledgeMatchConfidenceLow = loadPropertyAsDouble(
                "knowledge.match.confidence.low", "KNOWLEDGE_MATCH_CONFIDENCE_LOW", false);
        this.knowledgeMatchTopN = loadPropertyAsInteger(
                "knowledge.match.top.n", "KNOWLEDGE_MATCH_TOP_N", false);
        this.procedureLookupDelayMs = loadPropertyAsInteger(
                "procedure.lookup.delay.ms", "PROCEDURE_LOOKUP_DELAY_MS", false);
        this.uiElementDescriptionMatcherAgentModel = loadSubAgentModel("ui.element.description.matcher.agent", "UI_ELEMENT_DESCRIPTION_MATCHER_AGENT");
        this.uiElementDescriptionMatcherAgentPromptVersion = loadPropertyAsString(
                "ui.element.description.matcher.agent.prompt.version", "UI_ELEMENT_DESCRIPTION_MATCHER_AGENT_PROMPT_VERSION", false);
        this.uiElementDescriptionExtractionAgentModel = loadSubAgentModel("ui.element.description.extraction.agent", "UI_ELEMENT_DESCRIPTION_EXTRACTION_AGENT");
        this.uiElementDescriptionExtractionAgentPromptVersion = loadPropertyAsString(
                "ui.element.description.extraction.agent.prompt.version", "UI_ELEMENT_DESCRIPTION_EXTRACTION_AGENT_PROMPT_VERSION", false);
        this.uiStateCheckAgentModel = loadSubAgentModel("ui.state.check.agent", "UI_STATE_CHECK_AGENT");
        this.uiStateCheckAgentPromptVersion = loadPropertyAsString(
                "ui.state.check.agent.prompt.version", "UI_STATE_CHECK_AGENT_PROMPT_VERSION", false);
        this.elementBoundingBoxAgentModel = loadSubAgentModel("element.bounding.box.agent", "ELEMENT_BOUNDING_BOX_AGENT");
        this.elementBoundingBoxAgentPromptVersion = loadPropertyAsString(
                "element.bounding.box.agent.prompt.version", "ELEMENT_BOUNDING_BOX_AGENT_PROMPT_VERSION", false);
        this.uiElementVisualMatchAgentModel = loadSubAgentModel("element.selection.agent", "ELEMENT_SELECTION_AGENT");
        this.elementSelectionAgentPromptVersion = loadPropertyAsString(
                "element.selection.agent.prompt.version", "ELEMENT_SELECTION_AGENT_PROMPT_VERSION", false);
        this.dbElementCandidateSelectionAgentPromptVersion = loadPropertyAsString(
                "db.element.selection.agent.prompt.version", "ELEMENT_CANDIDATE_SELECTION_AGENT_PROMPT_VERSION", false);
        this.dbElementSelectionAgentModel = loadSubAgentModel("db.element.selection.agent", "DB_ELEMENT_SELECTION_AGENT");
        this.preconditionVerificationAgentModel = loadSubAgentModel("precondition.verification.agent", "PRECONDITION_VERIFICATION_AGENT");
        this.preconditionVerificationAgentPromptVersion = loadPropertyAsString(
                "precondition.verification.agent.prompt.version", "PRECONDITION_VERIFICATION_AGENT_PROMPT_VERSION", false);
        this.testStepVerificationAgentModel = loadSubAgentModel("test.step.verification.agent", "TEST_STEP_VERIFICATION_AGENT");
        this.testStepVerificationAgentPromptVersion = loadPropertyAsString(
                "test.step.verification.agent.prompt.version", "TEST_STEP_VERIFICATION_AGENT_PROMPT_VERSION", false);
        this.knowledgeSuggestionAgentModel = loadSubAgentModel("knowledge.suggestion.agent", "KNOWLEDGE_SUGGESTION_AGENT");
        this.knowledgeSuggestionAgentPromptVersion = loadPropertyAsString(
                "knowledge.suggestion.agent.prompt.version", "KNOWLEDGE_SUGGESTION_AGENT_PROMPT_VERSION", false);
        this.knowledgeCollectionElementResolutionAgentModel = loadSubAgentModel("knowledge.collection.element.resolution.agent", "KNOWLEDGE_COLLECTION_ELEMENT_RESOLUTION_AGENT");
        this.knowledgeCollectionElementResolutionAgentPromptVersion = loadPropertyAsString(
                "knowledge.collection.element.resolution.agent.prompt.version",
                "KNOWLEDGE_COLLECTION_ELEMENT_RESOLUTION_AGENT_PROMPT_VERSION", false);
        this.timingVerificationMinDelayMs = loadPropertyAsInteger(
                "timing.verification.min.delay.ms", "TIMING_VERIFICATION_MIN_DELAY_MS", false);
        this.satisfiesSimilarityThreshold = loadPropertyAsDouble(
                "satisfies.similarity.threshold", "SATISFIES_SIMILARITY_THRESHOLD", false);
        this.ancestryWindowSize = loadPropertyAsInteger(
                "ancestry.window.size", "ANCESTRY_WINDOW_SIZE", false);
        this.satisfiesStaleDays = loadPropertyAsInteger(
                "satisfies.stale.days", "SATISFIES_STALE_DAYS", false);
        this.stabilityPenaltyThreshold = loadPropertyAsDouble(
                "stability.penalty.threshold", "STABILITY_PENALTY_THRESHOLD", false);
        this.healthReportOutputPath = loadPropertyAsString("health.report.output.path", "HEALTH_REPORT_OUTPUT_PATH", false);
        this.healthWarningThreshold = loadPropertyAsInteger(
                "health.warning.threshold", "HEALTH_WARNING_THRESHOLD", false);
        this.healthCriticalThreshold = loadPropertyAsInteger(
                "health.critical.threshold", "HEALTH_CRITICAL_THRESHOLD", false);
        this.elementAppearanceHistorySize = loadPropertyAsInteger(
                "element.appearance.history.size", "ELEMENT_APPEARANCE_HISTORY_SIZE", false);
        this.failureHintsStaleDays = loadPropertyAsInteger(
                "failure.hints.stale.days", "FAILURE_HINTS_STALE_DAYS", false);
        this.failureHintsMaxCount = loadPropertyAsInteger(
                "failure.hints.max.count", "FAILURE_HINTS_MAX_COUNT", false);
        this.anomalyRecordingEnabled = loadPropertyAsFlag("anomaly.recording.enabled", "ANOMALY_RECORDING_ENABLED");
        this.anomalyHistorySize = loadPropertyAsInteger(
                "anomaly.history.size", "ANOMALY_HISTORY_SIZE", false);
        this.runHistorySize = loadPropertyAsInteger("run.history.size", "RUN_HISTORY_SIZE", false);
        this.anomalyTimingOutlierFactor = loadPropertyAsDouble(
                "anomaly.timing.outlier.factor", "ANOMALY_TIMING_OUTLIER_FACTOR", false);
        this.healthRecentWindowDays = loadPropertyAsInteger(
                "health.recent.window.days", "HEALTH_RECENT_WINDOW_DAYS", false);
        this.locationHistoryAndFailureHintsCollectionEnabled = loadPropertyAsFlag(
                "location.history.and.failure.hints.collection.enabled", "LOCATION_HISTORY_AND_FAILURE_HINTS_COLLECTION_ENABLED");
        this.uiElementDescriptionMatcherAgentImageDetailLevel = loadPropertyAsEnum(
                "ui.element.description.matcher.agent.image.detail.level", "UI_ELEMENT_DESCRIPTION_MATCHER_AGENT_IMAGE_DETAIL_LEVEL",
                DetailLevel.class);
        this.uiStateCheckAgentImageDetailLevel = loadPropertyAsEnum(
                "ui.state.check.agent.image.detail.level", "UI_STATE_CHECK_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.elementBoundingBoxAgentImageDetailLevel = loadPropertyAsEnum(
                "element.bounding.box.agent.image.detail.level", "ELEMENT_BOUNDING_BOX_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.uiElementVisualMatchAgentImageDetailLevel = loadPropertyAsEnum(
                "element.selection.agent.image.detail.level", "ELEMENT_SELECTION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.dbElementCandidateSelectionAgentImageDetailLevel = loadPropertyAsEnum(
                "db.element.selection.agent.image.detail.level", "DB_ELEMENT_SELECTION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.preconditionVerificationAgentImageDetailLevel = loadPropertyAsEnum(
                "precondition.verification.agent.image.detail.level", "PRECONDITION_VERIFICATION_AGENT_IMAGE_DETAIL_LEVEL",
                DetailLevel.class);
        this.testStepVerificationAgentImageDetailLevel = loadPropertyAsEnum(
                "test.step.verification.agent.image.detail.level", "TEST_STEP_VERIFICATION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.knowledgeSuggestionAgentImageDetailLevel = loadPropertyAsEnum(
                "knowledge.suggestion.agent.image.detail.level", "KNOWLEDGE_SUGGESTION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.preconditionActionAgentImageDetailLevel = loadPropertyAsEnum(
                "precondition.action.agent.image.detail.level", "PRECONDITION_ACTION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.testStepActionAgentImageDetailLevel = loadPropertyAsEnum(
                "test.step.action.agent.image.detail.level", "TEST_STEP_ACTION_AGENT_IMAGE_DETAIL_LEVEL", DetailLevel.class);
        this.panelPort = loadPropertyAsInteger("panel.port", "PANEL_PORT", false);
        this.panelHost = loadPropertyAsString("panel.host", "PANEL_HOST", false);
        this.panelPassword = loadPropertyAsString("panel.password", "PANEL_PASSWORD", true);
        // Not a secret, but logging the value would print the whole multi-line PEM chain at startup
        this.panelTlsCert = loadPropertyAsString("panel.tls.cert", "PANEL_TLS_CERT", true);
        this.panelTlsKey = loadPropertyAsString("panel.tls.key", "PANEL_TLS_KEY", true);
        this.panelExternalUrl = loadPropertyAsString("panel.external.url", "PANEL_EXTERNAL_URL", false);
        this.panelSessionIdleTimeoutMinutes = loadPropertyAsInteger(
                "panel.session.idle.timeout.minutes", "PANEL_SESSION_IDLE_TIMEOUT_MINUTES", false);
        this.panelSessionAbsoluteTimeoutHours = loadPropertyAsInteger(
                "panel.session.absolute.timeout.hours", "PANEL_SESSION_ABSOLUTE_TIMEOUT_HOURS", false);
        this.panelPromptMaxWaitMinutes = loadPropertyAsInteger(
                "panel.prompt.max.wait.minutes", "PANEL_PROMPT_MAX_WAIT_MINUTES", false);
        this.panelLiveControlEnabled = loadPropertyAsFlag("panel.live.control.enabled", "PANEL_LIVE_CONTROL_ENABLED");
        this.vncSocketPath = loadPropertyAsString("vnc.socket.path", "VNC_SOCKET_PATH", false);
        this.testBrowser = loadPropertyAsString("test.browser", "TEST_BROWSER", false);
        this.testEnvironment = loadPropertyAsString("test.environment", "TEST_ENVIRONMENT", false);
        this.browserCommand = loadPropertyAsString("browser.command", "BROWSER_COMMAND", false);
    }

    private final ConfigProperty<DetailLevel> uiElementDescriptionMatcherAgentImageDetailLevel;

    public DetailLevel getUiElementDescriptionMatcherAgentImageDetailLevel() {
        return uiElementDescriptionMatcherAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> uiStateCheckAgentImageDetailLevel;

    public DetailLevel getUiStateCheckAgentImageDetailLevel() {
        return uiStateCheckAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> elementBoundingBoxAgentImageDetailLevel;

    public DetailLevel getElementBoundingBoxAgentImageDetailLevel() {
        return elementBoundingBoxAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> uiElementVisualMatchAgentImageDetailLevel;

    public DetailLevel getUiElementVisualMatchAgentImageDetailLevel() {
        return uiElementVisualMatchAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> dbElementCandidateSelectionAgentImageDetailLevel;

    public DetailLevel getDbElementCandidateSelectionAgentImageDetailLevel() {
        return dbElementCandidateSelectionAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> preconditionVerificationAgentImageDetailLevel;

    public DetailLevel getPreconditionVerificationAgentImageDetailLevel() {
        return preconditionVerificationAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> testStepVerificationAgentImageDetailLevel;

    public DetailLevel getTestStepVerificationAgentImageDetailLevel() {
        return testStepVerificationAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> knowledgeSuggestionAgentImageDetailLevel;

    public DetailLevel getKnowledgeSuggestionAgentImageDetailLevel() {
        return knowledgeSuggestionAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> preconditionActionAgentImageDetailLevel;

    public DetailLevel getPreconditionActionAgentImageDetailLevel() {
        return preconditionActionAgentImageDetailLevel.value();
    }

    private final ConfigProperty<DetailLevel> testStepActionAgentImageDetailLevel;

    public DetailLevel getTestStepActionAgentImageDetailLevel() {
        return testStepActionAgentImageDetailLevel.value();
    }


    private final ConfigProperty<String> screenshotsSaveFolder;

    public String getScreenshotsSaveFolder() {
        return screenshotsSaveFolder.value();
    }

    // -----------------------------------------------------
    // Debugging, retrieval and action timing
    private final ConfigProperty<Boolean> debugMode;
    private final ConfigProperty<Integer> retrieverTopN;
    private final ConfigProperty<Integer> verificationRetryTimeoutMillis;
    private final ConfigProperty<Integer> actionVerificationDelayMillis;
    private final ConfigProperty<Integer> maxActionExecutionDurationMillis;

    public boolean isDebugMode() {
        return debugMode.value();
    }

    public int getRetrieverTopN() {
        return retrieverTopN.value();
    }

    /** The retries of a failed verification: the action retries, within the verification's own time limit. */
    public RetryPolicy getVerificationRetryPolicy() {
        var actionRetryPolicy = getActionRetryPolicy();
        return new RetryPolicy(actionRetryPolicy.maxRetries(), actionRetryPolicy.delayMillis(), verificationRetryTimeoutMillis.value());
    }

    public int getActionVerificationDelayMillis() {
        return actionVerificationDelayMillis.value();
    }

    public int getMaxActionExecutionDurationMillis() {
        return maxActionExecutionDurationMillis.value();
    }

    // -----------------------------------------------------
    // Execution Mode Configuration
    private final ConfigProperty<ExecutionMode> executionMode;

    /**
     * Returns the current execution mode.
     */
    public ExecutionMode getExecutionMode() {
        return executionMode.value();
    }

    /** The budgets of a task, without an execution time limit while an operator can intervene. */
    @Override
    public @NotNull BudgetSettings budgets() {
        var budgets = super.budgets();
        return isFullyUnattended()
                ? budgets
                : new BudgetSettings(budgets.tokenBudget(), budgets.toolCallsBudget(), 0, budgets.requestLimitPerTask(),
                budgets.toolCallsLimitPerTask());
    }

    /**
     * Returns true if the agent is running in fully unattended mode (no operator interaction).
     */
    public boolean isFullyUnattended() {
        return getExecutionMode() == ExecutionMode.UNATTENDED;
    }

    /**
     * Returns true if the agent is running in supervised mode (autonomous with halt option).
     */
    public boolean isSupervised() {
        return getExecutionMode() == ExecutionMode.SUPERVISED;
    }


    private final ConfigProperty<Integer> supervisedCountdownSeconds;

    /**
     * Returns the countdown duration in seconds for supervised mode halt popup.
     */
    public int getSupervisedCountdownSeconds() {
        return supervisedCountdownSeconds.value();
    }

    // -----------------------------------------------------
    // Screenshot Configuration
    private final ConfigProperty<Boolean> hdrCorrectionEnabled;

    public boolean isHdrCorrectionEnabled() {
        return hdrCorrectionEnabled.value();
    }

    // -----------------------------------------------------
    // Video Recording
    private final ConfigProperty<Boolean> screenRecordingEnabled;
    private final ConfigProperty<String> screenRecordingFolder;
    private final ConfigProperty<Integer> videoBitrate;
    private final ConfigProperty<String> screenRecordingFormat;
    private final ConfigProperty<Integer> screenRecordingFrameRate;

    public boolean getScreenRecordingEnabled() {
        return screenRecordingEnabled.value();
    }

    public String getScreenRecordingFolder() {
        return screenRecordingFolder.value();
    }

    public int getRecordingBitrate() {
        return videoBitrate.value();
    }

    public String getRecordingFormat() {
        return screenRecordingFormat.value();
    }

    public int getRecordingFrameRate() {
        if (screenRecordingFrameRate.value() <= 0) {
            throw new IllegalArgumentException("Video recording frame rate must be a positive integer.");
        }
        return screenRecordingFrameRate.value();
    }

    // -----------------------------------------------------
    // Element Config
    private final ConfigProperty<String> elementBoundingBoxColorName;

    public String getElementBoundingBoxColorName() {
        return elementBoundingBoxColorName.value();
    }

    private final ConfigProperty<Double> elementRetrievalMinTargetScore;

    public double getElementRetrievalMinTargetScore() {
        return elementRetrievalMinTargetScore.value();
    }

    private final ConfigProperty<Double> elementRetrievalMinGeneralScore;

    public double getElementRetrievalMinGeneralScore() {
        return elementRetrievalMinGeneralScore.value();
    }

    private final ConfigProperty<Double> elementLocatorVisualSimilarityThreshold;

    public double getElementLocatorVisualSimilarityThreshold() {
        return elementLocatorVisualSimilarityThreshold.value();
    }

    private final ConfigProperty<Integer> elementLocatorTopVisualMatches;

    public int getElementLocatorTopVisualMatches() {
        return elementLocatorTopVisualMatches.value();
    }

    private final ConfigProperty<Double> foundMatchesDimensionDeviationRatio;

    public double getFoundMatchesDimensionDeviationRatio() {
        return foundMatchesDimensionDeviationRatio.value();
    }

    private final ConfigProperty<Integer> elementLocatorVisualGroundingVoteCount;

    public int getElementLocatorVisualGroundingVoteCount() {
        return elementLocatorVisualGroundingVoteCount.value();
    }

    private final ConfigProperty<Integer> elementLocatorValidationVoteCount;

    public int getElementLocatorValidationVoteCount() {
        return elementLocatorValidationVoteCount.value();
    }

    private final ConfigProperty<Double> bboxClusteringMinIntersectionRatio;

    public double getBboxClusteringMinIntersectionRatio() {
        return bboxClusteringMinIntersectionRatio.value();
    }

    private final ConfigProperty<Integer> bboxScreenshotLongestAllowedDimensionPixels;

    public int getBboxScreenshotLongestAllowedDimensionPixels() {
        return bboxScreenshotLongestAllowedDimensionPixels.value();
    }

    private final ConfigProperty<Integer> maxModelImagePixels;

    public int getMaxModelImagePixels() {
        return maxModelImagePixels.value();
    }

    private final ConfigProperty<Double> bboxScreenshotMaxSizeMegapixels;

    public double getBboxScreenshotMaxSizeMegapixels() {
        return bboxScreenshotMaxSizeMegapixels.value();
    }

    private final ConfigProperty<Boolean> boundingBoxAlreadyNormalized;

    public boolean isBoundingBoxAlreadyNormalized() {
        return boundingBoxAlreadyNormalized.value();
    }

    private final ConfigProperty<GroundingOutputFormat> groundingOutputFormat;

    public GroundingOutputFormat getGroundingOutputFormat() {
        return groundingOutputFormat.value();
    }

    private final ConfigProperty<Boolean> algorithmicSearchEnabled;

    private final ConfigProperty<Boolean> atomicVerificationEnabled;

    public boolean isAtomicVerificationEnabled() {
        return atomicVerificationEnabled.value();
    }

    private final ConfigProperty<Integer> verificationModelMaxRetries;

    public int getVerificationModelMaxRetries() {
        return verificationModelMaxRetries.value();
    }

    public boolean isAlgorithmicSearchEnabled() {
        return algorithmicSearchEnabled.value();
    }

    private final ConfigProperty<Boolean> skipUiElementSelectionForVision;

    public boolean skipBestUiElementMatchSelection() {
        return skipUiElementSelectionForVision.value();
    }

    // -----------------------------------------------------
    // Operator prompts
    private final ConfigProperty<Integer> failureContextDialogCountdownSeconds;

    /** Returns the countdown in seconds after which the failure-context prompt is dismissed unless the operator holds it. */
    public int getFailureContextDialogCountdownSeconds() {
        return failureContextDialogCountdownSeconds.value();
    }

    private final ConfigProperty<Integer> elementResolutionMaxDurationMillis;

    /**
     * Returns the budget in milliseconds for a single interactive UI element resolution started from the procedure editor.
     */
    public int getElementResolutionMaxDurationMillis() {
        return elementResolutionMaxDurationMillis.value();
    }

    private final ConfigProperty<Integer> mouseScrollNotchesPerAttempt;

    public int getMouseScrollNotchesPerAttempt() {
        if (mouseScrollNotchesPerAttempt.value() <= 0) {
            throw new IllegalArgumentException("Mouse scroll notches per attempt must be a positive integer.");
        }
        return mouseScrollNotchesPerAttempt.value();
    }

    // -----------------------------------------------------
    // Knowledge Persistence Configuration (Neo4j)
    private final ConfigProperty<Integer> knowledgeMaxDepth;
    private final ConfigProperty<Double> knowledgeMatchConfidenceHigh;
    private final ConfigProperty<Double> knowledgeMatchConfidenceLow;
    private final ConfigProperty<Integer> knowledgeMatchTopN;
    private final ConfigProperty<Integer> procedureLookupDelayMs;

    public int getKnowledgeMaxDepth() {
        return knowledgeMaxDepth.value();
    }

    public double getKnowledgeMatchConfidenceHigh() {
        return knowledgeMatchConfidenceHigh.value();
    }

    public double getKnowledgeMatchConfidenceLow() {
        return knowledgeMatchConfidenceLow.value();
    }

    public int getKnowledgeMatchTopN() {
        return knowledgeMatchTopN.value();
    }

    public int getProcedureLookupDelayMs() {
        return procedureLookupDelayMs.value();
    }

    // UI Element Description Extraction Agent
    private final String uiElementDescriptionExtractionAgentModel;

    public @NotNull String getUiElementDescriptionExtractionAgentModel() {
        return uiElementDescriptionExtractionAgentModel;
    }



    private final ConfigProperty<String> uiElementDescriptionExtractionAgentPromptVersion;

    public String getUiElementDescriptionExtractionAgentPromptVersion() {
        return uiElementDescriptionExtractionAgentPromptVersion.value();
    }

    // UI Element Description Matcher Agent
    private final String uiElementDescriptionMatcherAgentModel;

    public @NotNull String getUiElementDescriptionMatcherAgentModel() {
        return uiElementDescriptionMatcherAgentModel;
    }



    private final ConfigProperty<String> uiElementDescriptionMatcherAgentPromptVersion;

    public String getUiElementDescriptionMatcherAgentPromptVersion() {
        return uiElementDescriptionMatcherAgentPromptVersion.value();
    }

    // UI State Check Agent
    private final String uiStateCheckAgentModel;

    public @NotNull String getUiStateCheckAgentModel() {
        return uiStateCheckAgentModel;
    }



    private final ConfigProperty<String> uiStateCheckAgentPromptVersion;

    public String getUiStateCheckAgentPromptVersion() {
        return uiStateCheckAgentPromptVersion.value();
    }

    // Element Bounding Box Agent
    private final String elementBoundingBoxAgentModel;

    public @NotNull String getElementBoundingBoxAgentModel() {
        return elementBoundingBoxAgentModel;
    }



    private final ConfigProperty<String> elementBoundingBoxAgentPromptVersion;

    public String getElementBoundingBoxAgentPromptVersion() {
        return elementBoundingBoxAgentPromptVersion.value();
    }

    // Element Selection Agent
    private final String uiElementVisualMatchAgentModel;

    public @NotNull String getUiElementVisualMatchAgentModel() {
        return uiElementVisualMatchAgentModel;
    }



    private final ConfigProperty<String> elementSelectionAgentPromptVersion;

    public String getElementSelectionAgentPromptVersion() {
        return elementSelectionAgentPromptVersion.value();
    }

    // DB Element Selection Agent
    private final ConfigProperty<String> dbElementCandidateSelectionAgentPromptVersion;

    public String getDbElementCandidateSelectionAgentPromptVersion() {
        return dbElementCandidateSelectionAgentPromptVersion.value();
    }

    // Element Selection Agent
    private final String dbElementSelectionAgentModel;


    public @NotNull String getDbElementCandidateSelectionAgentModel() {
        return dbElementSelectionAgentModel;
    }



    // Precondition Verification Agent
    private final String preconditionVerificationAgentModel;

    public @NotNull String getPreconditionVerificationAgentModel() {
        return preconditionVerificationAgentModel;
    }



    private final ConfigProperty<String> preconditionVerificationAgentPromptVersion;

    public String getPreconditionVerificationAgentPromptVersion() {
        return preconditionVerificationAgentPromptVersion.value();
    }

    // Test Step Verification Agent
    private final String testStepVerificationAgentModel;

    public @NotNull String getTestStepVerificationAgentModel() {
        return testStepVerificationAgentModel;
    }



    private final ConfigProperty<String> testStepVerificationAgentPromptVersion;

    public String getTestStepVerificationAgentPromptVersion() {
        return testStepVerificationAgentPromptVersion.value();
    }

    // Knowledge Suggestion Agent
    private final String knowledgeSuggestionAgentModel;

    public @NotNull String getKnowledgeSuggestionAgentModel() {
        return knowledgeSuggestionAgentModel;
    }



    private final ConfigProperty<String> knowledgeSuggestionAgentPromptVersion;

    public String getKnowledgeSuggestionAgentPromptVersion() {
        return knowledgeSuggestionAgentPromptVersion.value();
    }

    // Collecting knowledge Element Resolution Agent
    private final String knowledgeCollectionElementResolutionAgentModel;

    public @NotNull String getKnowledgeCollectionElementResolutionAgentModel() {
        return knowledgeCollectionElementResolutionAgentModel;
    }



    private final ConfigProperty<String> knowledgeCollectionElementResolutionAgentPromptVersion;

    public String getKnowledgeCollectionElementResolutionAgentPromptVersion() {
        return knowledgeCollectionElementResolutionAgentPromptVersion.value();
    }

    // -----------------------------------------------------
    // Knowledge Graph Enhancements Tunable Parameters


    private final ConfigProperty<Integer> timingVerificationMinDelayMs;

    public int getTimingVerificationMinDelayMs() {
        return timingVerificationMinDelayMs.value();
    }

    private final ConfigProperty<Double> satisfiesSimilarityThreshold;

    public double getSatisfiesSimilarityThreshold() {
        return satisfiesSimilarityThreshold.value();
    }

    private final ConfigProperty<Integer> ancestryWindowSize;

    public int getAncestryWindowSize() {
        return ancestryWindowSize.value();
    }

    private final ConfigProperty<Integer> satisfiesStaleDays;

    public int getSatisfiesStaleDays() {
        return satisfiesStaleDays.value();
    }

    private final ConfigProperty<Double> stabilityPenaltyThreshold;

    public double getStabilityPenaltyThreshold() {
        return stabilityPenaltyThreshold.value();
    }

    private final ConfigProperty<String> healthReportOutputPath;

    public String getHealthReportOutputPath() {
        return healthReportOutputPath.value();
    }

    private final ConfigProperty<Integer> healthWarningThreshold;

    public int getHealthWarningThreshold() {
        return healthWarningThreshold.value();
    }

    private final ConfigProperty<Integer> healthCriticalThreshold;

    public int getHealthCriticalThreshold() {
        return healthCriticalThreshold.value();
    }

    private final ConfigProperty<Boolean> locationHistoryAndFailureHintsCollectionEnabled;

    public boolean isLocationHistoryAndFailureHintsCollectionEnabled() {
        return locationHistoryAndFailureHintsCollectionEnabled.value();
    }

    private final ConfigProperty<Integer> elementAppearanceHistorySize;

    public int getElementAppearanceHistorySize() {
        return requirePositive("element.appearance.history.size", elementAppearanceHistorySize.value());
    }

    private final ConfigProperty<Integer> failureHintsStaleDays;

    public int getFailureHintsStaleDays() {
        return requirePositive("failure.hints.stale.days", failureHintsStaleDays.value());
    }

    private final ConfigProperty<Integer> failureHintsMaxCount;

    public int getFailureHintsMaxCount() {
        return requirePositive("failure.hints.max.count", failureHintsMaxCount.value());
    }

    private final ConfigProperty<Boolean> anomalyRecordingEnabled;

    public boolean isAnomalyRecordingEnabled() {
        return anomalyRecordingEnabled.value();
    }

    private final ConfigProperty<Integer> anomalyHistorySize;

    public int getAnomalyHistorySize() {
        return requirePositive("anomaly.history.size", anomalyHistorySize.value());
    }

    private final ConfigProperty<Integer> runHistorySize;

    public int getRunHistorySize() {
        return requirePositive("run.history.size", runHistorySize.value());
    }

    private final ConfigProperty<Double> anomalyTimingOutlierFactor;

    public double getAnomalyTimingOutlierFactor() {
        return requireOutlierFactor(anomalyTimingOutlierFactor.value());
    }

    // A factor of 1 or less would flag every step that is not faster than its average as a timing outlier
    static double requireOutlierFactor(double factor) {
        if (factor <= 1) {
            throw new IllegalArgumentException("anomaly.timing.outlier.factor must be greater than 1, but is %s".formatted(factor));
        }
        return factor;
    }

    private final ConfigProperty<Integer> healthRecentWindowDays;

    public int getHealthRecentWindowDays() {
        return requirePositive("health.recent.window.days", healthRecentWindowDays.value());
    }

    private final ConfigProperty<Integer> panelPort;

    public int getPanelPort() {
        return panelPort.value();
    }

    private final ConfigProperty<String> panelHost;

    public String getPanelHost() {
        return panelHost.value();
    }

    private final ConfigProperty<String> panelPassword;

    public Optional<String> getPanelPassword() {
        return nonBlank(panelPassword);
    }

    private final ConfigProperty<String> panelTlsCert;

    public Optional<String> getPanelTlsCert() {
        return nonBlank(panelTlsCert);
    }

    private final ConfigProperty<String> panelTlsKey;

    public Optional<String> getPanelTlsKey() {
        return nonBlank(panelTlsKey);
    }

    public boolean isPanelTlsConfigured() {
        return getPanelTlsCert().isPresent() && getPanelTlsKey().isPresent();
    }

    private final ConfigProperty<String> panelExternalUrl;

    public Optional<String> getPanelExternalUrl() {
        return nonBlank(panelExternalUrl);
    }

    private final ConfigProperty<Integer> panelSessionIdleTimeoutMinutes;

    public Duration getPanelSessionIdleTimeout() {
        return Duration.ofMinutes(requirePositive("panel.session.idle.timeout.minutes", panelSessionIdleTimeoutMinutes.value()));
    }

    private final ConfigProperty<Integer> panelSessionAbsoluteTimeoutHours;

    public Duration getPanelSessionAbsoluteTimeout() {
        return Duration.ofHours(requirePositive("panel.session.absolute.timeout.hours", panelSessionAbsoluteTimeoutHours.value()));
    }

    private final ConfigProperty<Integer> panelPromptMaxWaitMinutes;

    /** Returns how long a prompt without a countdown, or with a held one, waits before its default applies or the run fails. */
    public Duration getPanelPromptMaxWait() {
        return Duration.ofMinutes(requirePositive("panel.prompt.max.wait.minutes", panelPromptMaxWaitMinutes.value()));
    }

    private final ConfigProperty<Boolean> panelLiveControlEnabled;

    public boolean isPanelLiveControlEnabled() {
        return panelLiveControlEnabled.value();
    }

    private final ConfigProperty<String> vncSocketPath;

    public Optional<String> getVncSocketPath() {
        return nonBlank(vncSocketPath);
    }

    private final ConfigProperty<String> testBrowser;

    /** The browser the system information of a test run names. */
    public String getTestBrowser() {
        return testBrowser.value();
    }

    private final ConfigProperty<String> testEnvironment;

    /** The environment the system information of a test run names. */
    public String getTestEnvironment() {
        return testEnvironment.value();
    }

    private final ConfigProperty<String> browserCommand;

    /** The command that starts the browser on Linux. */
    public String getBrowserCommand() {
        return browserCommand.value();
    }

    /**
     * The shape in which the visual grounding model is asked to report an element's location.
     */
    enum GroundingOutputFormat {
        /** Two opposite corners of the element, the default for general-purpose vision models such as Gemini and Claude. */
        BOUNDING_BOX,

        /**
         * The position to click plus the element's size, as GUI grounding models such as Holo3.1 natively predict it; only the click
         * position is reliable, and the {@code hcompany} and {@code qwen} providers are asked for it alone through a JSON schema.
         */
        CENTER_AND_SIZE
    }
}