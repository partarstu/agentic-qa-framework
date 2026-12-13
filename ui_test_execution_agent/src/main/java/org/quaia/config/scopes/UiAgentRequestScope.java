// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.config.scopes;

import io.avaje.inject.InjectModule;
import jakarta.inject.Scope;
import org.quaia.core.config.scopes.BaseAgentRequestScope;

@Scope
@InjectModule(requires = BaseAgentRequestScope.class)
public @interface UiAgentRequestScope {
}