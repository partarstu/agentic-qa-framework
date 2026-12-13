// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig.AgentVariables;
import org.quaia.core.AgentConfig;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.dto.ReviewFinding.FindingSeverity;


/** The settings of the test case design agent and of its in-process generation, review and classification sub-agents. */
@Singleton
public class TestCaseDesignAgentConfig extends AgentConfig {
    private static final String MAX_ITERATIONS_VARIABLE = "TEST_CASE_DESIGN_MAX_ITERATIONS";
    private static final String FIX_MIN_SEVERITY_VARIABLE = "TEST_CASE_DESIGN_FIX_MIN_SEVERITY";

    private final ConfigProperty<Integer> maxIterations;
    private final ConfigProperty<FindingSeverity> fixMinSeverity;
    private final ModelSettings generationModelSettings;
    private final ConfigProperty<String> generationPromptVersion;
    private final ModelSettings reviewModelSettings;
    private final ConfigProperty<String> reviewPromptVersion;
    private final ModelSettings classificationModelSettings;
    private final ConfigProperty<String> classificationPromptVersion;
    private final ConfigProperty<Double> duplicateMinScore;
    private final ConfigProperty<Integer> duplicateMaxCandidates;

    @Inject
    public TestCaseDesignAgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public TestCaseDesignAgentConfig(@NotNull Function<String, String> environment) {
        super(environment, AgentVariables.of("TEST_CASE_DESIGN"));
        this.maxIterations = loadPropertyAsInteger("test.case.design.max.iterations", MAX_ITERATIONS_VARIABLE, false);
        this.fixMinSeverity = loadEnumKeepingBlank("test.case.design.fix.min.severity", FIX_MIN_SEVERITY_VARIABLE, FindingSeverity.class);
        this.generationModelSettings = modelSettingsOf("TEST_CASE_GENERATION");
        this.generationPromptVersion = loadPropertyAsString("test.case.generation.agent.prompt.version",
                "TEST_CASE_GENERATION_AGENT_PROMPT_VERSION", false);
        this.reviewModelSettings = modelSettingsOf("TEST_CASE_REVIEW");
        this.reviewPromptVersion = loadPropertyAsString(
                "test.case.review.agent.prompt.version", "TEST_CASE_REVIEW_AGENT_PROMPT_VERSION", false);
        this.classificationModelSettings = modelSettingsOf("TEST_CASE_CLASSIFICATION");
        this.classificationPromptVersion = loadPropertyAsString("test.case.classification.agent.prompt.version",
                "TEST_CASE_CLASSIFICATION_AGENT_PROMPT_VERSION", false);
        this.duplicateMinScore = loadPropertyAsDouble("test.case.duplicate.min.score", "TEST_CASE_DUPLICATE_MIN_SCORE", false);
        this.duplicateMaxCandidates = loadPropertyAsInteger(
                "test.case.duplicate.max.candidates", "TEST_CASE_DUPLICATE_MAX_CANDIDATES", false);
        requirePositive(MAX_ITERATIONS_VARIABLE, maxIterations.value());
    }

    /** The lowest similarity score at which a saved test case is a duplicate candidate of a designed one. */
    public double getTestCaseDuplicateMinScore() {
        return duplicateMinScore.value();
    }

    /** The most duplicate candidates one duplicate search of a designed test case returns. */
    public int getTestCaseDuplicateMaxCandidates() {
        return duplicateMaxCandidates.value();
    }

    /** The highest number of reviews of one design; the review loop stops when it is reached. */
    public int getMaxIterations() {
        return maxIterations.value();
    }

    /** The lowest severity of a review finding that blocks the design and gets fixed. */
    public @NotNull FindingSeverity getFixMinSeverity() {
        return fixMinSeverity.value();
    }

    public @NotNull ModelSettings getGenerationModelSettings() {
        return generationModelSettings;
    }

    /** The version of the prompts of the generation sub-agents, e.g. {@code v1.0.0}. */
    public @NotNull String getGenerationPromptVersion() {
        return generationPromptVersion.value();
    }

    public @NotNull ModelSettings getReviewModelSettings() {
        return reviewModelSettings;
    }

    /** The version of the prompts of the review sub-agents, e.g. {@code v1.0.0}. */
    public @NotNull String getReviewPromptVersion() {
        return reviewPromptVersion.value();
    }

    public @NotNull ModelSettings getClassificationModelSettings() {
        return classificationModelSettings;
    }

    /** The version of the prompt of the classification sub-agent, e.g. {@code v1.0.0}. */
    public @NotNull String getClassificationPromptVersion() {
        return classificationPromptVersion.value();
    }
}
