// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config.scopes;

import io.avaje.inject.BeanScope;
import io.avaje.inject.spi.AvajeModule;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.BaseAgentRequestModule;
import org.quaia.core.a2a.StreamingEventEmitter;

/** Builds the bean scope of one execution request, a child of the agent's scope. */
public final class RequestScopes {
    private RequestScopes() {
    }

    /**
     * The scope of the request's beans: the shared ones of {@link BaseAgentRequestScope}, the agent's module and the given beans, each
     * registered under its own class, with the request's emitter.
     */
    public static @NotNull BeanScope create(@NotNull BeanScope parent, @NotNull StreamingEventEmitter emitter,
                                            @NotNull AvajeModule agentModule, @NotNull Object... requestBeans) {
        return BeanScope.builder()
                .parent(parent)
                .bean(StreamingEventEmitter.class, emitter)
                .beans(requestBeans)
                .modules(new BaseAgentRequestModule(), agentModule)
                .build();
    }
}
