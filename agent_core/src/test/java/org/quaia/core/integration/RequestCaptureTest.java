// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.core.integration.FakeChatModel.ScriptedToolCall;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class RequestCaptureTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    private Path tempDir;

    @AfterEach
    void finishCapture() {
        RequestCapture.finish();
    }

    @Test
    void finish_shouldWriteMessagesToolSpecificationsAndParameters_whenARequestWasRecorded() throws IOException {
        var file = tempDir.resolve("captured.json");

        capture(file, request("Find the login procedure"));

        var requests = read(file);
        assertThat(requests).hasSize(1);
        var request = requests.get(0);
        var messages = request.get("messages").toString();
        assertThat(messages).contains("You summarize release notes", "Find the login procedure", "call-1", "search", "found 2");
        assertThat(request.get("messages")).hasSize(4);
        var tools = request.get("toolSpecifications");
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).toString()).contains("search", "Searches procedures", "query", "filter", "limit", "max hits");
        var parameters = request.get("parameters");
        assertThat(parameters.get("modelName").asText()).isEqualTo("model-x");
        assertThat(parameters.get("temperature").asDouble()).isEqualTo(0.2);
        assertThat(parameters.get("topP").asDouble()).isEqualTo(0.9);
        assertThat(parameters.get("maxOutputTokens").asInt()).isEqualTo(512);
        assertThat(parameters.get("stopSequences")).extracting(JsonNode::asText).containsExactly("STOP");
        assertThat(parameters.get("toolChoice").asText()).isEqualTo("REQUIRED");
        assertThat(parameters.get("responseFormat").get("type").asText()).isEqualTo("JSON");
        assertThat(parameters.get("responseFormat").get("jsonSchema").get("name").asText()).isEqualTo("answer");
        assertThat(parameters.get("responseFormat").get("jsonSchema").get("rootElement").toString()).contains("text", "the answer text");
    }

    @Test
    void finish_shouldWriteUnsetParametersAsNull_whenTheRequestDoesNotSetThem() throws IOException {
        var file = tempDir.resolve("captured.json");

        capture(file, userRequest("Hello"));

        var parameters = read(file).get(0).get("parameters");
        assertThat(parameters.get("topK").isNull()).isTrue();
        assertThat(parameters.get("responseFormat").isNull()).isTrue();
        assertThat(parameters.get("toolChoice").isNull()).isTrue();
    }

    @Test
    void finish_shouldWriteAnEmptyArray_whenNoRequestWasRecorded() throws IOException {
        var file = tempDir.resolve("nested").resolve("captured.json");

        capture(file);

        assertThat(read(file)).isEmpty();
    }

    @Test
    void recordIfActive_shouldWriteNothing_whenNoCaptureWasBegun() throws IOException {
        RequestCapture.recordIfActive(request("Find the login procedure"));
        RequestCapture.finish();

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void finish_shouldWriteTheSameBytes_whenTheRequestsArrivedInAnotherOrder() throws IOException {
        var first = tempDir.resolve("first.json");
        var second = tempDir.resolve("second.json");

        capture(first, request("Item A"), request("Item B"), request("Item C"));
        capture(second, request("Item C"), request("Item A"), request("Item B"));

        assertThat(Files.readAllBytes(second)).isEqualTo(Files.readAllBytes(first));
    }

    @Test
    void finish_shouldWriteTheSameBytes_whenTheToolSpecificationsArriveInAnotherOrder() throws IOException {
        var first = tempDir.resolve("first.json");
        var second = tempDir.resolve("second.json");

        capture(first, toolRequest(namedTool("search"), namedTool("verify")));
        capture(second, toolRequest(namedTool("verify"), namedTool("search")));

        assertThat(Files.readAllBytes(second)).isEqualTo(Files.readAllBytes(first));
    }

    @Test
    void finish_shouldReplaceTheLocalPort_whenARequestHoldsAUrl() throws IOException {
        var file = tempDir.resolve("captured.json");

        capture(file, userRequest("GET http://localhost:51234/ping"));

        assertThat(Files.readString(file)).contains("http://localhost:{port}/ping").doesNotContain("51234");
    }

    @Test
    void finish_shouldReplaceTheJunitTemporaryDirectory_whenARequestHoldsAPathInIt() throws IOException {
        var file = tempDir.resolve("captured.json");
        var path = Path.of(System.getProperty("java.io.tmpdir")).resolve("junit-8873052717094210395").resolve("data.csv");

        capture(file, userRequest("Load %s".formatted(path)));

        assertThat(Files.readString(file)).contains("{tempDir}").doesNotContain("8873052717094210395");
    }

    @Test
    void finish_shouldNameUuidsByFirstAppearance_whenARequestHoldsUuids() throws IOException {
        var file = tempDir.resolve("captured.json");
        var first = "0d87f4b8-3fed-4eac-b290-9ebc0b73e447";
        var second = "7ef77fde-b718-438e-9575-54f4189ddc29";

        capture(file, userRequest("%s then %s then %s".formatted(second, first, second.toUpperCase())));

        assertThat(Files.readString(file)).contains("{uuid-1} then {uuid-2} then {uuid-1}").doesNotContain(first, second);
    }

    @Test
    void finish_shouldWriteTheSameBytes_whenOnlyPortsTempDirectoriesAndUuidsDiffer() throws IOException {
        var first = tempDir.resolve("first.json");
        var second = tempDir.resolve("second.json");
        var template = "Call http://localhost:%d/x with %s and %s";

        capture(first,
                userRequest(template.formatted(1111, "0d87f4b8-3fed-4eac-b290-9ebc0b73e447", "7ef77fde-b718-438e-9575-54f4189ddc29")),
                userRequest(template.formatted(1111, "aaaaaaaa-3fed-4eac-b290-9ebc0b73e447", "bbbbbbbb-b718-438e-9575-54f4189ddc29")));
        capture(second,
                userRequest(template.formatted(2222, "cccccccc-3fed-4eac-b290-9ebc0b73e447", "dddddddd-b718-438e-9575-54f4189ddc29")),
                userRequest(template.formatted(3333, "eeeeeeee-3fed-4eac-b290-9ebc0b73e447", "ffffffff-b718-438e-9575-54f4189ddc29")));

        assertThat(Files.readAllBytes(second)).isEqualTo(Files.readAllBytes(first));
    }

    @Test
    void finish_shouldKeepEveryRequest_whenTwoRequestsAreIdentical() throws IOException {
        var file = tempDir.resolve("captured.json");

        capture(file, request("Item A"), request("Item A"));

        assertThat(read(file)).hasSize(2);
    }

    @Test
    void finish_shouldWriteSortedKeysLineFeedsAndATrailingNewline_whenARequestWasRecorded() throws IOException {
        var file = tempDir.resolve("captured.json");

        capture(file, request("Find the login procedure"));

        var content = Files.readString(file);
        assertThat(content).doesNotContain("\r").endsWith("}\n]\n");
        assertThat(content.indexOf("\"messages\"")).isLessThan(content.indexOf("\"parameters\""));
        assertThat(content.indexOf("\"parameters\"")).isLessThan(content.indexOf("\"toolSpecifications\""));
    }

    @Test
    void doChat_shouldRecordTheRequest_whenACaptureIsActive() throws IOException {
        var file = tempDir.resolve("captured.json");
        var model = new FakeChatModel(FakeChatModel.ofSequence(_ -> List.of(ScriptedToolCall.plainText("done"))));

        RequestCapture.begin(file);
        model.chat(userRequest("Find the login procedure"));
        RequestCapture.finish();

        assertThat(read(file)).singleElement().satisfies(request ->
                assertThat(request.get("messages").toString()).contains("Find the login procedure"));
    }

    @Test
    void extension_shouldWriteTheFileOfTheTest_whenADirectoryIsConfigured() throws Exception {
        var extension = new RequestCaptureExtension(tempDir, "some_module");
        var context = contextOfThisClass();
        var model = new FakeChatModel(FakeChatModel.ofSequence(_ -> List.of(ScriptedToolCall.plainText("done"))));

        extension.beforeEach(context);
        model.chat(userRequest("Find the login procedure"));
        extension.afterEach(context);

        assertThat(read(tempDir.resolve("some_module").resolve("RequestCaptureTest__toString.json"))).hasSize(1);
    }

    @Test
    void extension_shouldWriteNothing_whenNoDirectoryIsConfigured() throws Exception {
        var extension = new RequestCaptureExtension(null, "some_module");
        var context = contextOfThisClass();
        var model = new FakeChatModel(FakeChatModel.ofSequence(_ -> List.of(ScriptedToolCall.plainText("done"))));

        extension.beforeEach(context);
        model.chat(userRequest("Find the login procedure"));
        extension.afterEach(context);

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
    }

    private static void capture(Path file, ChatRequest... requests) {
        RequestCapture.begin(file);
        for (var request : requests) {
            RequestCapture.recordIfActive(request);
        }
        RequestCapture.finish();
    }

    private static JsonNode read(Path file) throws IOException {
        return MAPPER.readTree(Files.readString(file));
    }

    private static ExtensionContext contextOfThisClass() throws NoSuchMethodException {
        var context = mock(ExtensionContext.class);
        Method method = Object.class.getMethod("toString");
        doReturn(RequestCaptureTest.class).when(context).getRequiredTestClass();
        doReturn(method).when(context).getRequiredTestMethod();
        return context;
    }

    private static ToolSpecification namedTool(String name) {
        return ToolSpecification.builder().name(name).description("Tool %s".formatted(name)).build();
    }

    private static ChatRequest toolRequest(ToolSpecification... tools) {
        return ChatRequest.builder().messages(UserMessage.from("Item A")).toolSpecifications(tools).build();
    }

    private static ChatRequest userRequest(String userText) {
        return ChatRequest.builder().messages(UserMessage.from(userText)).build();
    }

    private static ChatRequest request(String userText) {
        var filter = JsonObjectSchema.builder().addIntegerProperty("limit", "max hits").required("limit").build();
        var parameters = JsonObjectSchema.builder()
                .addStringProperty("query", "what to search for")
                .addProperty("filter", filter)
                .required("query")
                .build();
        var tool = ToolSpecification.builder().name("search").description("Searches procedures").parameters(parameters).build();
        var answer = JsonSchema.builder()
                .name("answer")
                .rootElement(JsonObjectSchema.builder().addStringProperty("text", "the answer text").build())
                .build();
        var toolRequest = ToolExecutionRequest.builder().id("call-1").name("search").arguments("{\"query\":\"x\"}").build();
        return ChatRequest.builder()
                .messages(SystemMessage.from("You summarize release notes"), UserMessage.from(userText), AiMessage.from(toolRequest),
                        ToolExecutionResultMessage.from("call-1", "search", "found 2"))
                .toolSpecifications(tool)
                .modelName("model-x")
                .temperature(0.2)
                .topP(0.9)
                .maxOutputTokens(512)
                .stopSequences(List.of("STOP"))
                .toolChoice(ToolChoice.REQUIRED)
                .responseFormat(ResponseFormat.builder().type(ResponseFormatType.JSON).jsonSchema(answer).build())
                .build();
    }
}
