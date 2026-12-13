// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.matching.StringValuePattern;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.a2a.TaskTokenUsage;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder.responseDefinition;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static java.util.stream.Collectors.joining;
import static org.a2aproject.sdk.spec.A2AMethods.CANCEL_TASK_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.A2AMethods.SEND_STREAMING_MESSAGE_METHOD;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_CANCELED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.a2aproject.sdk.spec.TransportProtocol.JSONRPC;
import static org.quaia.core.a2a.AgentTaskExecutor.LOGS_ARTIFACT;
import static org.quaia.core.a2a.AgentTaskExecutor.RESULT_ARTIFACT;
import static org.quaia.core.a2a.TaskEvents.textFile;
import static org.quaia.core.logging.StructuredLogEncoder.TIMESTAMP;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.LEVEL;
import static org.quaia.core.logging.StructuredLogFieldsProvider.LOGGER;
import static org.quaia.core.logging.StructuredLogFieldsProvider.MESSAGE;

/**
 * An agent behind A2A below a path of its own or on a port of its own: it serves its card, answers every message with the scripted task
 * events (status, log, usage and result artifacts), streamed or as the final task, and every cancel with the task in the scripted state;
 * every request is recorded.
 */
public final class A2aAgentDouble extends WireMockDouble {
    public static final String DELEGATION_PATH = "/a2a";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_VERSION = "1.0.0";
    private static final String LOG_TIMESTAMP = "2026-01-01T00:00:00.000000+00:00";
    private static final String CARD_PATH = "/.well-known/agent-card.json";
    private static final String ROOT_PATH = "/";
    private static final String TASK_ID = "delegated-task-1";
    private static final String CONTEXT_ID = "delegation-context-1";
    private static final String RESPONSE_ID = "1";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String EVENT_STREAM = "text/event-stream";
    private static final String JSON_RPC_METHOD = "$.method";
    private static final StringValuePattern MESSAGE_BODY =
            matchingJsonPath(JSON_RPC_METHOD, matching("%s|%s".formatted(SEND_MESSAGE_METHOD, SEND_STREAMING_MESSAGE_METHOD)));
    private static final StringValuePattern CANCEL_BODY = matchingJsonPath(JSON_RPC_METHOD, equalTo(CANCEL_TASK_METHOD));

    private final MessageAnswers messageAnswers;
    private final String path;
    private final String name;
    private final String description;
    private final String version;
    private final List<AgentSkill> skills;

    /** An agent at the root of its server with a streaming card named "Test Agent". */
    public A2aAgentDouble() {
        this(new MessageAnswers(), "", new CardInfo("Test Agent", "An agent of the tests", DEFAULT_VERSION, List.of()));
    }

    private A2aAgentDouble(MessageAnswers messageAnswers, String path, CardInfo cardInfo) {
        super(messageAnswers);
        this.messageAnswers = messageAnswers;
        this.path = path;
        this.name = cardInfo.name();
        this.description = cardInfo.description();
        this.version = cardInfo.version();
        this.skills = List.copyOf(cardInfo.skills());
        serveDefaults();
    }

    private A2aAgentDouble(MessageAnswers messageAnswers, int port, CardInfo cardInfo) {
        super(port, messageAnswers);
        this.messageAnswers = messageAnswers;
        this.path = "";
        this.name = cardInfo.name();
        this.description = cardInfo.description();
        this.version = cardInfo.version();
        this.skills = List.copyOf(cardInfo.skills());
        serveDefaults();
    }

    private A2aAgentDouble(MessageAnswers messageAnswers, WireMockConfiguration configuration, CardInfo cardInfo) {
        super(configuration, messageAnswers);
        this.messageAnswers = messageAnswers;
        this.path = "";
        this.name = cardInfo.name();
        this.description = cardInfo.description();
        this.version = cardInfo.version();
        this.skills = List.copyOf(cardInfo.skills());
        serveDefaults();
    }

    /** An agent that serves only TLS, with the identity of the PKCS#12 keystore, on a free port of {@code localhost}. */
    public static @NotNull A2aAgentDouble overTls(@NotNull Path keystore, @NotNull String password, @NotNull CardInfo cardInfo) {
        var configuration = wireMockConfig().httpDisabled(true).dynamicHttpsPort().keystorePath(keystore.toString())
                .keystorePassword(password).keyManagerPassword(password).keystoreType("PKCS12");
        return new A2aAgentDouble(new MessageAnswers(), configuration, cardInfo);
    }

    /** What the card of an agent says about it: its name, description, version and skills. */
    public record CardInfo(@NotNull String name, @NotNull String description, @NotNull String version, @NotNull List<AgentSkill> skills) {
    }

    /** The orchestrator's A2A delegation endpoint below {@value #DELEGATION_PATH} with the orchestrator's card. */
    public static @NotNull A2aAgentDouble delegationEndpoint() {
        var delegation = AgentSkill.builder().id("delegation").name("Delegation").description("Delegation").tags(List.of("qa")).build();
        return new A2aAgentDouble(new MessageAnswers(), DELEGATION_PATH,
                new CardInfo("Orchestrator", "Routes delegated requests to the agent with the capability", DEFAULT_VERSION,
                        List.of(delegation)));
    }

    /** An agent at the root of a server on the port, which a discovery over a port range finds, with a streaming card of its own. */
    public static @NotNull A2aAgentDouble onPort(int port, @NotNull CardInfo cardInfo) {
        return new A2aAgentDouble(new MessageAnswers(), port, cardInfo);
    }

    /** The URL of the agent's interface, below which it serves its card. */
    public @NotNull String interfaceUrl() {
        return "%s%s".formatted(baseUrl(), path);
    }

    /** A streaming card of the given name with one JSON-RPC interface at the agent's interface URL. */
    public @NotNull AgentCard cardNamed(@NotNull String cardName) {
        return card(cardName, true);
    }

    /** From now on the card is served. */
    public void serveCard(@NotNull AgentCard card) {
        serveCard(card, Duration.ZERO);
    }

    /** From now on the card is served once the delay has passed. */
    public void serveCard(@NotNull AgentCard card, @NotNull Duration delay) {
        server.stubFor(get(urlPathEqualTo(cardPath())).willReturn(okJson(jsonOf(card)).withFixedDelay((int) delay.toMillis())));
    }

    /** From now on every card request fails with the status. */
    public void failCardRequests(int status) {
        server.stubFor(get(urlPathEqualTo(cardPath())).willReturn(aResponse().withStatus(status)));
    }

    /** From now on every message is answered with these events as one event stream. */
    public void answerWith(@NotNull List<StreamingEventKind> events) {
        answerWith(events, Duration.ZERO);
    }

    /** From now on every message is answered with these events as one event stream that starts only after the delay. */
    public void answerWith(@NotNull List<StreamingEventKind> events, @NotNull Duration delay) {
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY)
                .willReturn(aResponse()
                        .withHeader(CONTENT_TYPE, EVENT_STREAM)
                        .withBody(eventStream(events))
                        .withFixedDelay((int) delay.toMillis())));
    }

    /** From now on every message is answered with the events the function gives for the data object of its first data part. */
    public void answerEach(@NotNull Function<JsonNode, List<StreamingEventKind>> eventsByData) {
        answerEachMessage(message -> eventsByData.apply(firstDataOf(message)));
    }

    /** From now on every message is answered with the events the function gives for the message, its parts in their JSON form. */
    public void answerEachMessage(@NotNull Function<JsonNode, List<StreamingEventKind>> eventsByMessage) {
        messageAnswers.eventsByMessage = eventsByMessage;
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY)
                .willReturn(aResponse().withTransformers(MessageAnswers.NAME)));
    }

    /** Serves the agent's card as one that does not stream, so every message is answered with the task as the JSON-RPC result. */
    public void answerWithoutStreaming(@NotNull Task task) {
        serveCard(card(name, false));
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY)
                .willReturn(okJson(JSONRPCUtils.toJsonRPCResultResponse(RESPONSE_ID, ProtoUtils.ToProto.taskOrMessage(task)))));
    }

    /** From now on every message fails with the status. */
    public void failMessages(int status) {
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY).willReturn(aResponse().withStatus(status)));
    }

    /** From now on the connection of every message is reset before an answer arrives. */
    public void breakMessageStreams() {
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY)
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
    }

    /** From now on every cancel is answered with its task in the state. */
    public void answerCancelsWith(@NotNull TaskState state) {
        answerCancelsWith(state, Duration.ZERO);
    }

    /** From now on every cancel is answered with its task in the state once the delay has passed. */
    public void answerCancelsWith(@NotNull TaskState state, @NotNull Duration delay) {
        var task = Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state)).build();
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(CANCEL_BODY)
                .willReturn(okJson(JSONRPCUtils.toJsonRPCResultResponse(RESPONSE_ID, ProtoUtils.ToProto.task(task)))
                        .withFixedDelay((int) delay.toMillis())));
    }

    /** From now on every cancel fails with the status. */
    public void failCancels(int status) {
        server.stubFor(post(urlPathEqualTo(endpointPath())).withRequestBody(CANCEL_BODY).willReturn(aResponse().withStatus(status)));
    }

    /** Every message sent, in the order they arrived. */
    public @NotNull List<JsonNode> sentMessages() {
        return requests(messageRequests()).stream()
                .map(request -> bodyOf(request).path("params").path("message"))
                .toList();
    }

    /** The data objects of the data parts of every message sent, in the order they arrived. */
    public @NotNull List<JsonNode> sentData() {
        return sentMessages().stream()
                .flatMap(message -> message.path("parts").valueStream())
                .map(part -> part.path("data"))
                .toList();
    }

    /** The ids of the tasks whose cancel arrived, in their order. */
    public @NotNull List<String> cancelledTaskIds() {
        return requests(cancelRequests()).stream()
                .map(request -> bodyOf(request).path("params").path("id").asText())
                .toList();
    }

    /** The value of the header in every request the double received, the card requests included, in the order they arrived. */
    public @NotNull List<String> headerValues(@NotNull String header) {
        return headerValuesOf(anyRequestedFor(anyUrl()), header);
    }

    /** The value of the header in every card request, in the order they arrived. */
    public @NotNull List<String> cardHeaderValues(@NotNull String header) {
        return headerValuesOf(getRequestedFor(urlPathEqualTo(cardPath())), header);
    }

    /** The value of the header in every cancel, in the order they arrived. */
    public @NotNull List<String> cancelHeaderValues(@NotNull String header) {
        return headerValuesOf(cancelRequests(), header);
    }

    public int requestCount() {
        return requests(anyRequestedFor(anyUrl())).size();
    }

    public int cardRequestCount() {
        return requests(getRequestedFor(urlPathEqualTo(cardPath()))).size();
    }

    /** The events of a task that works and completes, with the given artifact events in between. */
    public static @NotNull List<StreamingEventKind> completedWith(@NotNull StreamingEventKind... artifactEvents) {
        var events = new ArrayList<StreamingEventKind>();
        events.add(statusUpdate(TASK_STATE_WORKING, null));
        events.addAll(List.of(artifactEvents));
        events.add(statusUpdate(TASK_STATE_COMPLETED, null));
        return List.copyOf(events);
    }

    public static @NotNull TaskStatusUpdateEvent statusUpdate(@NotNull TaskState state, @Nullable String reason) {
        var message = reason == null ? null : Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(reason)).build();
        return TaskStatusUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state, message, null)).build();
    }

    /** An artifact update whose artifact carries the data object in one data part. */
    public static @NotNull TaskArtifactUpdateEvent artifactUpdate(@NotNull String artifactName, @NotNull Map<String, Object> data) {
        return TaskArtifactUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).artifact(artifact(artifactName, data)).build();
    }

    /** A task in the state with one artifact that carries the data object in one data part. */
    public static @NotNull Task task(@NotNull TaskState state, @NotNull String artifactName, @NotNull Map<String, Object> data) {
        return Task.builder().id(TASK_ID).contextId(CONTEXT_ID).status(new TaskStatus(state, null, null))
                .artifacts(List.of(artifact(artifactName, data))).build();
    }

    /** An artifact update whose artifact carries the text in one text part, as an agent's text result is sent. */
    public static @NotNull TaskArtifactUpdateEvent textArtifactUpdate(@NotNull String artifactName, @NotNull String text) {
        var artifact = Artifact.builder().artifactId(artifactName).name(artifactName).parts(List.of(new TextPart(text))).build();
        return TaskArtifactUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).artifact(artifact).build();
    }

    /** An update of the {@code agentUsage} artifact with the usage JSON as its {@code usage.json} file, as every agent sends it. */
    public static @NotNull TaskArtifactUpdateEvent usageUpdate(@NotNull String usageJson) {
        var artifact = Artifact.builder().artifactId(TaskTokenUsage.ARTIFACT_NAME).name(TaskTokenUsage.ARTIFACT_NAME)
                .parts(List.of(textFile("application/json", "usage.json", usageJson))).build();
        return TaskArtifactUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).artifact(artifact).build();
    }

    /**
     * The only and so the last chunk of the {@code logs} artifact: one structured INFO log line of the agent per message, as a
     * {@code text/plain} file.
     */
    public static @NotNull TaskArtifactUpdateEvent logUpdate(@NotNull String agentName, @NotNull String... messages) {
        var lines = Arrays.stream(messages).map(message -> JSON.createObjectNode().put(TIMESTAMP, LOG_TIMESTAMP).put(LEVEL, "INFO")
                .put(LOGGER, "smoke").put(MESSAGE, message).put(AGENT_NAME, agentName).toString()).collect(joining("\n"));
        var artifact = Artifact.builder().artifactId(LOGS_ARTIFACT).name(LOGS_ARTIFACT)
                .parts(List.of(textFile("text/plain", "logs.txt", lines))).build();
        return TaskArtifactUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).artifact(artifact).lastChunk(true).build();
    }

    /** An update of the result artifact with the text result and the files returned with it, as an execution agent sends it. */
    public static @NotNull TaskArtifactUpdateEvent resultUpdate(@NotNull String text, @NotNull FilePart... files) {
        var parts = new ArrayList<Part<?>>(List.of(new TextPart(text)));
        parts.addAll(List.of(files));
        var artifact = Artifact.builder().artifactId(RESULT_ARTIFACT).name(RESULT_ARTIFACT).parts(parts).build();
        return TaskArtifactUpdateEvent.builder().taskId(TASK_ID).contextId(CONTEXT_ID).artifact(artifact).build();
    }

    /** The events with the task and context id of the task, so that every answered message starts a task of its own. */
    public static @NotNull List<StreamingEventKind> inTask(@NotNull String taskId, @NotNull List<StreamingEventKind> events) {
        var contextId = "%s-context".formatted(taskId);
        return events.stream().map(event -> switch (event) {
            case TaskStatusUpdateEvent update -> (StreamingEventKind) TaskStatusUpdateEvent.builder().taskId(taskId).contextId(contextId)
                    .status(update.status()).build();
            case TaskArtifactUpdateEvent update -> TaskArtifactUpdateEvent.builder().taskId(taskId).contextId(contextId)
                    .artifact(update.artifact()).append(update.append()).lastChunk(update.lastChunk()).build();
            default -> event;
        }).toList();
    }

    private static Artifact artifact(String artifactName, Map<String, Object> data) {
        return Artifact.builder().artifactId(artifactName).name(artifactName).parts(List.of(new DataPart(data))).build();
    }

    private static JsonNode firstDataOf(JsonNode message) {
        return message.path("parts").valueStream()
                .map(part -> part.path("data"))
                .filter(JsonNode::isObject)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The delegated message carries no data part"));
    }

    private void serveDefaults() {
        serveCard(card(name, true));
        answerWith(completedWith());
        answerCancelsWith(TASK_STATE_CANCELED);
    }

    private AgentCard card(String cardName, boolean streaming) {
        return AgentCard.builder()
                .name(cardName)
                .description(description)
                .version(version)
                .capabilities(AgentCapabilities.builder().streaming(streaming).extensions(List.of()).build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(skills)
                .supportedInterfaces(List.of(new AgentInterface(JSONRPC.asString(), interfaceUrl())))
                .build();
    }

    private String cardPath() {
        return "%s%s".formatted(path, CARD_PATH);
    }

    private String endpointPath() {
        return path.isEmpty() ? ROOT_PATH : path;
    }

    private RequestPatternBuilder messageRequests() {
        return postRequestedFor(urlPathEqualTo(endpointPath())).withRequestBody(MESSAGE_BODY);
    }

    private RequestPatternBuilder cancelRequests() {
        return postRequestedFor(urlPathEqualTo(endpointPath())).withRequestBody(CANCEL_BODY);
    }

    private List<String> headerValuesOf(RequestPatternBuilder pattern, String header) {
        return requests(pattern).stream().map(request -> request.containsHeader(header) ? request.getHeader(header) : "").toList();
    }

    private static String jsonOf(AgentCard card) {
        try {
            return JsonUtil.toJson(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The card of the double could not be written", e);
        }
    }

    private static String eventStream(List<StreamingEventKind> events) {
        return events.stream().map(event -> "data: %s\n\n".formatted(JSONRPCUtils.toJsonRPCResultResponse(RESPONSE_ID,
                ProtoUtils.ToProto.streamResponse(event)))).collect(joining());
    }

    /** Answers each message with the event stream that the current function gives for the message. */
    private static final class MessageAnswers implements ResponseDefinitionTransformerV2 {
        static final String NAME = "delegated-message-answers";

        private volatile Function<JsonNode, List<StreamingEventKind>> eventsByMessage = _ -> completedWith();

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            var message = bodyOf(serveEvent.getRequest()).path("params").path("message");
            return responseDefinition().withHeader(CONTENT_TYPE, EVENT_STREAM).withBody(eventStream(eventsByMessage.apply(message)))
                    .build();
        }
    }
}
