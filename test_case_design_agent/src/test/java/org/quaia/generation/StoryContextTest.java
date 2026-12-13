// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.generation;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.agents.AcceptanceCriteriaAgent.AcceptanceCriterion;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.jira.JiraRestClient.FieldText;
import org.quaia.core.clients.jira.JiraRestClient.IssueText;
import org.quaia.design.DesignSession;
import org.quaia.generation.StoryContext.StoryReadException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SequencedMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StoryContextTest {
    private static final TextContent ATTACHMENT = TextContent.from("x");

    @Mock
    private JiraRestClient jira;

    @Test
    void readStory_shouldReadTheStorysTextAndNumericIdOnce_intoTheSession() {
        when(jira.issue("PROJ-5")).thenReturn(new IssueText("10005", "PROJ-5", "Login", "Users log in.",
                List.of(new FieldText("Business rules", "Three attempts at most."))));
        var session = new DesignSession("PROJ-5");
        var storyContext = new StoryContext(jira);

        storyContext.readStory(session);
        storyContext.readStory(session);

        verify(jira).issue("PROJ-5");
        assertThat(session.storyId()).hasValue(10005);
        assertThat(session.storyContent()).isEqualTo("Login\n\nUsers log in.\n\nBusiness rules:\nThree attempts at most.");
    }

    @Test
    void readStory_shouldNotReadTheStory_whenTheSessionHoldsItsText() {
        var session = new DesignSession("PROJ-5");
        session.setStoryContent("Login");

        new StoryContext(jira).readStory(session);

        verifyNoInteractions(jira);
    }

    @Test
    void readStory_shouldFailWithJirasStatusAndMessage_whenJiraDoesNotShowTheStory() {
        var refusal = httpFailure(OptionalInt.of(404), "Jira API answered with status 404", "{\"errorMessages\": [\"Not there.\"]}");
        when(jira.issue("PROJ-5")).thenThrow(refusal);

        assertThatThrownBy(() -> new StoryContext(jira).readStory(new DesignSession("PROJ-5")))
                .isInstanceOf(StoryReadException.class).hasCause(refusal)
                .hasMessage("the user story could not be read: 404 {\"errorMessages\": [\"Not there.\"]}");
    }

    @Test
    void readStory_shouldFailWithWhyJiraDidNotAnswer_whenItGaveNoAnswer() {
        var unanswered = httpFailure(OptionalInt.empty(), "Jira API could not be reached: Connection reset", null);
        when(jira.issue("PROJ-5")).thenThrow(unanswered);

        assertThatThrownBy(() -> new StoryContext(jira).readStory(new DesignSession("PROJ-5")))
                .hasMessage("the user story could not be read: Jira API could not be reached: Connection reset");
    }

    private static HttpCallException httpFailure(OptionalInt status, String message, @Nullable String answer) {
        var failure = mock(HttpCallException.class);
        when(failure.statusCode()).thenReturn(status);
        lenient().when(failure.getMessage()).thenReturn(message);
        lenient().when(failure.answer()).thenReturn(Optional.ofNullable(answer));
        return failure;
    }

    @Test
    void attachments_shouldDownloadTheStorysAttachmentsOnce_andThenReuseThemFromTheSession() {
        when(jira.attachments("PROJ-5")).thenReturn(attachmentsOf(ATTACHMENT));
        var session = new DesignSession("PROJ-5");
        var storyContext = new StoryContext(jira);

        var first = storyContext.attachments(session);
        var second = storyContext.attachments(session);

        verify(jira).attachments("PROJ-5");
        assertThat(first).isEqualTo(second).containsExactly(Map.entry("a.txt", ATTACHMENT));
        assertThat(session.attachments()).contains(first);
    }

    @Test
    void parts_shouldStartWithTheStory_thenItsCriteria_thenItsAttachments() {
        var session = new DesignSession("PROJ-5");
        session.setStoryContent("Story");
        session.setAcceptanceCriteria(List.of(new AcceptanceCriterion("AC-1", "Criterion", "")));
        session.setAttachments(attachmentsOf(ATTACHMENT));

        var parts = new StoryContext(jira).parts(session);

        assertThat(parts).containsExactly(TextContent.from("## Jira issue content\nStory"),
                TextContent.from("## Acceptance criteria\n[{\"id\":\"AC-1\",\"text\":\"Criterion\",\"additionalInfo\":\"\"}]"),
                TextContent.from("=== Attachment 1 of 1: \"a.txt\" - start ==="), ATTACHMENT,
                TextContent.from("=== Attachment 1 of 1: \"a.txt\" - end ==="));
        verifyNoInteractions(jira);
    }

    private static SequencedMap<String, Content> attachmentsOf(Content attachment) {
        var attachments = new LinkedHashMap<String, Content>();
        attachments.put("a.txt", attachment);
        return Collections.unmodifiableSequencedMap(attachments);
    }
}
