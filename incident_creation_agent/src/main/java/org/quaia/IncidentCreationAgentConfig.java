// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.AgentConfig.AgentVariables;
import org.quaia.core.AgentConfig;

import java.util.List;

@Singleton
public class IncidentCreationAgentConfig extends AgentConfig {
    private static final String VALUE_DESCRIPTION_SEPARATOR = ":";

    private final ConfigProperty<Double> minSimilarityScore;
    private final List<Priority> priorities;
    private final ConfigProperty<List<String>> terminalStatuses;
    private final ConfigProperty<String> duplicateDetectionPromptVersion;
    private final ConfigProperty<String> jiraBugIssueType;

    /** A priority the agent may assign, with the description that tells the model when to assign it; none for a bare value. */
    public record Priority(@NotNull String value, @Nullable String description) {
        static Priority parse(String setting) {
            int separatorIndex = setting.indexOf(VALUE_DESCRIPTION_SEPARATOR);
            if (separatorIndex < 0) {
                return new Priority(setting, null);
            }
            return new Priority(setting.substring(0, separatorIndex).strip(), setting.substring(separatorIndex + 1).strip());
        }
    }

    @Inject
    public IncidentCreationAgentConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public IncidentCreationAgentConfig(@NotNull Function<String, String> environment) {
        super(environment, AgentVariables.of("INCIDENT_CREATION"));
        this.minSimilarityScore = loadPropertyAsDouble(
                "incident.creation.min.similarity.score", "INCIDENT_CREATION_MIN_SIMILARITY_SCORE", false);
        this.priorities = loadPropertyAsList("incident.creation.priority.values", "INCIDENT_CREATION_PRIORITY_VALUES").value().stream()
                .map(Priority::parse)
                .toList();
        this.terminalStatuses = loadPropertyAsList("incident.creation.terminal.statuses", "INCIDENT_CREATION_TERMINAL_STATUSES");
        this.duplicateDetectionPromptVersion = loadPropertyAsString("incident.creation.duplicate.detection.agent.prompt.version",
                "INCIDENT_CREATION_DUPLICATE_DETECTION_AGENT_PROMPT_VERSION", false);
        this.jiraBugIssueType = loadPropertyAsString("jira.bug.issue.type", "JIRA_BUG_ISSUE_TYPE", false);
    }

    /** The lowest similarity score at which an existing incident counts as a duplicate candidate. */
    public double getMinSimilarityScore() {
        return minSimilarityScore.value();
    }

    /** The priorities the agent may assign, from the comma-separated {@code <value>:<description>} pairs of the setting. */
    public @NotNull List<Priority> getPriorities() {
        return priorities;
    }

    /** The Jira statuses whose incidents are left out of the duplicate detection. */
    public @NotNull List<String> getTerminalStatuses() {
        return terminalStatuses.value();
    }

    public @NotNull String getDuplicateDetectionPromptVersion() {
        return duplicateDetectionPromptVersion.value();
    }

    /** The Jira issue type of the existing incidents the duplicate search looks among. */
    public @NotNull String getJiraBugIssueType() {
        return jiraBugIssueType.value();
    }
}
