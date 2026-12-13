// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.transport.jsonrpc.handler.JSONRPCHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentExecutionResourceTest {

    private static final String VALID_STREAMING_BODY =
            "{\"jsonrpc\":\"2.0\",\"method\":\"SendStreamingMessage\",\"params\":{\"message\":{\"messageId\":\"msg-1\"," +
                    "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hello\"}]}},\"id\":6}";
    // Enough short tasks that a stream which loses or reorders an event fails the test whatever the thread timing
    private static final int SHORT_TASK_RUNS = 20;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AgentExecutionResource resource;
    private AgentExecutor agentExecutor;
    private AgentCard agentCard;

    @BeforeEach
    void setUp() {
        agentExecutor = mock(AgentExecutor.class);
        agentCard = AgentCard.builder()
                .name("test-agent")
                .description("desc")
                .version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, null))
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost")))
                .build();
        jakarta.inject.Provider<AgentExecutor> agentExecutorProvider = () -> agentExecutor;
        jakarta.inject.Provider<AgentCard> agentCardProvider = () -> agentCard;
        resource = new AgentExecutionResource(agentExecutorProvider, agentCardProvider);
        resource.init();
    }

    @Test
    void handle_shouldHandleGetTask() {
        // The task store is empty, so a properly parsed and routed request must answer with TaskNotFoundError (-32001)
        // rather than the InternalError (-32603) produced when the request cannot be processed at all.
        String response = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"GetTask\",\"params\":{\"id\":\"123\"},\"id\":1}");
        assertThat(response).contains("jsonrpc").contains("-32001");
    }

    @Test
    void handle_shouldReturnTaskCreatedByEarlierMessage() throws Exception {
        doAnswer(invocation -> {
            AgentEmitter emitter = invocation.getArgument(1);
            emitter.submit();
            emitter.complete();
            return null;
        }).when(agentExecutor).execute(any(), any());
        String sendResponse = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"params\":{\"message\":" +
                "{\"messageId\":\"msg-1\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hello\"}]}},\"id\":1}");
        String taskId = new ObjectMapper().readTree(sendResponse).at("/result/task/id").asText();

        String getResponse = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"GetTask\",\"params\":{\"id\":\"" + taskId +
                "\"},\"id\":2}");

        assertThat(taskId).as(sendResponse).isNotBlank();
        assertThat(getResponse).doesNotContain("error").contains(taskId).contains("TASK_STATE_COMPLETED");
    }

    @Test
    void handle_shouldHandleCancelTask() {
        String response = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"CancelTask\",\"params\":{\"id\":\"123\"},\"id\":3}");
        assertThat(response).contains("jsonrpc").contains("-32001");
    }

    @Test
    void handle_shouldRouteSendMessageToHandler() throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();
        Message reply = new Message(Message.Role.ROLE_AGENT, List.of(new TextPart("done", null)), "msg-2", null, null,
                null, null, null);
        when(mockHandler.onMessageSend(any(), any())).thenReturn(new SendMessageResponse(2, reply));
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"params\":{\"message\":{\"messageId\":\"msg-1\"," +
                "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hello\"}]}},\"id\":2}";

        String response = handleNonStreaming(body);

        ArgumentCaptor<SendMessageRequest> requestCaptor = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(mockHandler).onMessageSend(requestCaptor.capture(), any());
        List<?> parts = requestCaptor.getValue().getParams().message().parts();
        assertThat(parts).hasSize(1);
        assertThat(((TextPart) parts.getFirst()).text()).isEqualTo("hello");
        assertThat(response).contains("jsonrpc").contains("done");
    }

    @ParameterizedTest
    @ValueSource(strings = {"message/send", "message/stream", "tasks/get", "tasks/cancel", "tasks/resubscribe"})
    void handle_shouldAnswerMethodNotFound_whenTheRequestUsesAnA2a03MethodName(String method) throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();
        String body = """
                {"jsonrpc":"2.0","method":"%s","params":{"message":{"messageId":"msg-1","role":"ROLE_USER",\
                "parts":[{"text":"hello"}]}},"id":2}""".formatted(method);

        String response = handleNonStreaming(body);

        assertThat(response).contains("-32601");
        verifyNoInteractions(mockHandler);
    }

    @Test
    void handle_shouldRefuseTheMessage_whenItCarriesTheA2a03PushNotificationConfig() throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();
        String body = """
                {"jsonrpc":"2.0","method":"SendMessage","params":{"message":{"messageId":"msg-1","role":"ROLE_USER",\
                "parts":[{"text":"hello"}]},"configuration":{"pushNotificationConfig":{"url":"http://localhost:9999/push"}}},"id":2}""";

        String response = handleNonStreaming(body);

        assertThat(response).contains("error");
        verify(mockHandler, never()).onMessageSend(any(), any());
    }

    @Test
    void handle_shouldRouteSendStreamingMessageToTheStreamingHandler() throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();
        when(mockHandler.onMessageSendStream(any(), any())).thenThrow(new RuntimeException("boom"));
        Context ctx = mock(Context.class);
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"SendStreamingMessage\",\"params\":{\"message\":{\"messageId\":\"msg-1\"," +
                "\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"hello\"}]}},\"id\":6}";
        when(ctx.body()).thenReturn(body);

        resource.handle(ctx);

        ArgumentCaptor<String> responseCaptor = ArgumentCaptor.forClass(String.class);
        verify(ctx).result(responseCaptor.capture());
        assertThat(responseCaptor.getValue()).contains("error").contains("boom");
    }

    @Test
    void handle_shouldHandleUnknownMethod() {
        // An unknown JSON-RPC method must be answered with MethodNotFoundError (-32601), echoing the request id.
        String response = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"unknown\",\"id\":4}");
        assertThat(response).contains("error").contains("-32601");
    }

    @Test
    void handle_shouldRejectKnownButUnsupportedMethod() {
        // "ListTasks" is a valid A2A method, but this agent does not expose it, so it answers UnsupportedOperationError.
        String response = handleNonStreaming("{\"jsonrpc\":\"2.0\",\"method\":\"ListTasks\",\"params\":{},\"id\":7}");
        assertThat(response).contains("error").contains("not supported");
    }

    @Test
    void handle_shouldHandleInvalidJson() {
        assertThat(handleNonStreaming("invalid-json")).contains("error");
    }

    @Test
    void handle_shouldReturnJsonRpcErrorForMalformedStreamingRequest() {
        // "params" is a string where SendStreamingMessage expects an object, so parsing fails. The client must receive
        // a JSON-RPC error, not an empty 200.
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"SendStreamingMessage\",\"params\":\"oops\",\"id\":5}";
        Context ctx = mock(Context.class);
        when(ctx.body()).thenReturn(body);

        resource.handle(ctx);

        ArgumentCaptor<String> responseCaptor = ArgumentCaptor.forClass(String.class);
        verify(ctx).result(responseCaptor.capture());
        assertThat(responseCaptor.getValue()).contains("jsonrpc").contains("error");
    }

    @Test
    void handle_shouldReturnJsonRpcErrorWhenStreamingHandlerFails() throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();
        when(mockHandler.onMessageSendStream(any(), any())).thenThrow(new RuntimeException("boom"));
        Context ctx = mock(Context.class);
        when(ctx.body()).thenReturn(VALID_STREAMING_BODY);

        resource.handle(ctx);

        ArgumentCaptor<String> responseCaptor = ArgumentCaptor.forClass(String.class);
        verify(ctx).result(responseCaptor.capture());
        assertThat(responseCaptor.getValue()).contains("error").contains("boom");
    }

    @Test
    void handle_shouldStreamEveryEventOfAShortTaskInTheOrderTheAgentEmittedThem() throws Exception {
        agentCard = AgentCard.builder(agentCard).capabilities(new AgentCapabilities(true, false, false, null)).build();
        resource.init();
        doAnswer(invocation -> {
            AgentEmitter emitter = invocation.getArgument(1);
            emitter.submit();
            emitter.startWork();
            emitter.addArtifact(List.of(new TextPart("payload")), null, "result", null);
            emitter.complete();
            return null;
        }).when(agentExecutor).execute(any(), any());

        for (int run = 0; run < SHORT_TASK_RUNS; run++) {
            var output = streamThroughTheResource().output();
            assertThat(streamedEvents(output))
                    .as("events of stream %d in:%n%s", run, output)
                    .containsExactly("TASK_STATE_SUBMITTED", "TASK_STATE_WORKING", "artifact result", "TASK_STATE_COMPLETED");
        }
    }

    @Test
    void handle_shouldWriteServerSentEventsAsynchronously() throws Exception {
        JSONRPCHandler mockHandler = injectMockJsonRpcHandler();

        // Setup publisher stubbing
        TaskStatusUpdateEvent streamedEvent =
                new TaskStatusUpdateEvent("123", new TaskStatus(TaskState.TASK_STATE_WORKING), "ctx-1", null);
        Flow.Publisher<SendStreamingMessageResponse> publisher = subscriber -> {
            subscriber.onSubscribe(new Flow.Subscription() {
                // The subscriber requests the next item from within onNext, so emit only once to avoid recursion.
                private boolean emitted = false;

                @Override
                public void request(long n) {
                    if (emitted) {
                        return;
                    }
                    emitted = true;
                    subscriber.onNext(new SendStreamingMessageResponse("123", streamedEvent));
                    subscriber.onComplete();
                }
                @Override
                public void cancel() {}
            });
        };
        when(mockHandler.onMessageSendStream(any(), any())).thenReturn(publisher);

        var stream = streamThroughTheResource();

        // Verify status and headers are set, and SSE event was written
        verify(stream.response()).setStatus(200);
        verify(stream.response()).setContentType("text/event-stream");
        // The SSE subscriber intentionally does not complete the AsyncContext itself — Javalin owns and completes it
        // once the async task returns — so this test asserts only the response setup and the emitted event.
        assertThat(stream.output()).contains("data:");
    }

    /** Sends the streaming request and runs the asynchronous task that the resource hands to Javalin until the stream ends. */
    private StreamedResponse streamThroughTheResource() throws Exception {
        Context ctx = mock(Context.class);
        when(ctx.body()).thenReturn(VALID_STREAMING_BODY);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(ctx.res()).thenReturn(response);
        var out = new java.io.ByteArrayOutputStream();
        when(response.getOutputStream()).thenReturn(new jakarta.servlet.ServletOutputStream() {
            @Override
            public boolean isReady() { return true; }
            @Override
            public void setWriteListener(jakarta.servlet.WriteListener writeListener) {}
            @Override
            public void write(int b) { out.write(b); }
        });
        var asyncTask = ArgumentCaptor.forClass(io.javalin.util.function.ThrowingRunnable.class);

        resource.handle(ctx);

        verify(ctx).async(any(), asyncTask.capture());
        asyncTask.getValue().run();
        return new StreamedResponse(response, out.toString(UTF_8));
    }

    /** The task state of each streamed status update and the name of each streamed artifact, in the order they were written. */
    private static List<String> streamedEvents(String serverSentEvents) throws Exception {
        var events = new ArrayList<String>();
        for (var line : serverSentEvents.lines().filter(line -> line.startsWith("data:")).toList()) {
            var result = MAPPER.readTree(line.substring("data:".length())).path("result");
            if (result.has("statusUpdate")) {
                events.add(result.path("statusUpdate").path("status").path("state").asText());
            } else if (result.has("artifactUpdate")) {
                events.add("artifact %s".formatted(result.path("artifactUpdate").path("artifact").path("name").asText()));
            }
        }
        return events;
    }

    private record StreamedResponse(jakarta.servlet.http.HttpServletResponse response, String output) {
    }

    /**
     * Drives {@link AgentExecutionResource#handle(Context)} through the non-streaming branch and returns the JSON
     * response written to the Javalin context.
     */
    private String handleNonStreaming(String body) {
        Context ctx = mock(Context.class);
        when(ctx.body()).thenReturn(body);

        resource.handle(ctx);

        ArgumentCaptor<String> responseCaptor = ArgumentCaptor.forClass(String.class);
        verify(ctx).result(responseCaptor.capture());
        return responseCaptor.getValue();
    }

    /**
     * Replaces the resource's real {@link JSONRPCHandler} with a mock so that a test can stub handler behavior without
     * involving the full request-handler machinery.
     */
    private JSONRPCHandler injectMockJsonRpcHandler() throws Exception {
        JSONRPCHandler mockHandler = mock(JSONRPCHandler.class);
        Field field = AgentExecutionResource.class.getDeclaredField("jsonRpcHandler");
        field.setAccessible(true);
        field.set(resource, mockHandler);
        return mockHandler;
    }

    @Test
    void resolveProtocolVersion_shouldDefaultToAdvertisedVersionWhenHeaderAbsent() {
        // A version-less client must not be assumed to speak the SDK's spec-default "0.3" (which the agent, advertising
        // "1.0", would reject); the agent's advertised version is used instead.
        Context ctx = mock(Context.class);
        when(ctx.header("A2A-Version")).thenReturn(null);

        assertThat(AgentExecutionResource.resolveProtocolVersion(ctx)).isEqualTo("1.0");
    }

    @Test
    void resolveProtocolVersion_shouldHonorExplicitHeader() {
        Context ctx = mock(Context.class);
        when(ctx.header("A2A-Version")).thenReturn("0.3");

        assertThat(AgentExecutionResource.resolveProtocolVersion(ctx)).isEqualTo("0.3");
    }

    @Test
    void getAgentCard_shouldReturnJson() {
        Context ctx = mock(Context.class);
        resource.getAgentCard(ctx);

        verify(ctx).json(any());
    }
}
