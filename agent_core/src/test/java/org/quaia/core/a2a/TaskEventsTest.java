// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.a2a.TaskEvents.LogArtifact;

import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TaskEventsTest {
    private static final LogArtifact LOG = new LogArtifact("log-id", "logs", "logs.txt");

    @Mock
    private AgentEmitter emitter;
    @Captor
    private ArgumentCaptor<List<Part<?>>> partsCaptor;

    @Test
    void logChunk_shouldStartTheArtifactAndThenAppendToIt_withTheTextAsGiven() {
        var events = new TaskEvents(emitter);
        assertThat(events.hasSentLogs(LOG)).isFalse();

        assertThat(events.logChunk(LOG, "first\nsecond", false)).isTrue();
        assertThat(events.logChunk(LOG, "", true)).isTrue();

        verify(emitter).addArtifact(partsCaptor.capture(), eq("log-id"), eq("logs"), isNull(), eq(false), eq(false));
        verify(emitter).addArtifact(anyList(), eq("log-id"), eq("logs"), isNull(), eq(true), eq(true));
        var file = (FileWithBytes) ((FilePart) partsCaptor.getValue().getFirst()).file();
        assertThat(file.mimeType()).isEqualTo("text/plain");
        assertThat(file.name()).isEqualTo("logs.txt");
        assertThat(new String(Base64.getDecoder().decode(file.bytes()), UTF_8)).isEqualTo("first\nsecond");
        assertThat(events.hasSentLogs(LOG)).isTrue();
    }

    @Test
    void logChunk_shouldReportTheFailureAndKeepTheArtifactUnstarted_whenTheChunkCannotBeSent() {
        doThrow(new IllegalStateException("queue closed"))
                .when(emitter).addArtifact(anyList(), any(), any(), any(), anyBoolean(), anyBoolean());
        var events = new TaskEvents(emitter);

        assertThat(events.logChunk(LOG, "line", false)).isFalse();
        assertThat(events.hasSentLogs(LOG)).isFalse();
    }

    @Test
    void workingStatus_shouldNotThrow_whenTheStatusCannotBeSent() {
        doThrow(new IllegalStateException("queue closed")).when(emitter).updateStatus(any(), any());

        assertThatCode(() -> new TaskEvents(emitter).workingStatus("Fetching PROJ-1")).doesNotThrowAnyException();
    }

    @Test
    void submitIfNew_shouldSubmitOnlyANewTask() {
        var newTask = mock(RequestContext.class);
        var knownTask = mock(RequestContext.class);
        when(knownTask.getTask()).thenReturn(mock(Task.class));

        new TaskEvents(emitter).submitIfNew(knownTask);
        verify(emitter, never()).submit();
        new TaskEvents(emitter).submitIfNew(newTask);
        verify(emitter).submit();
    }
}
