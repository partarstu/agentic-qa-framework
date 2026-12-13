// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
@InjectModule(requires = {
        AgentConfig.class,
        AgentExecutionResource.class,
        BudgetManager.class,
        GenAiMetrics.class,
        ModelFactory.class
})
package org.quaia.orchestrator;

import io.avaje.inject.InjectModule;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
