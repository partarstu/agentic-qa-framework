// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
@InjectModule(requires = {
        AgentConfig.class,
        BaseAgentRequestScope.class,
        BudgetManager.class,
        ModelFactory.class,
        GenAiMetrics.class,
        TestExecutionContext.class,
        TestContextDataTools.class,
        LogCapture.class,
        AbstractServer.class,
        AgentExecutionResource.class,
        StreamingEventEmitter.class,
        VisualStateHolder.class
})
package org.quaia;

import io.avaje.inject.InjectModule;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.tools.TestContextDataTools;
import org.quaia.core.utils.LogCapture;
import org.quaia.core.AbstractServer;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.config.scopes.BaseAgentRequestScope;
import org.quaia.model.VisualStateHolder;