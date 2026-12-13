// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.jetbrains.annotations.NotNull;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static io.javalin.http.Header.AUTHORIZATION;

/**
 * The Atlassian MCP server over streamable HTTP: it answers the session handshake and the tool listing, and records every request.
 * Tool calls are answered per tool with {@link #answerToolCall}, or for any tool with {@link #answer}.
 */
public final class AtlassianMcpDouble extends WireMockDouble {
    /** The Jira tools the agents use, with the annotations the real server sends for its read-only ones. */
    public static final String JIRA_TOOLS = """
            [{"name": "jira_get_issue", "description": "Get a Jira issue",
              "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}}}, "annotations": {"readOnlyHint": true}},
             {"name": "jira_search", "description": "Search Jira issues using JQL",
              "inputSchema": {"type": "object", "properties": {"jql": {"type": "string"}, "fields": {"type": "string"}}},
              "annotations": {"readOnlyHint": true}},
             {"name": "jira_create_issue", "description": "Create a Jira issue",
              "inputSchema": {"type": "object", "properties": {"project_key": {"type": "string"}, "summary": {"type": "string"},
                              "issue_type": {"type": "string"}, "description": {"type": "string"},
                              "additional_fields": {"type": "string"}}}},
             {"name": "jira_update_issue", "description": "Update a Jira issue",
              "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}, "fields": {"type": "object"}}}}]""";
    private static final String PATH = "/mcp";
    private static final String METHOD = "$.method";
    private static final String REQUEST_ID = "{{jsonPath request.body '$.id'}}";
    // WireMock's default priority is 5, and the lower number wins.
    private static final int ARGUMENT_ANSWER_PRIORITY = 1;

    public AtlassianMcpDouble(@NotNull String toolsJson) {
        this(DYNAMIC_PORT, toolsJson);
    }

    /** Starts the double on the port, for a stack whose services reach the server at a fixed address. */
    public AtlassianMcpDouble(int port, @NotNull String toolsJson) {
        super(port);
        respond("server/discover", """
                {"jsonrpc": "2.0", "id": %s, "error": {"code": -32601, "message": "Method not found"}}""".formatted(REQUEST_ID), 0);
        answer("initialize", """
                {"protocolVersion": "2025-11-25", "capabilities": {"tools": {}}, "serverInfo": {"name": "atlassian-double", "version": "1.0"}}""",
                0);
        server.stubFor(post(PATH).withRequestBody(matchingJsonPath(METHOD, equalTo("notifications/initialized")))
                .willReturn(aResponse().withStatus(202)));
        answer("tools/list", "{\"tools\": %s}".formatted(toolsJson), 0);
    }

    public @NotNull String url() {
        return baseUrl() + PATH;
    }

    /** Answers every request of the JSON-RPC method with the result, after the delay. */
    public void answer(@NotNull String method, @NotNull String resultJson, int delayMillis) {
        respond(method, "{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": %s}".formatted(REQUEST_ID, resultJson), delayMillis);
    }

    /** Answers every call of the tool with the text as its successful result, as a server sends the text a tool returns. */
    public void answerToolCall(@NotNull String toolName, @NotNull String resultText) {
        server.stubFor(toolCall(toolName).willReturn(toolResult(resultText)));
    }

    /** Answers the calls of the tool whose argument has the value with the text, ahead of the answer to every call of the tool. */
    public void answerToolCall(@NotNull String toolName, @NotNull String argument, @NotNull String value, @NotNull String resultText) {
        server.stubFor(toolCall(toolName)
                .withRequestBody(matchingJsonPath("$.params.arguments.%s".formatted(argument), equalTo(value)))
                .atPriority(ARGUMENT_ANSWER_PRIORITY)
                .willReturn(toolResult(resultText)));
    }

    private static MappingBuilder toolCall(String toolName) {
        return post(PATH)
                .withRequestBody(matchingJsonPath(METHOD, equalTo("tools/call")))
                .withRequestBody(matchingJsonPath("$.params.name", equalTo(toolName)));
    }

    private static ResponseDefinitionBuilder toolResult(String resultText) {
        var text = TextNode.valueOf(resultText);
        var result = """
                {"content": [{"type": "text", "text": %s}], "structuredContent": {"result": %s}, "isError": false}""".formatted(text, text);
        return okJson("{\"jsonrpc\": \"2.0\", \"id\": %s, \"result\": %s}".formatted(REQUEST_ID, result));
    }

    /** The parameters of every request of the JSON-RPC method, in the order they arrived. */
    public @NotNull List<JsonNode> requestsOf(@NotNull String method) {
        return requests(postRequestedFor(urlEqualTo(PATH)).withRequestBody(matchingJsonPath(METHOD, equalTo(method)))).stream()
                .map(request -> bodyOf(request).path("params"))
                .toList();
    }

    /** The arguments of every call of the tool, in the order they arrived. */
    public @NotNull List<JsonNode> toolCallArguments(@NotNull String toolName) {
        return requestsOf("tools/call").stream()
                .filter(params -> toolName.equals(params.path("name").asText()))
                .map(params -> params.path("arguments"))
                .toList();
    }

    /** The {@code Authorization} header of every request, in the order they arrived; empty for a request without one. */
    public @NotNull List<String> authorizations() {
        return requests(postRequestedFor(urlEqualTo(PATH))).stream()
                .map(request -> request.containsHeader(AUTHORIZATION) ? request.getHeader(AUTHORIZATION) : "")
                .toList();
    }

    private void respond(String method, String responseJson, int delayMillis) {
        server.stubFor(post(PATH).withRequestBody(matchingJsonPath(METHOD, equalTo(method)))
                .willReturn(okJson(responseJson).withFixedDelay(delayMillis)));
    }
}
