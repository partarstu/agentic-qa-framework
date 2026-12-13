// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.avaje.inject.BeanScope;
import org.jetbrains.annotations.NotNull;
import org.quaia.a2a.UiAgentExecutor;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.panel.PanelServer;

import java.nio.file.Paths;

import static org.quaia.a2a.UiAgentExecutorAccess.executeTestCase;
import static org.quaia.core.utils.CommonUtils.deleteFolderContents;

/**
 * Bootstraps the agent the same way the server does, operator panel included, and executes a test case against whatever is
 * displayed on the screen at that moment. Shared by the manual tests so that each of them consists of nothing but the test case it runs.
 */
final class ManualAgentRunner {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ManualAgentRunner() {
    }

    static @NotNull TestExecutionResult runOnCurrentScreen(@NotNull TestCase testCase) throws Exception {
        deleteFolderContents(Paths.get("screens"));
        try (BeanScope scope = BeanScope.builder().build()) {
            scope.get(PanelServer.class).start();
            return executeTestCase(scope.get(UiAgentExecutor.class), testCase, StreamingEventEmitter.NOOP);
        }
    }
}
