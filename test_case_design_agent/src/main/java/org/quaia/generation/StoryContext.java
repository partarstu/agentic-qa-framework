// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.generation;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.jira.JiraRestClient;
import org.quaia.core.clients.jira.JiraRestClient.IssueText;
import org.quaia.core.utils.JsonMappers;
import org.quaia.design.DesignSession;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.SequencedMap;

import static org.quaia.core.clients.jira.JiraRestClient.IssueMaterial.labelledAttachments;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.issueContent;
import static org.quaia.core.utils.MarkdownSections.section;

/** The story material the sub-agents of a design get: the story's attachments, downloaded once, and the context every call starts with. */
public final class StoryContext {
    static final String ACCEPTANCE_CRITERIA_SECTION = "Acceptance criteria";
    static final String STORY_NOT_READ = "the user story could not be read: %s";
    private final JiraRestClient jira;

    public StoryContext(@NotNull JiraRestClient jira) {
        this.jira = jira;
    }

    /**
     * Reads the text, without comments, and the numeric ID of the session's story into the session, unless it holds them already.
     *
     * @throws StoryReadException if Jira did not show the story or did not answer
     */
    public void readStory(@NotNull DesignSession session) {
        if (!session.storyContent().isEmpty()) {
            return;
        }
        IssueText story;
        try {
            story = jira.issue(session.storyKey());
        } catch (HttpCallException e) {
            var answer = e.statusCode().isPresent()
                    ? "%d %s".formatted(e.statusCode().getAsInt(), e.answer().orElse("")).strip()
                    : errorMessageOf(e);
            throw new StoryReadException(STORY_NOT_READ.formatted(answer), e);
        }
        session.setStoryId(Long.parseLong(story.id()));
        session.setStoryContent(story.content());
    }

    /** The user story of a design could not be read, with Jira's status and message, or why Jira did not answer. */
    public static final class StoryReadException extends RuntimeException {
        StoryReadException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }

    /** The attachments of the session's story, downloaded at the first call and reused from the session afterwards. */
    public @NotNull SequencedMap<String, Content> attachments(@NotNull DesignSession session) {
        return session.attachments().orElseGet(() -> {
            session.setAttachments(jira.attachments(session.storyKey()));
            return session.attachments().orElseThrow();
        });
    }

    /**
     * The story, its acceptance criteria as JSON and its attachments, each in a section of its own, identical in every call of a design
     * and placed first, so that the provider can serve it from its prompt-prefix cache.
     */
    public @NotNull List<Content> parts(@NotNull DesignSession session) {
        var parts = new ArrayList<Content>();
        parts.add(TextContent.from(issueContent(session.storyContent())));
        var criteria = JsonMappers.toJson(session.acceptanceCriteria());
        parts.add(TextContent.from(section(SECTION_LEVEL, ACCEPTANCE_CRITERIA_SECTION, criteria)));
        parts.addAll(labelledAttachments(attachments(session)));
        return List.copyOf(parts);
    }

    /** The story context followed by the texts of one call, each a part of its own. */
    public static @NotNull List<Content> withParts(@NotNull List<Content> context, @NotNull String... texts) {
        return withParts(context, List.of(texts));
    }

    /** The story context followed by the texts of one call, each a part of its own. */
    public static @NotNull List<Content> withParts(@NotNull List<Content> context, @NotNull Collection<String> texts) {
        var parts = new ArrayList<Content>(context);
        texts.forEach(text -> parts.add(TextContent.from(text)));
        return List.copyOf(parts);
    }
}
