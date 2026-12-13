// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto.panel;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** An event of the operator panel's stream; the stream names it, so it is serialized as a plain object without a type field. */
public sealed interface PanelEvent {

    record Snapshot(PanelState state) implements PanelEvent {
    }

    record TaskStarted(String testCaseName, List<TimelineItem> items) implements PanelEvent {
        public TaskStarted {
            items = List.copyOf(items);
        }
    }

    record ItemStarted(int index, TimelineItem item) implements PanelEvent {
    }

    record ItemFinished(int index, TimelineItem item) implements PanelEvent {
    }

    record LogLine(String line) implements PanelEvent {
    }

    /** The agent's current activity, e.g. while a tool works; a null message clears it. */
    record Status(@Nullable String message) implements PanelEvent {
    }

    record PromptOpened(PromptView prompt) implements PanelEvent {
    }

    record PromptClosed(UUID id) implements PanelEvent {
    }

    record TaskFinished(RunStatus status, @Nullable String message) implements PanelEvent {
    }

    /** The decomposition of the current item, replacing the previous one. */
    record ItemOutlined(ItemOutline outline) implements PanelEvent {
    }

    /** {@code node} is the procedure's index in the outline, -1 when the outline has no node for it. */
    record ProcedureStarted(UUID procedureId, int node) implements PanelEvent {
    }

    record ProcedureFinished(UUID procedureId, ProcedureOutcome outcome, int node, @Nullable Long durationMillis) implements PanelEvent {
    }

    /** The item at {@code index} with the resolution that explains why its procedure was chosen. */
    record StepResolved(int index, TimelineItem item) implements PanelEvent {
    }

    /** Tells a replaced tab when, from where and from which browser it was replaced. */
    record Displaced(Reason reason, Instant at, String sourceIp, String browser) implements PanelEvent {

        public enum Reason {
            @JsonProperty("taken-over") TAKEN_OVER,
            @JsonProperty("other-tab") OTHER_TAB
        }
    }

    /**
     * Everything a newly connected panel tab needs to show the run; {@code currentItem} is -1 while no item has started,
     * {@code activeProcedures} holds the procedures being executed, the root first, and {@code outline} the current item's decomposition.
     */
    record PanelState(RunStatus runStatus, @Nullable String testCaseName, List<TimelineItem> items, int currentItem,
                             @Nullable String statusMessage, @Nullable String resultMessage, List<String> logTail,
                             @Nullable PromptView prompt, List<UUID> activeProcedures, @Nullable ItemOutline outline) {

        public PanelState {
            items = List.copyOf(items);
            logTail = List.copyOf(logTail);
            activeProcedures = List.copyOf(activeProcedures);
        }
    }

    /**
     * The decomposition of the timeline item at {@code item}: its test data and its procedures in execution order (pre-order), so a
     * procedure used twice is two nodes.
     */
    record ItemOutline(int item, List<String> testData, List<ProcedureNode> procedures) {

        public ItemOutline {
            testData = List.copyOf(testData);
            procedures = List.copyOf(procedures);
        }

        public ItemOutline withProcedure(int index, ProcedureNode procedure) {
            var updated = new ArrayList<>(procedures);
            updated.set(index, procedure);
            return new ItemOutline(item, testData, updated);
        }
    }

    /**
     * A procedure of the current item's decomposition at its {@code depth} below the root; {@code durationMillis} is the wall time from
     * its start to its end, set once it has ended.
     */
    record ProcedureNode(UUID id, String description, @Nullable String expectedResults, boolean atomic, boolean optional,
                                int depth, Status status, @Nullable Long durationMillis) {

        public static ProcedureNode pending(UUID id, String description, @Nullable String expectedResults, boolean atomic, boolean optional,
                                            int depth) {
            return new ProcedureNode(id, description, expectedResults, atomic, optional, depth, Status.PENDING, null);
        }

        public ProcedureNode withTexts(String newDescription, @Nullable String newExpectedResults) {
            return new ProcedureNode(id, newDescription, newExpectedResults, atomic, optional, depth, status, durationMillis);
        }

        public ProcedureNode withStatus(Status newStatus, @Nullable Long newDurationMillis) {
            return new ProcedureNode(id, description, expectedResults, atomic, optional, depth, newStatus, newDurationMillis);
        }

        public enum Status {
            PENDING, RUNNING, COMPLETED, SKIPPED, FAILED, ABANDONED;

            public static Status of(ProcedureOutcome outcome) {
                return switch (outcome) {
                    case COMPLETED -> COMPLETED;
                    case SKIPPED -> SKIPPED;
                    case FAILED -> FAILED;
                    case ABANDONED -> ABANDONED;
                };
            }
        }
    }

    /** How a procedure node of a run ended: {@code FAILED} terminated the run, {@code ABANDONED} gave way to a rerun of its test step. */
    enum ProcedureOutcome { COMPLETED, SKIPPED, FAILED, ABANDONED }

    enum RunStatus { IDLE, RUNNING, PASSED, FAILED, ERROR, ABORTED }

    /** A precondition or test step of the run; {@code resolution} is the redacted step resolution once the item has been resolved. */
    record TimelineItem(Kind kind, String description, Status status, @Nullable String errorMessage, @Nullable JsonNode resolution) {

        public TimelineItem(Kind kind, String description, Status status, @Nullable String errorMessage) {
            this(kind, description, status, errorMessage, null);
        }

        public TimelineItem withResolution(JsonNode newResolution) {
            return new TimelineItem(kind, description, status, errorMessage, newResolution);
        }

        public enum Kind { PRECONDITION, STEP }

        public enum Status { PENDING, RUNNING, PASSED, FAILED, ERROR }
    }

    /**
     * The open prompt as the browser receives it: {@code payload} is the redacted {@link PromptPayload} of {@code type}, and {@code
     * remainingMillis} and {@code waitedMillis} the time to its deadline (a countdown's, the frozen time left of a paused one or, once
     * held or without one, the prompt upper bound's) and the time since it opened, both when it was sent; {@code countdownMillis} is
     * the whole countdown, or 0 without one.
     */
    record PromptView(UUID id, String type, JsonNode payload, long remainingMillis, long waitedMillis, boolean countdown,
                             long countdownMillis, boolean held, boolean paused, boolean hasDefault) {
    }
}
