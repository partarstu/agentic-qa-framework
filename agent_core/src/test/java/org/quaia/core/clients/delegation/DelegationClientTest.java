// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.delegation;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask;
import org.quaia.core.clients.delegation.DelegationClient.DelegationException;
import org.quaia.core.integration.A2aAgentDouble;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_REJECTED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.a2a.BoundedTaskExecutor.RESULT_ARTIFACT;
import static org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask.End.DEADLINE_PASSED;
import static org.quaia.core.integration.A2aAgentDouble.artifactUpdate;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.statusUpdate;

class DelegationClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "internal-key";
    private static final String CAPABILITY = "Provides the release notes of a version.";
    private static final String TASK_NAME = "Summarize the notes of release 1.2 of PROJ-1";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Map<String, Object> INPUT = Map.of("name", "Checkout", "preconditions", List.of("User exists"));
    private static final Map<String, Object> ANSWER = Map.of("items", List.of());

    private final A2aAgentDouble orchestrator = A2aAgentDouble.delegationEndpoint();

    @AfterEach
    void stopOrchestrator() {
        orchestrator.close();
    }

    @Test
    void delegate_shouldSendTheCapabilityInputAndTaskNameWithTheKey_andReturnEveryArtifactOfTheTask() throws IOException {
        orchestrator.answerWith(completedWith(artifactUpdate("agentUsage", Map.of("inputTokens", 3.0)),
                artifactUpdate(RESULT_ARTIFACT, ANSWER)));

        var artifacts = client().delegate(CAPABILITY, INPUT, TASK_NAME);

        assertThat(artifacts).extracting(Artifact::name).containsExactly("agentUsage", RESULT_ARTIFACT);
        assertThat(artifacts.getLast().parts()).singleElement().isInstanceOfSatisfying(DataPart.class,
                part -> assertThat(part.data()).isEqualTo(ANSWER));
        assertThat(orchestrator.headerValues("X-API-Key")).hasSizeGreaterThanOrEqualTo(2).containsOnly(KEY);
        var message = orchestrator.sentMessages().getFirst();
        assertThat(message.path("role").asText()).isEqualTo("ROLE_USER");
        assertThat(message.path("messageId").asText()).isNotBlank();
        var data = orchestrator.sentData().getFirst();
        assertThat(data.path("capability").asText()).isEqualTo(CAPABILITY);
        assertThat(data.path("timeoutSeconds").asDouble()).isEqualTo(30.0);
        assertThat(data.path("payload")).isEqualTo(JSON.readTree("{\"name\": \"Checkout\", \"preconditions\": [\"User exists\"]}"));
        assertThat(data.path("taskName").asText()).isEqualTo(TASK_NAME);
        assertThat(data.properties()).hasSize(4);
    }

    @Test
    void taskNameOf_shouldPutTheNameOnOneLine() {
        assertThat(DelegationClient.taskNameOf(" Summarize the notes of release\n'Pay\tnow'\u0007 of PROJ-1 "))
                .isEqualTo("Summarize the notes of release 'Pay now' of PROJ-1");
    }

    @Test
    void taskNameOf_shouldCutALongName_toTheLongestTaskNameEndingWithAnEllipsis() {
        var name = DelegationClient.taskNameOf("Summarize the notes of release '%s'".formatted("😀".repeat(200)));

        assertThat(name.codePointCount(0, name.length())).isEqualTo(DelegationRequest.MAX_TASK_NAME_LENGTH);
        assertThat(name).startsWith("Summarize the notes of release '😀").endsWith("😀…");
        assertThat(new DelegationRequest("capability", Map.of(), 1, name).taskName()).isEqualTo(name);
    }

    @Test
    void delegate_shouldSendEveryRequestAsANewMessage() {
        orchestrator.answerWith(completedWith(artifactUpdate(RESULT_ARTIFACT, ANSWER)));
        var client = client();

        client.delegate(CAPABILITY, INPUT, TASK_NAME);
        client.delegate(CAPABILITY, INPUT, TASK_NAME);

        var messageIds = orchestrator.sentMessages().stream().map(message -> message.path("messageId").asText()).toList();
        assertThat(messageIds).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    void delegate_shouldReturnTheArtifactsOfATaskAnsweredAsAWhole() {
        orchestrator.answerWith(List.of(A2aAgentDouble.task(TASK_STATE_COMPLETED, RESULT_ARTIFACT, ANSWER)));

        assertThat(client().delegate(CAPABILITY, INPUT, TASK_NAME)).extracting(Artifact::name).containsExactly(RESULT_ARTIFACT);
    }

    @Test
    void delegate_shouldReturnTheTaskOfAnOrchestratorThatDoesNotStream() {
        orchestrator.answerWithoutStreaming(A2aAgentDouble.task(TASK_STATE_COMPLETED, RESULT_ARTIFACT, ANSWER));

        assertThat(client().delegate(CAPABILITY, INPUT, TASK_NAME)).extracting(Artifact::name).containsExactly(RESULT_ARTIFACT);
    }

    @Test
    void delegate_shouldFailWithoutARequest_whenTheInternalServiceKeyIsMissing() {
        var client = new DelegationClient(config(orchestrator.interfaceUrl(), Optional.empty()), TIMEOUT);

        assertThatThrownBy(() -> client.delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessage("INTERNAL_SERVICE_API_KEY is not configured.");
        assertThat(orchestrator.requestCount()).isZero();
    }

    static Stream<Arguments> failedTasks() {
        return Stream.of(
                Arguments.of(statusUpdate(TASK_STATE_FAILED, "No agent fits"),
                        "The delegated task ended with TASK_STATE_FAILED: No agent fits"),
                Arguments.of(statusUpdate(TASK_STATE_REJECTED, null),
                        "The delegated task ended with TASK_STATE_REJECTED: no reason given"));
    }

    @ParameterizedTest
    @MethodSource("failedTasks")
    void delegate_shouldFailWithTheStateAndReason_whenTheDelegatedTaskDidNotComplete(StreamingEventKind finalStatus, String expected) {
        orchestrator.answerWith(List.of(statusUpdate(TASK_STATE_WORKING, null), finalStatus));

        assertThatThrownBy(() -> client().delegate(CAPABILITY, INPUT, TASK_NAME)).isInstanceOf(DelegationException.class)
                .hasMessage(expected);
    }

    @Test
    void delegate_shouldFail_whenTheStreamCarriesNoStatus() {
        orchestrator.answerWith(List.of());

        assertThatThrownBy(() -> client().delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessage("The delegated task ended with no status: no reason given");
    }

    @Test
    void delegate_shouldFailInTime_whenNoAnswerArrivesWithinTheTimeout() {
        orchestrator.answerWith(completedWith(artifactUpdate(RESULT_ARTIFACT, ANSWER)), Duration.ofSeconds(5));
        var client = clientWithin(Duration.ofMillis(200));
        var started = System.nanoTime();

        assertThatThrownBy(() -> client.delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessage("No answer arrived within 0 s.");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void delegate_shouldFail_whenTheDeadlinePassesWhileTheTaskIsFollowed() throws Exception {
        var a2aClient = mock(A2aAgentClient.class);
        var stream = mock(AgentStream.class);
        when(a2aClient.fetchCard(any(), any(), any())).thenReturn(mock(AgentCard.class));
        when(a2aClient.send(any(), any(), any())).thenReturn(stream);
        when(stream.follow(any(), any(), any())).thenReturn(new FollowedTask(DEADLINE_PASSED, null, null, List.of()));
        var client = new DelegationClient(config(orchestrator.interfaceUrl(), Optional.of(KEY)), TIMEOUT, a2aClient);

        assertThatThrownBy(() -> client.delegate(CAPABILITY, INPUT, TASK_NAME)).isInstanceOf(DelegationException.class)
                .hasMessage("No answer arrived within 30 s.");
    }

    @Test
    void delegate_shouldRoundTheTimeoutOfTheMessageHalfToEven() {
        orchestrator.answerWith(List.of(), Duration.ofSeconds(5));
        var client = clientWithin(Duration.ofMillis(500));

        assertThatThrownBy(() -> client.delegate(CAPABILITY, INPUT, TASK_NAME)).hasMessage("No answer arrived within 0 s.");
    }

    @Test
    void delegate_shouldFail_whenTheOrchestratorIsUnreachable() throws IOException {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var client = new DelegationClient(config("http://localhost:%d/a2a".formatted(closedPort), Optional.of(KEY)), TIMEOUT);

        assertThatThrownBy(() -> client.delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessageStartingWith("The delegation request failed: ");
    }

    @Test
    void delegate_shouldFail_whenTheOrchestratorRefusesTheKey() {
        orchestrator.failCardRequests(401);

        assertThatThrownBy(() -> client().delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessageStartingWith("The delegation request failed: ");
    }

    @Test
    void delegate_shouldFail_whenTheStreamBreaks() {
        orchestrator.breakMessageStreams();

        assertThatThrownBy(() -> client().delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessageStartingWith("The delegation request failed: ");
    }

    @Test
    void delegate_shouldFailWithoutAStatus_whenTheOrchestratorAnswersAServerErrorWithoutABody() {
        orchestrator.failMessages(500);

        assertThatThrownBy(() -> client().delegate(CAPABILITY, INPUT, TASK_NAME))
                .isInstanceOf(DelegationException.class)
                .hasMessage("The delegated task ended with no status: no reason given");
    }

    @Test
    void delegate_shouldStopWithACancellationAndKeepTheFlag_whenTheCallerIsInterrupted() throws InterruptedException {
        orchestrator.answerWith(completedWith(artifactUpdate(RESULT_ARTIFACT, ANSWER)), Duration.ofSeconds(5));
        var usedHttpClients = new CopyOnWriteArrayList<HttpClient>();
        var recordingA2aClient = new A2aAgentClient(_ -> {
            var httpClient = HttpClient.newBuilder().version(HTTP_1_1).build();
            usedHttpClients.add(httpClient);
            return httpClient;
        });
        var client = new DelegationClient(config(orchestrator.interfaceUrl(), Optional.of(KEY)), TIMEOUT, recordingA2aClient);
        var thrown = new AtomicReference<Throwable>();
        var keptFlag = new AtomicBoolean();

        var caller = Thread.ofVirtual().start(() -> {
            try {
                client.delegate(CAPABILITY, INPUT, TASK_NAME);
            } catch (RuntimeException e) {
                thrown.set(e);
                keptFlag.set(Thread.currentThread().isInterrupted());
            }
        });
        caller.interrupt();
        assertThat(caller.join(Duration.ofSeconds(4))).isTrue();

        assertThat(thrown.get()).isInstanceOf(CancellationException.class).hasCauseInstanceOf(InterruptedException.class);
        assertThat(keptFlag).isTrue();
        assertThat(usedHttpClients).isNotEmpty().allSatisfy(httpClient ->
                assertThat(httpClient.awaitTermination(Duration.ofSeconds(2))).as("HTTP client shut down").isTrue());
    }

    @Test
    void delegate_shouldPassAnErrorOfTheInputOnUnchanged() {
        orchestrator.answerWith(completedWith(artifactUpdate(RESULT_ARTIFACT, ANSWER)));
        var unreadable = new AbstractList<String>() {
            @Override
            public String get(int index) {
                throw new OutOfMemoryError("no memory left");
            }

            @Override
            public int size() {
                return 1;
            }
        };

        assertThatThrownBy(() -> client().delegate(CAPABILITY, Map.of("preconditions", unreadable), TASK_NAME))
                .isInstanceOf(OutOfMemoryError.class).hasMessage("no memory left");
    }

    private DelegationClient client() {
        return clientWithin(TIMEOUT);
    }

    private DelegationClient clientWithin(Duration timeout) {
        return new DelegationClient(config(orchestrator.interfaceUrl(), Optional.of(KEY)), timeout);
    }

    private static AgentConfig config(String delegationUrl, Optional<String> apiKey) {
        var config = mock(AgentConfig.class);
        when(config.getOrchestratorDelegationUrl()).thenReturn(delegationUrl);
        when(config.getInternalServiceApiKey()).thenReturn(apiKey);
        return config;
    }
}
