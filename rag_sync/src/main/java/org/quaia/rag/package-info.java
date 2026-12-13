// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
@InjectModule(requires = {
        AgentConfig.class,
        BudgetManager.class,
        VectorSearch.class,
        TestManagementClient.class
})
package org.quaia.rag;

import io.avaje.inject.InjectModule;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.testmanagement.TestManagementClient;
import org.quaia.core.clients.vector.VectorSearch;
import org.quaia.core.manager.BudgetManager;
