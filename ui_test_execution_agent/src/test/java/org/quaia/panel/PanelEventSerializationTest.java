// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.panel;

import org.junit.jupiter.api.Test;
import org.quaia.core.utils.JsonMappers;
import org.quaia.dto.panel.PanelEvent.ItemOutline;
import org.quaia.dto.panel.PanelEvent;
import org.quaia.dto.panel.PanelEvent.Displaced;
import org.quaia.dto.panel.PanelEvent.Displaced.Reason;
import org.quaia.dto.panel.PanelEvent.ItemFinished;
import org.quaia.dto.panel.PanelEvent.ItemOutlined;
import org.quaia.dto.panel.PanelEvent.ItemStarted;
import org.quaia.dto.panel.PanelEvent.LogLine;
import org.quaia.dto.panel.PanelEvent.ProcedureFinished;
import org.quaia.dto.panel.PanelEvent.ProcedureStarted;
import org.quaia.dto.panel.PanelEvent.PromptClosed;
import org.quaia.dto.panel.PanelEvent.PromptOpened;
import org.quaia.dto.panel.PanelEvent.Snapshot;
import org.quaia.dto.panel.PanelEvent.Status;
import org.quaia.dto.panel.PanelEvent.StepResolved;
import org.quaia.dto.panel.PanelEvent.TaskFinished;
import org.quaia.dto.panel.PanelEvent.TaskStarted;
import org.quaia.dto.panel.PanelEvent.PanelState;
import org.quaia.dto.panel.PanelEvent.ProcedureNode;
import org.quaia.dto.panel.PanelEvent.ProcedureOutcome;
import org.quaia.dto.panel.PanelEvent.RunStatus;
import org.quaia.dto.panel.PanelEvent.TimelineItem;
import org.quaia.dto.panel.PanelEvent.PromptView;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/** Pins the event names and JSON shapes the frontend's reducer reads, so the two sides stay in step. */
class PanelEventSerializationTest {
    private static final TimelineItem ITEM = new TimelineItem(TimelineItem.Kind.STEP, "Click Save", TimelineItem.Status.FAILED, "gone");
    private static final UUID PROMPT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final ItemOutline OUTLINE = new ItemOutline(1, List.of("admin"), List.of(
            ProcedureNode.pending(PROMPT_ID, "Log in", null, false, false, 0).withStatus(ProcedureNode.Status.RUNNING, null),
            ProcedureNode.pending(UUID.fromString("00000000-0000-0000-0000-000000000002"), "Type the password", "The field is filled", true,
                    true, 1).withStatus(ProcedureNode.Status.COMPLETED, 1200L)));

    @Test
    void everyEvent_shouldHaveItsStreamName_andSerializeAsAPlainObjectWithoutATypeField() throws Exception {
        Map<PanelEvent, String> expected = Map.ofEntries(
                entry(new Snapshot(new PanelState(RunStatus.IDLE, null, List.of(), -1, null, null, List.of(), null, List.of(), null)), "snapshot"),
                entry(new TaskStarted("Checkout", List.of(ITEM)), "task-started"),
                entry(new ItemStarted(0, ITEM), "item-started"),
                entry(new ItemFinished(0, ITEM), "item-finished"),
                entry(new LogLine("a line"), "log-line"),
                entry(new Status("Waiting"), "status"),
                entry(new PromptOpened(new PromptView(PROMPT_ID, "message", JsonMappers.WITH_TIME.createObjectNode(), 5, 1, false, 0,
                        false, false, true)), "prompt-opened"),
                entry(new PromptClosed(PROMPT_ID), "prompt-closed"),
                entry(new TaskFinished(RunStatus.ABORTED, null), "task-finished"),
                entry(new Displaced(Reason.TAKEN_OVER, Instant.parse("2026-10-02T10:00:00Z"), "10.0.0.2", "Firefox"), "displaced"),
                entry(new ItemOutlined(OUTLINE), "item-outlined"),
                entry(new ProcedureStarted(PROMPT_ID, 0), "procedure-started"),
                entry(new ProcedureFinished(PROMPT_ID, ProcedureOutcome.ABANDONED, 0, 1200L), "procedure-finished"),
                entry(new StepResolved(0, ITEM), "step-resolved"));

        expected.forEach((event, name) -> assertThat(ExecutionStateBroadcaster.eventName(event)).isEqualTo(name));
        for (var event : expected.keySet()) {
            var json = JsonMappers.WITH_TIME.valueToTree(event);
            assertThat(json.has("type")).isFalse();
            assertThat(json.toString()).doesNotContain("@class");
        }
    }

    @Test
    void itemEvent_shouldCarryTheIndexAndTheWholeItem() throws Exception {
        assertThat(JsonMappers.WITH_TIME.writeValueAsString(new ItemFinished(2, ITEM)))
                .isEqualTo("{\"index\":2,\"item\":{\"kind\":\"STEP\","
                        + "\"description\":\"Click Save\",\"status\":\"FAILED\",\"errorMessage\":\"gone\",\"resolution\":null}}");
    }

    @Test
    void displaced_shouldUseTheKebabCaseReason_andAnIsoTimestamp() throws Exception {
        var displaced = new Displaced(Reason.OTHER_TAB, Instant.parse("2026-10-02T10:00:00Z"), "10.0.0.2", "Firefox");

        assertThat(JsonMappers.WITH_TIME.writeValueAsString(displaced))
                .isEqualTo("{\"reason\":\"other-tab\",\"at\":\"2026-10-02T10:00:00Z\",\"sourceIp\":\"10.0.0.2\",\"browser\":\"Firefox\"}");
    }

    @Test
    void snapshot_shouldNestTheWholeStateUnderState() throws Exception {
        var state = new PanelState(RunStatus.RUNNING, "Checkout", List.of(ITEM), 0, "busy", null, List.of("a line"), null, List.of(), null);

        assertThat(JsonMappers.WITH_TIME.writeValueAsString(new Snapshot(state))).isEqualTo("{\"state\":{\"runStatus\":\"RUNNING\","
                + "\"testCaseName\":\"Checkout\",\"items\":[{\"kind\":\"STEP\",\"description\":\"Click Save\",\"status\":\"FAILED\","
                + "\"errorMessage\":\"gone\",\"resolution\":null}],\"currentItem\":0,\"statusMessage\":\"busy\",\"resultMessage\":null,"
                + "\"logTail\":[\"a line\"],\"prompt\":null,\"activeProcedures\":[],\"outline\":null}}");
    }

    @Test
    void itemOutlined_shouldCarryTheItemItsTestDataAndItsProceduresInOrder() throws Exception {
        assertThat(JsonMappers.WITH_TIME.writeValueAsString(new ItemOutlined(OUTLINE))).isEqualTo("{\"outline\":{\"item\":1,"
                + "\"testData\":[\"admin\"],\"procedures\":[{\"id\":\"00000000-0000-0000-0000-000000000001\","
                + "\"description\":\"Log in\",\"expectedResults\":null,\"atomic\":false,\"optional\":false,\"depth\":0,"
                + "\"status\":\"RUNNING\",\"durationMillis\":null},{\"id\":\"00000000-0000-0000-0000-000000000002\","
                + "\"description\":\"Type the password\",\"expectedResults\":\"The field is filled\",\"atomic\":true,"
                + "\"optional\":true,\"depth\":1,\"status\":\"COMPLETED\",\"durationMillis\":1200}]}}");
    }

    @Test
    void procedureFinished_shouldCarryTheOutlineNode_andTheDuration() throws Exception {
        assertThat(JsonMappers.WITH_TIME.writeValueAsString(new ProcedureFinished(PROMPT_ID, ProcedureOutcome.SKIPPED, 3, 40L)))
                .isEqualTo("{\"procedureId\":\"00000000-0000-0000-0000-000000000001\",\"outcome\":\"SKIPPED\",\"node\":3,"
                        + "\"durationMillis\":40}");
    }
}
