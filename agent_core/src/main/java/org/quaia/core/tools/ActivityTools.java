// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ScopedValue.CallableOp;
import java.util.function.Consumer;

/**
 * Lets an agent report what it is doing to the caller of the task it runs in. Thread-safe.
 */
public class ActivityTools extends AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(ActivityTools.class);
    private static final ScopedValue<Consumer<String>> TASK_ACTIVITY_SINK = ScopedValue.newInstance();

    /** The instruction appended to the system prompt of every agent that has this tool. */
    public static final String SYSTEM_PROMPT_INSTRUCTION =
            "A tool that reports your current activity is available - call it before any other tool call or reasoning phase.";

    @Tool("""
            Reports your current activity to the dashboard. Call it with one short sentence (at most 120 characters) describing what \
            you are about to do, whenever you start a new reasoning phase or before invoking any other tool. \
            Examples: "Fetching Jira issue PROJ-123", "Generating test steps for AC-2".""")
    public void reportActivity(@P("One short sentence describing what you are about to do.") String description) {
        currentSink().accept(description);
    }

    /**
     * Runs the action with every activity reported on its thread forwarded to the sink.
     */
    public static <T, X extends Throwable> T callReportingTo(@NotNull Consumer<String> sink, @NotNull CallableOp<? extends T, X> action)
            throws X {
        return ScopedValue.where(TASK_ACTIVITY_SINK, sink).call(action);
    }

    /** The sink the activity reported on the calling thread goes to; without a task that receives it, the activity is dropped. */
    public static @NotNull Consumer<String> currentSink() {
        return TASK_ACTIVITY_SINK.orElse(ActivityTools::drop);
    }

    private static void drop(String description) {
        LOG.debug("No task receives activity updates; dropping the activity update: {}", description);
    }
}
