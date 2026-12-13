// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.security.SecretRegistry;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;

/**
 * The events an agent sends for one A2A task, sent one at a time in the order they are made, whichever thread makes them. Thread-safe.
 */
public final class TaskEvents {
    private static final Logger LOG = LoggerFactory.getLogger(TaskEvents.class);
    private static final String LOG_MEDIA_TYPE = "text/plain";

    private final AgentEmitter emitter;
    private final ReentrantLock emissionLock = new ReentrantLock();
    private final Set<String> startedLogArtifacts = new HashSet<>();

    /** A log artifact that grows chunk by chunk under one id. */
    public record LogArtifact(@NotNull String id, @NotNull String name, @NotNull String fileName) {
    }

    public TaskEvents(@NotNull AgentEmitter emitter) {
        this.emitter = emitter;
    }

    /** Submits the task when the request starts a new one. */
    public void submitIfNew(@NotNull RequestContext context) {
        if (context.getTask() == null) {
            emit(emitter::submit);
        }
    }

    public void startWork() {
        emit(emitter::startWork);
    }

    /** Streams the text as the message of a working status; a failure is logged, because streaming goes on without it. */
    public void workingStatus(@NotNull String text) {
        try {
            emit(() -> emitter.updateStatus(TASK_STATE_WORKING, agentMessage(text)));
        } catch (RuntimeException e) {
            LOG.warn("Failed to stream a working status to the caller; streaming goes on.", e);
        }
    }

    public void artifact(@Nullable String name, @NotNull List<Part<?>> parts) {
        emit(() -> emitter.addArtifact(parts, null, name, null));
    }

    /**
     * Appends the text to the log artifact as one {@code text/plain} chunk; a failure is logged and the text is lost, because streaming
     * goes on without it.
     *
     * @return whether the chunk was sent
     */
    public boolean logChunk(@NotNull LogArtifact artifact, @NotNull String text, boolean lastChunk) {
        var file = textFile(LOG_MEDIA_TYPE, artifact.fileName(), text);
        try {
            emit(() -> {
                var append = startedLogArtifacts.contains(artifact.id());
                emitter.addArtifact(List.of(file), artifact.id(), artifact.name(), null, append, lastChunk);
                startedLogArtifacts.add(artifact.id());
            });
            return true;
        } catch (RuntimeException e) {
            LOG.warn("Failed to stream a log chunk to the caller; streaming goes on.", e);
            return false;
        }
    }

    /** Whether a chunk of the log artifact was sent. */
    public boolean hasSentLogs(@NotNull LogArtifact artifact) {
        return call(() -> startedLogArtifacts.contains(artifact.id()));
    }

    public void complete() {
        emit(emitter::complete);
    }

    public void complete(@NotNull String messageText) {
        emit(() -> emitter.complete(agentMessage(messageText)));
    }

    public void fail(@NotNull String reason) {
        emit(() -> emitter.fail(agentMessage(reason)));
    }

    public void cancel() {
        emit(emitter::cancel);
    }

    /** A file part that carries the text as UTF-8 bytes. */
    public static @NotNull FilePart textFile(@NotNull String mediaType, @NotNull String fileName, @NotNull String text) {
        return new FilePart(new FileWithBytes(mediaType, fileName, text.getBytes(UTF_8)));
    }

    /** A text part in which every registered secret is replaced by its placeholder, for text that leaves the agent. */
    public static @NotNull TextPart redactedText(@NotNull String text) {
        return new TextPart(SecretRegistry.global().redact(text));
    }

    private Message agentMessage(String text) {
        return emitter.newAgentMessage(List.of(redactedText(text)), null);
    }

    private void emit(Runnable emission) {
        call(() -> {
            emission.run();
            return null;
        });
    }

    private <T> T call(Supplier<T> action) {
        emissionLock.lock();
        try {
            return action.get();
        } finally {
            emissionLock.unlock();
        }
    }
}
