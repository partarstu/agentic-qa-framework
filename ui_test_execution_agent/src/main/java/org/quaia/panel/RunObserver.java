// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.a2a.StreamingEventEmitter;
import org.quaia.core.dto.TestCase;
import org.quaia.core.dto.TestExecutionResult;
import org.quaia.dto.panel.PanelEvent.ProcedureNode;
import org.quaia.dto.panel.PanelEvent.ProcedureOutcome;
import org.quaia.knowledge_graph.model.node.StepResolution;

import java.util.List;
import java.util.UUID;

/** Follows a run for the operator panel's timeline, independent of the A2A stream it observes. */
public interface RunObserver {

    void taskStarted(@NotNull TestCase testCase);

    void taskFinished(@NotNull TestExecutionResult result);

    /** Marks the run as aborted when it was cancelled or ended without a result. */
    void taskAborted();

    /** Returns an emitter that forwards every event to {@code a2aEmitter} and to the panel. */
    @NotNull StreamingEventEmitter observe(@NotNull StreamingEventEmitter a2aEmitter);

    /** Shows the current item's decomposition: its test data and its procedures in execution order. */
    void itemOutlined(@NotNull List<String> testData, @NotNull List<ProcedureNode> procedures);

    /** Marks the procedure as executing, nested in the procedures started before it and not yet finished. */
    void procedureStarted(@NotNull UUID procedureId);

    void procedureFinished(@NotNull UUID procedureId, @NotNull ProcedureOutcome outcome);

    /** Explains how the item that just ended was resolved to a procedure. */
    void stepResolved(@NotNull StepResolution resolution);
}
