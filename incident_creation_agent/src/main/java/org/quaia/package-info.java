// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
@InjectModule(requires = {
        BudgetManager.class,
        ModelFactory.class,
        GenAiMetrics.class,
        TestManagementClient.class,
        VectorSearch.class,
        AbstractServer.class,
        AgentExecutionResource.class
})
package org.quaia;

import io.avaje.inject.InjectModule;
import org.quaia.core.AbstractServer;
import org.quaia.core.a2a.AgentExecutionResource;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.telemetry.GenAiMetrics;
