// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.Executors;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;

class ActivityToolsTest {
    private final ActivityTools tools = new ActivityTools();

    @Test
    void reportActivity_shouldForwardTheDescriptionToTheSinkOfTheRunningTask() {
        var reported = new ArrayList<String>();

        var result = ActivityTools.callReportingTo(reported::add, () -> {
            tools.reportActivity("Fetching Jira issue PROJ-123");
            tools.reportActivity("Searching for duplicates");
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(reported).containsExactly("Fetching Jira issue PROJ-123", "Searching for duplicates");
    }

    @Test
    void reportActivity_shouldDropTheUpdateWithADebugLine_whenNoTaskReceivesActivity() {
        var logged = loggedMessagesOf(ActivityTools.class, () -> tools.reportActivity("Fetching Jira issue PROJ-123"));

        assertThat(logged).anyMatch(line -> line.contains("dropping") && line.contains("Fetching Jira issue PROJ-123"));
    }

    @Test
    void reportActivity_shouldReachNoSink_afterTheTaskEnded() throws Exception {
        var reported = new ArrayList<String>();
        ActivityTools.callReportingTo(reported::add, () -> null);

        tools.reportActivity("After the task");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> tools.reportActivity("On another thread")).get();
        }

        assertThat(reported).isEmpty();
    }

    @Test
    void currentSink_shouldBeTheSinkOfTheRunningTask_soThatItCanBeHandedToAnotherThread() {
        var reported = new ArrayList<String>();

        var sink = ActivityTools.callReportingTo(reported::add, ActivityTools::currentSink);
        sink.accept("Reviewing focus area: testability");

        assertThat(reported).containsExactly("Reviewing focus area: testability");
    }

    @Test
    void systemPromptInstruction_shouldDescribeTheToolByItsPurpose_withoutItsName() {
        var specifications = toolSpecificationsFrom(ActivityTools.class);

        assertThat(specifications).singleElement().satisfies(specification -> {
            assertThat(ActivityTools.SYSTEM_PROMPT_INSTRUCTION).contains("A tool that reports your current activity")
                    .doesNotContain(specification.name());
            assertThat(specification.parameters().required()).containsExactly("description");
        });
    }
}
