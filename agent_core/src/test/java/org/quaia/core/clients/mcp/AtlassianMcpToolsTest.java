// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.mcp;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpException;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolProviderRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.AgentConfig;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.telemetry.TokenUsageRecord;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static dev.langchain4j.mcp.client.McpToolMetadataKeys.IDEMPOTENT_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.READ_ONLY_HINT;
import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

class AtlassianMcpToolsTest {
    private static final String SERVER_URL = "http://atlassian-mcp:9000/mcp";
    private final BudgetManager budgetManager = new BudgetManager(new AgentConfig());
    private static final Duration LIFECYCLE_TIMEOUT = Duration.ofSeconds(5);
    private static final ToolProviderRequest PROVIDER_REQUEST = new ToolProviderRequest("task", UserMessage.from("create the bug"));
    private static final String ISSUE_TEXT = "{\"key\": \"KAN-7\"}";
    private static final ToolExecutionResult TOOL_RESULT = ToolExecutionResult.builder().resultText(ISSUE_TEXT).build();
    private static final Set<String> ALL_TEST_TOOLS = Set.of("jira_get_issue", "jira_create_issue", "jira_add_comment", "jira_search",
            "jira_download_attachments", "jira_transition_issue", "issue_lookup", "confluence_search", "confluence_create_page",
            "confluence_update_page");

    // The Atlassian MCP server marks its read tools read-only, so a broken session repeats them.
    private static final ToolSpecification READ_ONLY_GET_ISSUE = tool("jira_get_issue", Map.of(READ_ONLY_HINT, true));

    private final List<McpClient> openedSessions = new ArrayList<>();

    @AfterEach
    void resetBudget() {
    }

    static Stream<Throwable> recoverableFailures() {
        return Stream.of(
                new ClosedChannelException(),
                new EOFException("stream closed"),
                new IOException("broken pipe"),
                new ConnectException("connection refused"),
                new HttpTimeoutException("request timed out"),
                new TimeoutException(),
                new RuntimeException(new ExecutionException(new IOException("reset"))),
                new McpException(-32001, "Request timed out"),
                serverToolError("The tool response timed out, please try again"),
                new dev.langchain4j.exception.TimeoutException("There was a timeout executing the tool"));
    }

    static Stream<Throwable> unrecoverableFailures() {
        return Stream.of(
                new IllegalArgumentException("bad arguments"),
                new McpException(-32602, "Invalid params"),
                serverToolError("The issue key you passed does not exist"),
                new ToolArgumentsException("Unexpected timeout field"),
                malformedArguments());
    }

    @ParameterizedTest
    @MethodSource("recoverableFailures")
    void isRecoverable_shouldBeTrue_whenTheSessionBrokeOrTheServerReportsATimeout(Throwable failure) {
        assertThat(AtlassianMcpTools.isRecoverable(failure)).isTrue();
    }

    @ParameterizedTest
    @MethodSource("unrecoverableFailures")
    void isRecoverable_shouldBeFalse_whenTheRequestItselfWasWrong(Throwable failure) {
        assertThat(AtlassianMcpTools.isRecoverable(failure)).isFalse();
    }

    @ParameterizedTest
    @MethodSource("recoverableFailures")
    void toolCall_shouldRunOnceMoreOnAFreshSession_whenTheSessionBroke(Throwable failure) throws Exception {
        var taskSession = sessionFailingCallsWith(failure, READ_ONLY_GET_ISSUE);
        var freshSession = sessionAnswering(TOOL_RESULT);
        var tools = tools(Set.of("jira_get_issue"), taskSession, freshSession);

        var result = call(tools, "jira_get_issue");

        assertThat(result).isEqualTo(TOOL_RESULT);
        assertThat(openedSessions).containsExactly(taskSession, freshSession);
        verify(freshSession).close();
        verify(taskSession, never()).close();
    }

    @Test
    void provideTools_shouldDiscoverTheToolsOnAFreshSession_whenTheSessionBroke() throws Exception {
        var taskSession = mock(McpClient.class);
        when(taskSession.listTools()).thenThrow(new RuntimeException(new ClosedChannelException()));
        var freshSession = mock(McpClient.class);
        when(freshSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));
        var tools = tools(Set.of("jira_get_issue"), taskSession, freshSession);

        var provided = tools.provideTools(PROVIDER_REQUEST);

        assertThat(provided.tools().keySet()).extracting(ToolSpecification::name).containsExactly("jira_get_issue");
        verify(freshSession).close();
        verify(taskSession, never()).close();
    }

    @ParameterizedTest
    @MethodSource("unrecoverableFailures")
    void toolCall_shouldGiveTheFailureToTheModelWithoutAFreshSession_whenTheRequestWasWrong(Throwable failure) {
        var taskSession = sessionFailingCallsWith(failure, tool("jira_get_issue"));
        var tools = tools(Set.of("jira_get_issue"), taskSession);

        var thrown = catchCall(tools, "jira_get_issue");

        if (failure instanceof ToolArgumentsException || failure instanceof IllegalArgumentException) {
            assertThat(thrown).isSameAs(failure);
        } else {
            assertThat(thrown).isInstanceOfSatisfying(ToolExecutionException.class,
                    e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR)).hasCause(failure);
        }
        assertThat(openedSessions).containsExactly(taskSession);
    }

    @Test
    void toolCall_shouldLeaveMalformedArgumentsOfAWriteToTheArgumentsHandler_withoutClaimingTheWriteMayHaveHappened() {
        var malformedArguments = malformedArguments();
        var taskSession = sessionFailingCallsWith(malformedArguments, tool("jira_create_issue"));
        var tools = tools(Set.of("jira_create_issue"), taskSession);

        var messages = loggedMessagesOf(AtlassianMcpTools.class,
                () -> assertThat(catchCall(tools, "jira_create_issue")).isSameAs(malformedArguments));

        assertThat(messages).isEmpty();
        assertThat(openedSessions).containsExactly(taskSession);
    }

    @Test
    void toolCall_shouldGiveTheSecondFailureToTheModel_whenTheFreshSessionFailsToo() throws Exception {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), READ_ONLY_GET_ISSUE);
        var freshSession = mock(McpClient.class);
        var secondFailure = new RuntimeException(new EOFException("closed again"));
        when(freshSession.executeTool(any(), any())).thenThrow(secondFailure);
        var tools = tools(Set.of("jira_get_issue"), taskSession, freshSession);

        assertThat(catchCall(tools, "jira_get_issue")).isInstanceOf(ToolExecutionException.class).hasCause(secondFailure);
        verify(freshSession).executeTool(any(), any());
        verify(freshSession).close();
        verify(taskSession, never()).close();
    }

    // Only the server's annotations make a tool repeatable: a tool without them is not repeated, whatever its name says.
    static Stream<ToolSpecification> toolsNotMarkedRepeatable() {
        return Stream.of(
                tool("jira_add_comment"),
                tool("jira_create_issue"),
                tool("jira_get_issue", Map.of(READ_ONLY_HINT, false)),
                tool("jira_search"),
                tool("confluence_search"),
                tool("confluence_update_page"));
    }

    @ParameterizedTest
    @MethodSource("toolsNotMarkedRepeatable")
    void toolCall_shouldNotRepeatAToolNotMarkedRepeatable_butTellTheModelItMayAlreadyHaveBeenApplied(ToolSpecification notRepeatable) {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), notRepeatable);
        var tools = tools(Set.of(notRepeatable.name()), taskSession);

        var messages = loggedMessagesOf(AtlassianMcpTools.class, () ->
                assertThat(catchCall(tools, notRepeatable.name()))
                        .isInstanceOf(ToolExecutionException.class)
                        .hasMessageStartingWith("the '%s' tool failed".formatted(notRepeatable.name()))
                        .hasMessageContaining("may already have applied it"));

        assertThat(messages).containsExactly("Not repeating the '%s' tool: the server may already have applied it.".formatted(notRepeatable.name()));
        assertThat(openedSessions).containsExactly(taskSession);
    }

    static Stream<ToolSpecification> repeatableTools() {
        return Stream.of(
                tool("jira_search", Map.of(READ_ONLY_HINT, true)),
                tool("issue_lookup", Map.of(READ_ONLY_HINT, true)),
                tool("jira_transition_issue", Map.of(IDEMPOTENT_HINT, true)));
    }

    @ParameterizedTest
    @MethodSource("repeatableTools")
    void toolCall_shouldRepeatAReadOrIdempotentTool_onAFreshSession(ToolSpecification repeatable) {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), repeatable);
        var freshSession = sessionAnswering(TOOL_RESULT);
        var tools = tools(Set.of(repeatable.name()), taskSession, freshSession);

        assertThat(call(tools, repeatable.name())).isEqualTo(TOOL_RESULT);
        assertThat(openedSessions).containsExactly(taskSession, freshSession);
    }

    @Test
    void toolCall_shouldNotRetry_whenTheTaskIsCancelled() {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), READ_ONLY_GET_ISSUE);
        var tools = tools(Set.of("jira_get_issue"), taskSession);
        var executor = tools.provideTools(PROVIDER_REQUEST).toolExecutorByName("jira_get_issue");

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> executor.executeWithContext(request("jira_get_issue"), InvocationContext.builder().build()))
                    .isInstanceOf(CancellationException.class);
        } finally {
            Thread.interrupted();
        }
        assertThat(openedSessions).containsExactly(taskSession);
    }

    @Test
    void toolCall_shouldFailClearly_whenTheFreshSessionIsNotSetUpInTime() throws Exception {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), READ_ONLY_GET_ISSUE);
        var lateSession = sessionAnswering(TOOL_RESULT);
        var setUpReleased = new CountDownLatch(1);
        var taskSessions = new ArrayDeque<>(List.of(taskSession));
        var tools = new AtlassianMcpTools(budgetManager, SERVER_URL, Duration.ofMillis(100), Set.of("jira_get_issue"), () -> {
            var session = taskSessions.poll();
            if (session != null) {
                return session;
            }
            awaitRelease(setUpReleased);
            return lateSession;
        });

        try {
            assertThatThrownBy(() -> call(tools, "jira_get_issue"))
                    .isInstanceOf(McpSessionException.class)
                    .hasMessage("Atlassian MCP session set-up for the 'jira_get_issue' tool did not complete within 0s.");
        } finally {
            setUpReleased.countDown();
        }
        verify(lateSession, timeout(5_000)).close();
        verify(lateSession, never()).executeTool(any(), any());
    }

    @Test
    void toolCall_shouldKeepTheResultAndLogTheFailure_whenTheFreshSessionIsNotTornDownInTime() throws Exception {
        var taskSession = sessionFailingCallsWith(new RuntimeException(new ClosedChannelException()), READ_ONLY_GET_ISSUE);
        var freshSession = sessionAnswering(TOOL_RESULT);
        var tearDownReleased = new CountDownLatch(1);
        doAnswer(_ -> {
            tearDownReleased.await();
            return null;
        }).when(freshSession).close();
        var sessions = List.of(taskSession, freshSession).iterator();
        var tools = new AtlassianMcpTools(budgetManager, SERVER_URL, Duration.ofMillis(100), Set.of("jira_get_issue"), sessions::next);

        try {
            var messages = loggedMessagesOf(AtlassianMcpTools.class,
                    () -> assertThat(call(tools, "jira_get_issue")).isEqualTo(TOOL_RESULT));

            assertThat(messages).anyMatch(message -> message.startsWith("Atlassian MCP session tear-down after the 'jira_get_issue' tool failed"));
        } finally {
            tearDownReleased.countDown();
        }
    }

    @Test
    void provideTools_shouldOfferOnlyTheAllowListedTools() {
        var taskSession = mock(McpClient.class);
        when(taskSession.listTools()).thenReturn(ALL_TEST_TOOLS.stream().map(AtlassianMcpToolsTest::tool).toList());

        var provided = tools(Set.of("jira_get_issue", "jira_create_issue"), taskSession).provideTools(PROVIDER_REQUEST);

        assertThat(provided.tools().keySet()).extracting(ToolSpecification::name)
                .containsExactlyInAnyOrder("jira_get_issue", "jira_create_issue");
    }

    static Stream<Arguments> valuesWrappedAsStructuredContent() {
        return Stream.of(
                Arguments.of(ISSUE_TEXT, ISSUE_TEXT),
                Arguments.of(List.of("KAN-7", "KAN-8"), "[\"KAN-7\",\"KAN-8\"]"),
                Arguments.of(7, "7"));
    }

    @ParameterizedTest
    @MethodSource("valuesWrappedAsStructuredContent")
    void toolCall_shouldHandOverTheValueOfAResultWrappedAsStructuredContent(Object value, String expectedText) {
        var attributes = Map.<String, Object>of("trace", "t-1");
        var wrappedResult = ToolExecutionResult.builder().result(Map.of("result", value)).resultText("{\"result\": ...}").isError(false)
                .attributes(attributes).build();
        var taskSession = sessionAnswering(wrappedResult);
        when(taskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));

        var result = call(tools(Set.of("jira_get_issue"), taskSession), "jira_get_issue");

        assertThat(result.resultText()).isEqualTo(expectedText);
        assertThat(result.result()).isEqualTo(value);
        assertThat(result.isError()).isFalse();
        assertThat(result.attributes()).isEqualTo(attributes);
    }

    static Stream<ToolExecutionResult> resultsWithoutAWrappedValue() {
        return Stream.of(
                TOOL_RESULT,
                structuredResult(Map.of("key", "KAN-7", "id", "10001")),
                structuredResult(Map.of("key", "KAN-7")),
                structuredResult(singletonMap("result", null)),
                structuredResult(List.of("KAN-7")),
                ToolExecutionResult.builder().resultText("Issue not found").isError(true).build());
    }

    @ParameterizedTest
    @MethodSource("resultsWithoutAWrappedValue")
    void toolCall_shouldPassAnyOtherResultUnchanged(ToolExecutionResult serverResult) {
        var taskSession = sessionAnswering(serverResult);
        when(taskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));

        var result = call(tools(Set.of("jira_get_issue"), taskSession), "jira_get_issue");

        assertThat(result).isSameAs(serverResult);
    }

    @Test
    void provideTools_shouldOfferNoTool_whenTheAllowlistIsEmpty() {
        var taskSession = mock(McpClient.class);
        when(taskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));

        assertThat(tools(Set.of(), taskSession).provideTools(PROVIDER_REQUEST).tools()).isEmpty();
    }

    @Test
    void provideTools_shouldReportTheServerAsUnreachable_whenNoSessionCanBeOpened() {
        var connectFailure = new RuntimeException("Client failed to connect", new ConnectException("Connection refused"));
        var tools = new AtlassianMcpTools(budgetManager, SERVER_URL, LIFECYCLE_TIMEOUT, Set.of("jira_get_issue"), () -> {
            throw connectFailure;
        });

        assertThatThrownBy(() -> tools.provideTools(PROVIDER_REQUEST))
                .isInstanceOf(McpSessionException.class)
                .hasMessage("MCP connection failed: could not connect to MCP server http://atlassian-mcp:9000/mcp. Ensure the MCP server is "
                        + "running and accessible.")
                .hasCause(connectFailure);
    }

    @Test
    void provideTools_shouldPassOnAnyOtherSetUpFailureUnchanged() {
        var failure = new IllegalStateException("boom");
        var tools = new AtlassianMcpTools(budgetManager, SERVER_URL, LIFECYCLE_TIMEOUT, Set.of("jira_get_issue"), () -> {
            throw failure;
        });

        assertThatThrownBy(() -> tools.provideTools(PROVIDER_REQUEST)).isSameAs(failure);
    }

    @Test
    void toolCall_shouldStopBeforeTheServerIsCalled_whenTheTokenBudgetIsExhausted() {
        budgetManager.consumeTokens(new TokenUsageRecord("incident_creation", "anthropic", "claude", "claude", "claude",
                null, 1, 2_000_000, 0, 0, 0, 0, 0));
        var taskSession = sessionAnswering(TOOL_RESULT);
        when(taskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));
        var tools = tools(Set.of("jira_get_issue"), taskSession);

        assertThat(catchCall(tools, "jira_get_issue")).isInstanceOf(BudgetExceededException.class);
        verify(taskSession, never()).executeTool(any(), any());
    }

    @Test
    void tools_shouldUseOneSessionPerTask_andCloseItWithTheTask() throws Exception {
        var firstTaskSession = sessionAnswering(TOOL_RESULT);
        when(firstTaskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));
        var secondTaskSession = sessionAnswering(TOOL_RESULT);
        when(secondTaskSession.listTools()).thenReturn(List.of(tool("jira_get_issue")));

        try (var firstTask = tools(Set.of("jira_get_issue"), firstTaskSession)) {
            call(firstTask, "jira_get_issue");
            call(firstTask, "jira_get_issue");
        }
        try (var secondTask = tools(Set.of("jira_get_issue"), secondTaskSession)) {
            call(secondTask, "jira_get_issue");
        }

        assertThat(openedSessions).containsExactly(firstTaskSession, secondTaskSession);
        verify(firstTaskSession).close();
        verify(secondTaskSession).close();
    }

    @Test
    void close_shouldOpenNoSession_whenTheTaskNeverUsedTheTools() {
        var tools = new AtlassianMcpTools(budgetManager, SERVER_URL, LIFECYCLE_TIMEOUT, Set.of("jira_get_issue"), () -> {
            throw new AssertionError("no session may be opened");
        });

        assertThatCode(tools::close).doesNotThrowAnyException();
    }

    @Test
    void maxRetriesByToolName_shouldGiveEveryAllowedToolOneRetry() {
        var tools = tools(Set.of("jira_get_issue", "jira_create_issue", "jira_update_issue"));

        assertThat(tools.maxRetriesByToolName()).isEqualTo(Map.of("jira_get_issue", 1, "jira_create_issue", 1, "jira_update_issue", 1));
    }

    private AtlassianMcpTools tools(Set<String> allowedToolNames, McpClient... sessions) {
        var remaining = List.of(sessions).iterator();
        return new AtlassianMcpTools(budgetManager, SERVER_URL, LIFECYCLE_TIMEOUT, allowedToolNames, () -> {
            var session = remaining.next();
            openedSessions.add(session);
            return session;
        });
    }

    private static ToolExecutionResult call(AtlassianMcpTools tools, String toolName) {
        var executor = tools.provideTools(PROVIDER_REQUEST).toolExecutorByName(toolName);
        return executor.executeWithContext(request(toolName), InvocationContext.builder().build());
    }

    private static Throwable catchCall(AtlassianMcpTools tools, String toolName) {
        try {
            call(tools, toolName);
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError("The call of %s did not fail".formatted(toolName));
    }

    private static McpClient sessionFailingCallsWith(Throwable failure, ToolSpecification tool) {
        var session = mock(McpClient.class);
        when(session.listTools()).thenReturn(List.of(tool));
        when(session.executeTool(any(), any())).thenThrow(failure instanceof RuntimeException unchecked ? unchecked : clientFailure(failure));
        return session;
    }

    private static McpClient sessionAnswering(ToolExecutionResult result) {
        var session = mock(McpClient.class);
        when(session.executeTool(any(), any())).thenReturn(result);
        return session;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static ToolExecutionRequest request(String toolName) {
        return ToolExecutionRequest.builder().id("call-1").name(toolName).arguments("{\"issue_key\": \"KAN-7\"}").build();
    }

    private static ToolExecutionResult structuredResult(Object structuredContent) {
        return ToolExecutionResult.builder().result(structuredContent).resultText("structured").build();
    }

    private static ToolSpecification tool(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
    }

    private static ToolSpecification tool(String name, Map<String, Object> annotations) {
        var builder = ToolSpecification.builder().name(name).description(name);
        annotations.forEach(builder::addMetadata);
        return builder.build();
    }

    // The MCP client reports an error answer of the server, and wraps a transport failure, in LangChain4j's exception of the same
    // simple name as the project's.
    private static RuntimeException serverToolError(String message) {
        return new dev.langchain4j.exception.ToolExecutionException(message);
    }

    // The MCP client parses the model's arguments before it sends anything and wraps the JSON parser's IOException.
    private static ToolArgumentsException malformedArguments() {
        return new ToolArgumentsException(new JsonParseException((JsonParser) null, "Unexpected character ('}')"));
    }

    private static RuntimeException clientFailure(Throwable transportFailure) {
        return new dev.langchain4j.exception.ToolExecutionException(transportFailure);
    }
}
