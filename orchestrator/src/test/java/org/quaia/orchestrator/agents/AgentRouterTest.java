// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.agents;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;
import org.quaia.orchestrator.agents.AgentRegistry.AgentStatus;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.AgentSelected;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.NoSuitableAgent;
import org.quaia.orchestrator.agents.RoutingAgent.RoutingDecision.SuitableAgentBusy;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.NOT_FOUND;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.quaia.core.integration.FakeChatModel.ScriptedToolCall.toolCall;
import static org.quaia.core.utils.CommonUtils.sleepOrCancel;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.AVAILABLE;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BROKEN;
import static org.quaia.orchestrator.agents.AgentRegistry.AgentStatus.BUSY;
import static org.quaia.orchestrator.agents.OrchestratorModels.MULTI_ROUTING_OPERATION;
import static org.quaia.orchestrator.agents.OrchestratorModels.ROUTING_OPERATION;

class AgentRouterTest {
    private static final String TASK = "some task";
    private static final String TASK_ID = "task-1";

    private final ScriptedOrchestratorModels scripted = new ScriptedOrchestratorModels();
    private final AgentRegistry registry = new AgentRegistry();
    private final ErrorHistory errorHistory = mock(ErrorHistory.class);
    private final List<ErrorRecord> recordedErrors = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    private final List<Duration> sleeps = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private Runnable whileSleeping = () -> {
    };
    private AgentRouter router;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> recordedErrors.add(invocation.getArgument(0))).when(errorHistory).add(any());
        router = new AgentRouter(registry, scripted.models(), new ErrorRecorder(errorHistory), now::get, (duration, _) -> {
            sleeps.add(duration);
            now.updateAndGet(time -> time.plus(duration));
            whileSleeping.run();
        });
        logged.start();
        logger().addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        logger().detachAppender(logged);
        MDC.clear();
    }

    @Test
    void describeAgents_shouldListEveryAgentWithItsSkillsAndAvailability() {
        var reviewerId = registry.registerOrRefresh("http://reviewer:8001", card("Reviewer", "Reviews user stories",
                List.of(skill("Jira Requirements Review", "Reviews user stories against requirements"), skill("Merge", "Merges reviews"))));
        var workerId = registry.registerOrRefresh("http://worker:8002", card("Worker", "Executes tests", List.of()));
        registry.updateStatus(workerId, BUSY);

        assertThat(router.describeAgents()).isEqualTo("""
                - ID: %s, Name: Reviewer, Description: Reviews user stories, Skills: Jira Requirements Review: Reviews user stories \
                against requirements; Merge: Merges reviews, Availability: available
                - ID: %s, Name: Worker, Description: Executes tests, Skills: none declared, Availability: not available (BUSY)
                """.formatted(reviewerId, workerId));
    }

    @Test
    void describeAgents_shouldDescribeEmptyCardFieldsByPlaceholders() {
        var agentId = registry.registerOrRefresh("http://agent:8001", card("", "", List.of(skill("", ""))));
        registry.updateStatus(agentId, BROKEN);

        assertThat(router.describeAgents()).isEqualTo(
                "- ID: %s, Name: , Description: none, Skills: unnamed skill: no description, Availability: not available (BROKEN)\n"
                        .formatted(agentId));
    }

    @Test
    void describeAgents_shouldBeEmpty_whenNoAgentIsRegistered() {
        assertThat(router.describeAgents()).isEmpty();
    }

    @Test
    void route_shouldSendTheTaskAndTheDescribedRegistryToTheRoutingModel() {
        var agentId = registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));

        router.route(TASK, router.describeAgents(), TASK_ID);

        assertThat(userTextOf(scripted, ROUTING_OPERATION)).isEqualTo("""
                Target task description: "some task".

                The list of all registered with you agents:
                %s""".formatted(router.describeAgents()));
    }

    @Test
    void route_shouldReturnTheDecisionTheModelChose() {
        var agentId = registerAgent("Executor");
        var agentsInfo = router.describeAgents();
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));
        scripted.answerNext(ROUTING_OPERATION, noneSuitable("None."));

        assertThat(router.route(TASK, agentsInfo, TASK_ID)).isEqualTo(new AgentSelected(agentId, "Fits."));
        assertThat(router.route(TASK, agentsInfo, TASK_ID)).isEqualTo(new SuitableAgentBusy("Busy."));
        assertThat(router.route(TASK, agentsInfo, TASK_ID)).isEqualTo(new NoSuitableAgent("None."));
    }

    @Test
    void route_shouldDecideNoSuitableAgentWithoutAModelCall_whenNoAgentIsRegistered() {
        var decision = router.route(TASK, router.describeAgents(), TASK_ID);

        assertThat(decision).isEqualTo(new NoSuitableAgent("No agents are registered with the orchestrator."));
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).isEmpty();
    }

    @Test
    void route_shouldLogTheDecisionWithTheTaskId() {
        var agentId = registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));

        router.route(TASK, router.describeAgents(), TASK_ID);

        assertThat(loggedEvent("Routing decision")).satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("""
                    Routing decision for task 'some task': outcome=AgentSelected, selected_agent_name=Executor, selected_agent_id=%s, \
                    justification: Fits.""".formatted(agentId));
            assertThat(event.getMDCPropertyMap()).containsEntry("taskId", TASK_ID).doesNotContainKey("agentId");
        });
    }

    @Test
    void route_shouldLogAnUnknownAgent_whenNoAgentIsSelected() {
        registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        router.route(TASK, router.describeAgents(), TASK_ID);

        assertThat(loggedEvent("Routing decision").getFormattedMessage()).isEqualTo("""
                Routing decision for task 'some task': outcome=SuitableAgentBusy, selected_agent_name=Unknown, selected_agent_id=null, \
                justification: Busy.""");
    }

    @Test
    void route_shouldKeepTheCallersLogContext() {
        var agentId = registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));
        MDC.put("taskId", "caller-task");
        MDC.put("agentName", "Orchestrator");

        router.route(TASK, router.describeAgents(), TASK_ID);

        assertThat(MDC.getCopyOfContextMap()).containsExactlyInAnyOrderEntriesOf(Map.of("taskId", "caller-task", "agentName",
                "Orchestrator"));
    }

    @Test
    void reserveWaiting_shouldFailWith404_whenNoAgentIsRegistered() {
        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(NOT_FOUND))
                .hasMessage("Orchestrator has currently no registered agents.");
        assertThat(recordedErrors).extracting(ErrorRecord::message, ErrorRecord::taskId)
                .containsExactly(tuple("Orchestrator has currently no registered agents.", TASK_ID));
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).isEmpty();
    }

    @Test
    void reserveWaiting_shouldReserveTheSelectedAvailableAgent() {
        var agentId = registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));

        var reservation = router.reserveWaiting(TASK, TASK_ID);

        assertThat(reservation.agentId()).isEqualTo(agentId);
        assertThat(reservation.card()).isEqualTo(registry.cardOf(agentId).orElseThrow());
        assertThat(registry.runningTasksOf(agentId)).containsExactly(TASK_ID);
        assertThat(sleeps).isEmpty();
        assertThat(loggedEvent("Reserved agent")).satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("Reserved agent 'Executor' (ID: %s) on host 'executor' for task 'some task'"
                    .formatted(agentId));
            assertThat(event.getMDCPropertyMap()).containsEntry("taskId", TASK_ID).containsEntry("agentId", agentId);
        });
    }

    @Test
    void reserveWaiting_shouldFailFastWith404AndRecordTheErrorTwice_whenNoAgentCanExecuteTheTask() {
        registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, noneSuitable("Nothing fits."));
        var message = "No registered agent can execute task 'some task'. Routing justification: Nothing fits.";

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(NOT_FOUND))
                .hasMessage(message);
        assertThat(recordedErrors).extracting(ErrorRecord::message, ErrorRecord::taskId)
                .containsExactly(tuple(message, TASK_ID), tuple(message, TASK_ID));
        assertThat(sleeps).isEmpty();
    }

    @Test
    void reserveWaiting_shouldTimeOutWith503NamingTheLastJustification_whenTheSuitableAgentStaysBusy() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, busy("The executor is busy."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class,
                        failure -> assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE))
                .hasMessage("""
                        Timeout waiting for an available agent to handle task 'some task'. A suitable agent exists but none of the \
                        suitable agents became available within 500.0 seconds. Last routing justification: The executor is busy.""");
        assertThat(sleeps).hasSize(50).containsOnly(Duration.ofSeconds(10));
        assertThat(recordedErrors).hasSize(1);
    }

    @Test
    void reserveWaiting_shouldWaitAsLongAsTheGivenTime_whenItIsLongerThanTheDefault() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID, Duration.ofMillis(1_000_500)))
                .hasMessageContaining("within 1000.5 seconds");
        assertThat(sleeps).hasSize(101);
    }

    @Test
    void reserveWaiting_shouldNotRouteAtAll_whenTheGivenTimeIsUsedUp() {
        registerAgent("Executor");

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID, Duration.ZERO))
                .hasMessage("""
                        Timeout waiting for an available agent to handle task 'some task'. A suitable agent exists but none of the \
                        suitable agents became available within 0.0 seconds. Last routing justification: no routing decision was made""");
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).isEmpty();
    }

    @Test
    void reserveWaiting_shouldWaitAsForABusyAgent_whenTheSelectedAgentIsNotAvailable() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Fits."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID)).hasMessageContaining("A suitable agent exists");
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(loggedEvent("Routing selected")).satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getFormattedMessage()).isEqualTo("Routing selected agent 'Executor' (ID: %s) for task 'some task', which is "
                    .formatted(agentId) + "busy; waiting for a free slot");
            assertThat(event.getMDCPropertyMap()).containsEntry("taskId", TASK_ID);
        });
    }

    @Test
    void reserveWaiting_shouldWarnAndWait_whenTheSelectedAgentIdIsUnknown() {
        registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent("unknown-agent", "Fits."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID)).hasMessageContaining("A suitable agent exists");
        assertThat(loggedEvent("Routing selected")).satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                    .isEqualTo("Routing selected invalid or unavailable agent ID 'unknown-agent' for task 'some task': Fits.");
        });
    }

    @Test
    void reserveWaiting_shouldWaitAsForABusyAgent_whenTheSelectedIdIsNotRegistered() {
        registerAgent("Executor");
        scripted.answerNext(ROUTING_OPERATION, selectAgent("invented-id", "Fits."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID)).hasMessageContaining("A suitable agent exists");
        assertThat(loggedEvent("Routing selected").getFormattedMessage()).contains("'invented-id'");
    }

    @Test
    void reserveWaiting_shouldAskTheModelOnce_whileTheRegistryIsUnchanged() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID)).isInstanceOf(HttpFailure.class);
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).hasSize(1);
    }

    @Test
    void reserveWaiting_shouldAskTheModelAgain_whenTheRegistryChanged() {
        var busyId = registerAgent("Executor");
        registry.updateStatus(busyId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));
        whileSleeping = () -> {
            if (registry.allCards().size() == 1) {
                registerAgent("Second Executor");
            }
        };
        var secondDecision = new AtomicReference<String>();
        scripted.answerNext(ROUTING_OPERATION, (_, _, _) -> {
            secondDecision.set(registry.agentIdByUrl("http://second-executor:8001").orElseThrow());
            return selectAgent(secondDecision.get(), "The new one fits.");
        });

        var reservation = router.reserveWaiting(TASK, TASK_ID);

        assertThat(reservation.agentId()).isEqualTo(secondDecision.get());
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).hasSize(2);
        assertThat(sleeps).hasSize(1);
    }

    @Test
    void reserveWaiting_shouldKeepWaitingForTheSelectedAgent_whenRoutingTurnsToNoSuitableAgentWhileItIsRegistered() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Suitable."));
        scripted.answerNext(ROUTING_OPERATION, noneSuitable("Suitable but busy."));
        whileSleeping = () -> registry.updateStatus(agentId, AVAILABLE);

        var reservation = router.reserveWaiting(TASK, TASK_ID);

        assertThat(reservation.agentId()).isEqualTo(agentId);
        assertThat(recordedErrors).isEmpty();
        assertThat(loggedEvent("Routing found no suitable agent")).satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).isEqualTo("""
                    Routing found no suitable agent for task 'some task' after selecting agent ID '%s', which is still registered, so \
                    the task keeps waiting for it: Suitable but busy.""".formatted(agentId));
            assertThat(event.getMDCPropertyMap()).containsEntry("taskId", TASK_ID);
        });
    }

    @Test
    void reserveWaiting_shouldFailFast_whenRoutingTurnsToNoSuitableAgentAfterTheSelectedAgentLeftTheRegistry() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, selectAgent(agentId, "Suitable."));
        scripted.answerNext(ROUTING_OPERATION, noneSuitable("None suitable."));
        whileSleeping = () -> {
            registry.remove(agentId);
            registerAgent("Other");
        };

        assertThatThrownBy(() -> router.reserveWaiting(TASK, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(NOT_FOUND))
                .hasMessage("No registered agent can execute task 'some task'. Routing justification: None suitable.");
    }

    @Test
    void reserveWaiting_shouldBeCancelledKeepingTheInterrupt_whenTheWaitIsInterrupted() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BUSY);
        scripted.answerNext(ROUTING_OPERATION, busy("Busy."));
        var interruptedRouter = new AgentRouter(registry, scripted.models(), new ErrorRecorder(errorHistory), now::get,
                (duration, cancelledMessage) -> {
                    Thread.currentThread().interrupt();
                    sleepOrCancel(duration, cancelledMessage);
                });

        try {
            assertThatThrownBy(() -> interruptedRouter.reserveWaiting(TASK, TASK_ID))
                    .isInstanceOf(CancellationException.class)
                    .hasMessage("The wait for an agent to execute task 'some task' was cancelled.")
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(recordedErrors).isEmpty();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void selectAll_shouldReturnTheSelectedAgentsThatAreAvailable_inTheModelsOrder() {
        var firstId = registerAgent("First");
        var secondId = registerAgent("Second");
        scripted.answerNext(MULTI_ROUTING_OPERATION, selectAgents(List.of(secondId, firstId), "Both fit."));

        assertThat(router.selectAll("Execute tests having the following label: smoke")).containsExactly(secondId, firstId);
        assertThat(loggedMessages()).containsExactly(
                "Selected agent 'Second' with ID '%s' for task 'Execute tests having the following label: smoke'.".formatted(secondId),
                "Selected agent 'First' with ID '%s' for task 'Execute tests having the following label: smoke'.".formatted(firstId));
    }

    @Test
    void selectAll_shouldSendTheTaskAndTheDescribedRegistryToTheSelectionModel() {
        var agentId = registerAgent("Executor");
        scripted.answerNext(MULTI_ROUTING_OPERATION, selectAgents(List.of(agentId), ""));

        router.selectAll(TASK);

        assertThat(userTextOf(scripted, MULTI_ROUTING_OPERATION)).isEqualTo("""
                Target task description: "some task".

                The list of all registered with you agents:
                %s""".formatted(router.describeAgents()));
    }

    @Test
    void selectAll_shouldKeepOnlyAvailableAgentsAndWarn_whenTheSelectionIsPartial() {
        var availableId = registerAgent("Available");
        var busyId = registerAgent("Busy");
        registry.updateStatus(busyId, BUSY);
        scripted.answerNext(MULTI_ROUTING_OPERATION, selectAgents(List.of(availableId, busyId), "Both could, one is busy."));

        assertThat(router.selectAll(TASK)).containsExactly(availableId);
        assertThat(loggedEvent("Routing decision")).satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                    .isEqualTo("Routing decision for task 'some task': selected 1 of 2 agent(s); justification: Both could, one is busy.");
        });
    }

    @Test
    void selectAll_shouldWarnWithTheJustification_whenNothingIsSelected() {
        registerAgent("Supervised");
        scripted.answerNext(MULTI_ROUTING_OPERATION, toolCall("endExecutionAndGetFinalResult", Map.of("result",
                Map.of("ids", List.of()))));

        assertThat(router.selectAll(TASK)).isEmpty();
        assertThat(loggedMessages()).containsExactly("Routing decision for task 'some task': selected 0 of 0 agent(s); justification: ");
    }

    @Test
    void selectAll_shouldSelectNothingWithoutAModelCall_whenNoAgentIsRegistered() {
        assertThat(router.selectAll(TASK)).isEmpty();
        assertThat(scripted.requestsOf(MULTI_ROUTING_OPERATION)).isEmpty();
    }

    @Test
    void reservePinned_shouldReserveASlotOfTheGivenAgent_withoutAModelCall() {
        var agentId = registerAgent("Executor");

        var reservation = router.reservePinned(agentId, TASK_ID);

        assertThat(reservation.agentId()).isEqualTo(agentId);
        assertThat(reservation.card()).isEqualTo(registry.cardOf(agentId).orElseThrow());
        assertThat(registry.runningTasksOf(agentId)).containsExactly(TASK_ID);
        assertThat(scripted.requestsOf(ROUTING_OPERATION)).isEmpty();
    }

    @Test
    void reservePinned_shouldRefuseWith404_whenTheAgentIsUnknown() {
        assertThatThrownBy(() -> router.reservePinned("unknown-agent", TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(NOT_FOUND))
                .hasMessage("Execution agent was not found.");
        assertThat(recordedErrors).isEmpty();
    }

    @Test
    void reservePinned_shouldRefuseWith503WithoutReserving_whenTheAgentIsBroken() {
        var agentId = registerAgent("Executor");
        registry.updateStatus(agentId, BROKEN);

        assertThatThrownBy(() -> router.reservePinned(agentId, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE))
                .hasMessage("Execution agent is unavailable.");
        assertThat(registry.runningTasksOf(agentId)).isEmpty();
        assertThat(registry.statusOf(agentId)).isEqualTo(BROKEN);
        assertThat(recordedErrors).isEmpty();
    }

    @Test
    void reservePinned_shouldRefuseWith409_whenTheAgentHasNoFreeSlot() {
        var agentId = registerAgent("Executor");
        registry.reserveTask(agentId, "running-task");

        assertThatThrownBy(() -> router.reservePinned(agentId, TASK_ID))
                .isInstanceOfSatisfying(HttpFailure.class, failure -> assertThat(failure.status()).isEqualTo(CONFLICT))
                .hasMessage("Execution agent is busy.");
        assertThat(registry.runningTasksOf(agentId)).containsExactly("running-task");
        assertThat(registry.statusOf(agentId)).isEqualTo(BUSY);
        assertThat(recordedErrors).isEmpty();
    }

    static ScriptedToolCall selectAgent(String agentId, String justification) {
        return toolCall("selectAgent", Map.of("decision", Map.of("agentId", agentId, "justification", justification)));
    }

    static ScriptedToolCall busy(String justification) {
        return toolCall("reportSuitableAgentBusy", Map.of("decision", Map.of("justification", justification)));
    }

    static ScriptedToolCall noneSuitable(String justification) {
        return toolCall("reportNoSuitableAgent", Map.of("decision", Map.of("justification", justification)));
    }

    private static ScriptedToolCall selectAgents(List<String> ids, String justification) {
        return toolCall("endExecutionAndGetFinalResult", Map.of("result", Map.of("ids", ids, "justification", justification)));
    }

    static String userTextOf(ScriptedOrchestratorModels scripted, String operation) {
        var userMessage = (UserMessage) scripted.requestsOf(operation).getLast().messages().stream()
                .filter(UserMessage.class::isInstance)
                .findFirst()
                .orElseThrow();
        return ((TextContent) userMessage.contents().getFirst()).text();
    }

    private String registerAgent(String name) {
        var url = "http://%s:8001".formatted(name.toLowerCase().replace(' ', '-'));
        return registry.registerOrRefresh(url, card(name, "Executes tests", List.of(skill("Test execution", "Runs test cases")), url));
    }

    private ILoggingEvent loggedEvent(String messageStart) {
        return logged.list.stream().filter(event -> event.getFormattedMessage().startsWith(messageStart)).findFirst().orElseThrow();
    }

    private List<String> loggedMessages() {
        return logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(AgentRouter.class);
    }

    private static AgentCard card(String name, String description, List<AgentSkill> skills) {
        return card(name, description, skills, "http://agent:8001");
    }

    private static AgentCard card(String name, String description, List<AgentSkill> skills, String url) {
        return AgentCard.builder()
                .name(name)
                .description(description)
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder().streaming(true).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(skills)
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url)))
                .build();
    }

    private static AgentSkill skill(String name, String description) {
        return AgentSkill.builder().id("skill-%s".formatted(name.hashCode())).name(name).description(description).tags(List.of()).build();
    }
}
