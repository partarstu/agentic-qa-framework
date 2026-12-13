// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
@io.avaje.inject.InjectModule(
        provides = {
                org.quaia.core.AgentConfig.class,
                org.quaia.core.manager.BudgetManager.class,
                org.quaia.core.config.scopes.BaseAgentRequestScope.class,
                org.quaia.core.model.ModelFactory.class,
                org.quaia.core.model.TestExecutionContext.class,
                org.quaia.core.model.ChatModelEventListener.class,
                org.quaia.core.tools.TestContextDataTools.class,
                org.quaia.core.utils.LogCapture.class,
                org.quaia.core.AbstractServer.class,
                org.quaia.core.a2a.AgentExecutionResource.class
        },
        requires = {}
)
package org.quaia.core;
