// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.service.Result;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** The outcomes a scripted sub-agent returns or throws, in order or by its message, and the messages it got; thread-safe. */
public final class AgentScript {
    private final List<List<Content>> messages = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Object> outcomes = new ConcurrentLinkedQueue<>();
    private volatile Function<List<Content>, Object> responder = _ -> outcomes.remove();

    public AgentScript returning(Object... results) {
        outcomes.addAll(List.of(results));
        return this;
    }

    public void respondingWith(Function<List<Content>, Object> messageResponder) {
        responder = messageResponder;
    }

    public Result<?> answer(List<Content> message) {
        messages.add(message);
        var outcome = responder.apply(message);
        if (outcome instanceof RuntimeException failure) {
            throw failure;
        }
        return Result.builder().content(outcome).build();
    }

    public List<List<Content>> messages() {
        return messages;
    }

    public List<Content> lastMessage() {
        return messages.getLast();
    }
}
