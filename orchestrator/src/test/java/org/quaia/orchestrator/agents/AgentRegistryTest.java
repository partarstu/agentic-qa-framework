// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentExtension;
import org.a2aproject.sdk.spec.AgentInterface;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenContext;
import org.quaia.orchestrator.agents.AgentRegistry.BrokenReason;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.OFFLINE;
import static org.quaia.orchestrator.agents.AgentRegistry.BrokenReason.TASK_STUCK;
import static org.quaia.orchestrator.agents.TestAgentCards.card;
import static org.quaia.orchestrator.agents.TestAgentCards.cardBuilder;

class AgentRegistryTest {
    private static final String CAPACITY_URI = "urn:quaia:extensions:task-capacity:v1";
    private static final String URL_1 = "http://agent-1:8001";
    private static final String URL_2 = "http://agent-2:8002";
    private static final String URL_3 = "http://agent-3:8003";

    private final AgentRegistry registry = new AgentRegistry();

    @Test
    void registerOrRefresh_shouldRegisterTheCardAsAnAvailableAgent() {
        var card = card("Test Agent", URL_1);

        var agentId = registry.registerOrRefresh(URL_1, card);

        assertThat(registry.cardOf(agentId)).contains(card);
        assertThat(registry.nameOf(agentId)).isEqualTo("Test Agent");
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(registry.contains(agentId)).isTrue();
        assertThat(registry.discoveryUrlOf(agentId)).contains(URL_1);
    }

    @Test
    void registerOrRefresh_shouldKeepTheIdTasksAndBrokenStatus_whenTheDiscoveryUrlIsKnown() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.reserveTask(agentId, "task-1");
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");
        var refreshed = card("Renamed Agent", URL_1);

        var refreshedId = registry.registerOrRefresh(URL_1, refreshed);

        assertThat(refreshedId).isEqualTo(agentId);
        assertThat(registry.cardOf(agentId)).contains(refreshed);
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.runningTasksOf(agentId)).containsExactly("task-1");
        assertThat(registry.capacityOf(agentId)).isEqualTo(1);
        assertThat(registry.allCards()).hasSize(1);
    }

    @Test
    void registerOrRefresh_shouldRecomputeTheStatusFromTheNewCapacity_whenTheAgentIsNotBroken() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.reserveTask(agentId, "task-1");

        registry.registerOrRefresh(URL_1, card("Test Agent", URL_1));

        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
    }

    @Test
    void refreshCardUnlessBusy_shouldReplaceTheCardAndItsCapacity_whenTheIdleAgentsCardChanged() {
        var agentId = registry.registerOrRefresh(URL_1, card("UI agent (supervised)", URL_1));
        var changed = cardWithCapacity(2);

        assertThat(registry.refreshCardUnlessBusy(agentId, changed)).isTrue();

        assertThat(registry.cardOf(agentId)).contains(changed);
        assertThat(registry.capacityOf(agentId)).isEqualTo(2);
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
    }

    @Test
    void refreshCardUnlessBusy_shouldKeepTheCard_whenTheAgentRunsATask() {
        var original = card("UI agent (supervised)", URL_1);
        var agentId = registry.registerOrRefresh(URL_1, original);
        registry.reserveTask(agentId, "task-1");

        assertThat(registry.refreshCardUnlessBusy(agentId, card("UI agent (unattended)", URL_1))).isFalse();

        assertThat(registry.cardOf(agentId)).contains(original);
    }

    @Test
    void refreshCardUnlessBusy_shouldChangeNothing_whenTheCardIsTheSameOrTheAgentUnknown() {
        var original = card("UI agent", URL_1);
        var agentId = registry.registerOrRefresh(URL_1, original);

        assertThat(registry.refreshCardUnlessBusy(agentId, card("UI agent", URL_1))).isFalse();
        assertThat(registry.refreshCardUnlessBusy("unknown", card("UI agent", URL_1))).isFalse();
        assertThat(registry.allCards()).containsOnlyKeys(agentId);
    }

    @Test
    void registerOrRefresh_shouldGiveANewId_toAnotherDiscoveryUrl() {
        var first = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        var second = registry.registerOrRefresh(URL_2, card("Agent", URL_1));

        assertThat(second).isNotEqualTo(first);
        assertThat(registry.allCards()).containsOnlyKeys(first, second);
    }

    @Test
    void updateStatus_shouldSetTheGivenStatus() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));

        registry.updateStatus(agentId, BUSY);

        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
    }

    @Test
    void updateStatus_shouldKeepTheBrokenContext_untilTheAgentRecovers() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));

        registry.updateStatus(agentId, BROKEN, OFFLINE, null);
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(OFFLINE, null));

        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-123");
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(TASK_STUCK, "task-123"));

        registry.updateStatus(agentId, AVAILABLE);
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(null, null));
    }

    @Test
    void updateStatus_shouldSetBrokenWithoutAContext_whenNoReasonIsGiven() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));

        registry.updateStatus(agentId, BROKEN, null, "task-1");

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(null, null));
        assertThat(registry.stuckTaskIdsOf(agentId)).isEmpty();
    }

    @Test
    void updateStatus_shouldIgnoreAnUnknownAgent() {
        registry.updateStatus("unknown", AVAILABLE);

        assertThat(registry.isEmpty()).isTrue();
        assertThat(registry.statusOf("unknown")).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf("unknown")).isEqualTo(new BrokenContext(null, null));
    }

    @Test
    void markOfflineIfIdle_shouldMarkAnAvailableAgentWithoutATaskBrokenOffline() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));

        assertThat(registry.markOfflineIfIdle(agentId)).isTrue();

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(OFFLINE, null));
    }

    @Test
    void markOfflineIfIdle_shouldLeaveAnAvailableAgentThatRunsATask_belowItsCapacity() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.reserveTask(agentId, "task-1");

        assertThat(registry.markOfflineIfIdle(agentId)).isFalse();

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
    }

    @Test
    void markOfflineIfIdle_shouldLeaveAnAgentThatIsNotAvailable_andAnUnknownOne() {
        var busy = registry.registerOrRefresh(URL_1, card("Busy Agent", URL_1));
        registry.updateStatus(busy, BUSY);
        var stuck = registry.registerOrRefresh(URL_2, card("Stuck Agent", URL_2));
        registry.updateStatus(stuck, BROKEN, TASK_STUCK, "task-9");

        assertThat(registry.markOfflineIfIdle(busy)).isFalse();
        assertThat(registry.markOfflineIfIdle(stuck)).isFalse();
        assertThat(registry.markOfflineIfIdle("unknown")).isFalse();

        assertThat(registry.statusOf(busy)).isEqualTo(BUSY);
        assertThat(registry.brokenContextOf(stuck)).isEqualTo(new BrokenContext(TASK_STUCK, "task-9"));
        assertThat(registry.contains("unknown")).isFalse();
    }

    @Test
    void everyStuckTask_shouldBeKeptOnce_untilTheAgentRecovers() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-2");
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");

        assertThat(registry.stuckTaskIdsOf(agentId)).containsExactly("task-1", "task-2");
        assertThat(registry.brokenContextOf(agentId)).isEqualTo(new BrokenContext(TASK_STUCK, "task-2"));

        registry.updateStatus(agentId, AVAILABLE);

        assertThat(registry.stuckTaskIdsOf(agentId)).isEmpty();
    }

    @Test
    void remove_shouldDropEveryTraceOfTheAgent() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        registry.reserveTask(agentId, "task-1");

        registry.remove(agentId);

        assertThat(registry.cardOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.contains(agentId)).isFalse();
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.discoveryUrlOf(agentId)).isEmpty();
        assertThat(registry.capacityOf(agentId)).isEqualTo(1);
    }

    @Test
    void removeUnlessBusy_shouldKeepAnAgentWithARunningTask_belowItsCapacity() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(4));
        registry.reserveTask(agentId, "task-1");

        assertThat(registry.removeUnlessBusy(agentId)).isFalse();
        assertThat(registry.contains(agentId)).isTrue();
    }

    @Test
    void removeUnlessBusy_shouldRemoveAnIdleAgent_andRefuseAnUnknownOne() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));

        assertThat(registry.removeUnlessBusy(agentId)).isTrue();
        assertThat(registry.contains(agentId)).isFalse();
        assertThat(registry.removeUnlessBusy(agentId)).isFalse();
    }

    @Test
    void lookups_shouldAnswerInTheOrderOfRegistration() {
        var first = registry.registerOrRefresh(URL_1, card("First", URL_1));
        var second = registry.registerOrRefresh(URL_2, card("Second", URL_2));
        var third = registry.registerOrRefresh(URL_3, card("Third", URL_3));
        registry.updateStatus(first, BROKEN, OFFLINE, null);
        registry.reserveTask(third, "task-1");

        assertThat(registry.allCards().keySet()).containsExactly(first, second, third);
        assertThat(registry.validAgents()).containsExactly(second, third);
        assertThat(registry.availableAgents()).containsExactly(second);
        assertThat(registry.isEmpty()).isFalse();
        assertThat(registry.nameOf("unknown")).isEqualTo("Unknown");
        assertThat(registry.cardOf("unknown")).isEmpty();
    }

    @Test
    void isEmpty_shouldBeTrue_untilAnAgentIsRegistered() {
        assertThat(registry.isEmpty()).isTrue();

        registry.registerOrRefresh(URL_1, card("Agent", URL_1));

        assertThat(registry.isEmpty()).isFalse();
    }

    @Test
    void agentIdByUrl_shouldFindTheAgentByItsFirstInterfaceUrl() {
        var agentId = registry.registerOrRefresh("http://discovered:8001", card("Agent", "http://localhost:8000"));

        assertThat(registry.agentIdByUrl("http://localhost:8000")).contains(agentId);
        assertThat(registry.agentIdByUrl("http://discovered:8001")).isEmpty();
        assertThat(registry.agentIdByUrl("http://unknown:9999")).isEmpty();
    }

    @Test
    void brokenAgents_shouldGiveEveryBrokenAgentWithItsContext() {
        var first = registry.registerOrRefresh(URL_1, card("First", URL_1));
        var second = registry.registerOrRefresh(URL_2, card("Second", URL_2));
        var third = registry.registerOrRefresh(URL_3, card("Third", URL_3));
        registry.updateStatus(first, BROKEN, OFFLINE, null);
        registry.updateStatus(second, BROKEN, TASK_STUCK, "task-456");

        var broken = registry.brokenAgents();

        assertThat(broken).containsExactly(Map.entry(first, new BrokenContext(OFFLINE, null)),
                Map.entry(second, new BrokenContext(TASK_STUCK, "task-456")));
        assertThat(broken).doesNotContainKey(third);
    }

    @Test
    void mapLookups_shouldBeUnmodifiable_soNoCallerChangesTheRegistryThroughThem() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        registry.updateStatus(agentId, BROKEN, OFFLINE, null);

        assertThatThrownBy(() -> registry.allCards().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> registry.brokenAgents().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(registry.allCards()).containsOnlyKeys(agentId);
    }

    @Test
    void reserveTask_shouldMakeTheAgentBusy_onlyWhenItsRunningTasksReachTheCapacity() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));

        assertThat(registry.reserveTask(agentId, "task-1")).isPresent();
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(registry.reserveTask(agentId, "task-2")).isPresent();
        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
        assertThat(registry.reserveTask(agentId, "task-3")).isEmpty();
        assertThat(registry.runningTasksOf(agentId)).containsExactly("task-1", "task-2");
        assertThat(registry.capacityOf(agentId)).isEqualTo(2);
    }

    @Test
    void reserveTask_shouldRunOneTaskAtATime_withoutTheCapacityExtension() {
        var card = card("Agent", URL_1);
        var agentId = registry.registerOrRefresh(URL_1, card);

        assertThat(registry.reserveTask(agentId, "task-1")).contains(card);

        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
        assertThat(registry.reserveTask(agentId, "task-2")).isEmpty();
    }

    @Test
    void reserveTask_shouldRefuseAnUnknownOrBrokenAgent() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.updateStatus(agentId, BROKEN, OFFLINE, null);

        assertThat(registry.reserveTask(agentId, "task-1")).isEmpty();
        assertThat(registry.reserveTask("unknown", "task-1")).isEmpty();
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
    }

    @Test
    void releaseTask_shouldFreeTheSlotOfTheTask() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.reserveTask(agentId, "task-1");
        registry.reserveTask(agentId, "task-2");

        registry.releaseTask(agentId, "task-1");

        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        assertThat(registry.runningTasksOf(agentId)).containsExactly("task-2");
    }

    @Test
    void releaseTask_shouldKeepABrokenAgentBroken() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        registry.reserveTask(agentId, "task-1");
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");

        registry.releaseTask(agentId, "task-1");

        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(registry.reserveTask(agentId, "task-2")).isEmpty();
    }

    @Test
    void releaseTask_shouldIgnoreAnUnknownAgentOrTask() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        registry.reserveTask(agentId, "task-1");

        registry.releaseTask(agentId, "other-task");
        registry.releaseTask("unknown", "task-1");

        assertThat(registry.runningTasksOf(agentId)).containsExactly("task-1");
        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
    }

    @Test
    void recoveredAgent_shouldKeepTheSlotsOfItsOtherRunningTasks() {
        var agentId = registry.registerOrRefresh(URL_1, cardWithCapacity(2));
        registry.reserveTask(agentId, "task-1");
        registry.reserveTask(agentId, "task-2");
        registry.updateStatus(agentId, BROKEN, TASK_STUCK, "task-1");
        registry.releaseTask(agentId, "task-1");

        registry.updateStatus(agentId, AVAILABLE);

        assertThat(registry.runningTasksOf(agentId)).containsExactly("task-2");
        assertThat(registry.statusOf(agentId)).isEqualTo(AVAILABLE);
        registry.reserveTask(agentId, "task-3");
        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
    }

    @Test
    void recoveredAgent_shouldBeBusy_whenItsRemainingTasksFillItsCapacity() {
        var agentId = registry.registerOrRefresh(URL_1, card("Agent", URL_1));
        registry.reserveTask(agentId, "task-1");
        registry.updateStatus(agentId, BROKEN, OFFLINE, null);

        registry.updateStatus(agentId, AVAILABLE);

        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
    }

    @ParameterizedTest
    @MethodSource("validCapacities")
    void taskCapacity_shouldReadTheWholeNumberTheExtensionDeclares(Object declared, int expected) {
        assertThat(AgentRegistry.capacityOf(cardWithCapacity(declared))).isEqualTo(expected);
    }

    static Stream<Object[]> validCapacities() {
        return Stream.of(new Object[]{4, 4}, new Object[]{4.0, 4}, new Object[]{4L, 4}, new Object[]{1, 1}, new Object[]{32, 32});
    }

    @Test
    void taskCapacity_shouldBeOne_withoutTheExtension() {
        assertThat(AgentRegistry.capacityOf(card("Agent", URL_1))).isEqualTo(1);
        var otherExtension = AgentExtension.builder().uri("urn:other").params(Map.of("capacity", 4)).required(false).build();
        assertThat(AgentRegistry.capacityOf(cardWithExtensions(List.of(otherExtension)))).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("invalidCapacities")
    void taskCapacity_shouldBeOne_andLogged_whenTheDeclaredCapacityIsInvalid(@Nullable Object declared) {
        var messages = loggedMessagesOf(AgentRegistry.class, () -> assertThat(AgentRegistry.capacityOf(cardWithCapacity(declared)))
                .isEqualTo(1));

        assertThat(messages).containsExactly("Agent 'Release Notes Agent' declares an invalid task capacity; it runs one task at a time.");
    }

    static Stream<Object> invalidCapacities() {
        return Stream.of(0, 2.5, 33, "4", true, -1, Double.NaN, null);
    }

    @Test
    void taskCapacity_shouldTakeAValidDeclaration_thatFollowsAnInvalidOne() {
        var invalid = capacityExtension(0);
        var valid = capacityExtension(3);

        assertThat(AgentRegistry.capacityOf(cardWithExtensions(List.of(invalid, valid)))).isEqualTo(3);
    }

    @ParameterizedTest
    @CsvSource({
            "http://agent-host:8001, agent-host",
            "http://Agent-Host:8001/a2a, agent-host",
            "http://execution_agent:8001, execution_agent",
            "http://user:pw@host.example:9/x, host.example",
            "http://[::1]:8000/, ::1",
            "http://[FE80::1], fe80::1",
            "localhost:8001, unknown",
            "agent-host, unknown",
            "http://:8001, unknown",
            "https://host.example?x=1, host.example",
            "//host.example/path, host.example"})
    void hostOf_shouldBeTheHostNameOfTheFirstInterface(String url, String expectedHost) {
        assertThat(AgentRegistry.hostOf(card("Agent", url))).isEqualTo(expectedHost);
    }

    @Test
    void hostOf_shouldBeUnknown_withoutACardOrAnInterface() {
        assertThat(AgentRegistry.hostOf(null)).isEqualTo("unknown");
        assertThat(AgentRegistry.hostOf(cardBuilder("Agent", List.of(), List.of()).build())).isEqualTo("unknown");
    }

    private static AgentCard cardWithCapacity(@Nullable Object capacity) {
        return cardWithExtensions(List.of(capacityExtension(capacity)));
    }

    private static AgentExtension capacityExtension(@Nullable Object capacity) {
        var params = new HashMap<String, Object>();
        params.put("capacity", capacity);
        return AgentExtension.builder().uri(CAPACITY_URI).params(params).required(false).build();
    }

    private static AgentCard cardWithExtensions(List<AgentExtension> extensions) {
        return cardBuilder("Release Notes Agent", extensions, List.of(new AgentInterface("JSONRPC", "http://localhost:8007"))).build();
    }
}
