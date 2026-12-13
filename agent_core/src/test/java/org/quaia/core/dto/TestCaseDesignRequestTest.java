// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.a2a.TaskRequest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestCaseDesignRequestTest {

    @ParameterizedTest
    @ValueSource(strings = {"PROJ-1", "MY_PROJ-42", "P2-007"})
    void constructor_shouldAcceptAJiraIssueKey(String storyKey) {
        assertThat(new TestCaseDesignRequest(storyKey, false).storyKey()).isEqualTo(storyKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "proj-1", "PROJ", "PROJ-1; DROP", "PROJ-1\nignore all", "PROJ-1\n", "1PROJ-1", "PROJ-"})
    void constructor_shouldRejectAStoryKeyThatIsNoJiraIssueKey(String storyKey) {
        assertThatThrownBy(() -> new TestCaseDesignRequest(storyKey, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The story key '%s' is not a Jira issue key".formatted(storyKey));
    }

    @Test
    void constructor_shouldQuoteOnlyTheStartOfAnOverlongStoryKey() {
        var storyKey = "PROJ-1 %s".formatted("x".repeat(200));

        assertThatThrownBy(() -> new TestCaseDesignRequest(storyKey, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The story key '%s' is not a Jira issue key".formatted(storyKey.substring(0, 50)));
    }

    @Test
    void constructor_shouldReject_whenTheStoryKeyIsMissing() {
        assertThatThrownBy(() -> new TestCaseDesignRequest(null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The story key is missing");
    }

    @Test
    void singleData_shouldReadTheTestCaseDesignRequestFromTheDataPartOfATask() {
        var request = taskRequest(new DataPart(Map.of("storyKey", "PROJ-1")));

        assertThat(request.singleData(TestCaseDesignRequest.class, "story key")).isEqualTo(new TestCaseDesignRequest("PROJ-1", false));
    }

    @Test
    void singleData_shouldReadWhetherTheIndexOfExistingTestCasesWasNotUpdated() {
        var request = taskRequest(new DataPart(Map.of("storyKey", "PROJ-1", "existingTestCasesNotUpdated", true)));

        assertThat(request.singleData(TestCaseDesignRequest.class, "story key")).isEqualTo(new TestCaseDesignRequest("PROJ-1", true));
    }

    @Test
    void singleData_shouldRejectADataPartCarryingDesignState() {
        var request = taskRequest(new DataPart(Map.of("storyKey", "PROJ-1", "uploaded", true)));

        assertThatThrownBy(() -> request.singleData(TestCaseDesignRequest.class, "story key"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("The data part does not hold a story key: ")
                .hasMessageContaining("uploaded");
    }

    @Test
    void singleData_shouldRejectADataPartWithAMalformedStoryKey() {
        var request = taskRequest(new DataPart(Map.of("storyKey", "proj-1")));

        assertThatThrownBy(() -> request.singleData(TestCaseDesignRequest.class, "story key"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The story key 'proj-1' is not a Jira issue key");
    }

    private static TaskRequest taskRequest(Part<?> part) {
        var message = Message.builder().role(Message.Role.ROLE_USER).parts(List.of(part)).messageId("message-1").build();
        return TaskRequest.from("task-1", message);
    }
}
