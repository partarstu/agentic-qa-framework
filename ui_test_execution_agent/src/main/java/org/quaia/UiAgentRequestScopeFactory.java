// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import io.avaje.inject.BeanScope;
import jakarta.inject.Singleton;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.config.scopes.RequestScopes;
import org.quaia.model.VisualStateHolder;
import org.quaia.model.VisualStateHolder.VisualState;

@Singleton
public class UiAgentRequestScopeFactory {
    private final BeanScope appScope;

    public UiAgentRequestScopeFactory(BeanScope appScope) {
        this.appScope = appScope;
    }

    public BeanScope create(VisualState visualState, StreamingEventEmitter eventEmitter) {
        return RequestScopes.create(appScope, eventEmitter, new UiAgentRequestModule(), new VisualStateHolder(visualState));
    }
}
