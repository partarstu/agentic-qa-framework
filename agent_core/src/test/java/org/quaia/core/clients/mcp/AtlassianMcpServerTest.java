// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.mcp;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolProviderRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.clients.mcp.AtlassianMcpTools.McpSessionException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.integration.AtlassianMcpDouble;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

class AtlassianMcpServerTest {
    private static final BudgetManager BUDGET_MANAGER = new BudgetManager(new AgentConfig());
    private static final ToolProviderRequest PROVIDER_REQUEST = new ToolProviderRequest("task", UserMessage.from("create the bug"));
    private static final Set<String> ALLOWED_TOOLS = Set.of("jira_get_issue", "jira_create_issue");
    private static final JiraSettings JIRA_ACCOUNT = jiraAccount(Optional.of("qa@example.com"), Optional.of("mcp-jira-token"));

    private AtlassianMcpDouble mcpServer;

    @BeforeEach
    void startMcpServer() {
        mcpServer = new AtlassianMcpDouble("""
                [{"name": "jira_get_issue", "description": "Get a Jira issue",
                  "inputSchema": {"type": "object", "properties": {"issue_key": {"type": "string"}}},
                  "annotations": {"readOnlyHint": true}},
                 {"name": "jira_create_issue", "description": "Create a Jira issue",
                  "inputSchema": {"type": "object", "properties": {"summary": {"type": "string"}}}},
                 {"name": "confluence_search", "description": "Search Confluence",
                  "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}}}}]""");
    }

    @AfterEach
    void stopMcpServer() {
        mcpServer.close();
    }

    @Test
    void tools_shouldServeTheAllowListedToolsOfTheServer_overOneSessionOfTheTask() {
        answerToolCall("""
                {"content": [{"type": "text", "text": "{\\"key\\": \\"KAN-7\\", \\"status\\": \\"Open\\"}"}], "isError": false}""");

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            var provided = tools.provideTools(PROVIDER_REQUEST);
            var result = provided.toolExecutorByName("jira_get_issue").executeWithContext(getIssue(), InvocationContext.builder().build());

            assertThat(provided.tools().keySet()).extracting(ToolSpecification::name)
                    .containsExactlyInAnyOrder("jira_get_issue", "jira_create_issue");
            assertThat(AtlassianMcpTools.isSafeToRepeat(provided.toolSpecificationByName("jira_get_issue"))).isTrue();
            assertThat(AtlassianMcpTools.isSafeToRepeat(provided.toolSpecificationByName("jira_create_issue"))).isFalse();
            assertThat(result.isError()).isFalse();
            assertThat(result.resultText()).contains("KAN-7");
        }
        try (var nextTask = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            nextTask.provideTools(PROVIDER_REQUEST);
        }

        assertThat(mcpServer.requestsOf("initialize")).hasSize(2);
        assertThat(mcpServer.toolCallArguments("jira_get_issue")).singleElement().hasToString("{\"issue_key\":\"KAN-7\"}");
    }

    @Test
    void tools_shouldAuthenticateEveryRequestOfTheSession_withTheBasicAuthOfTheJiraAccount() {
        answerToolCall("{\"content\": [{\"type\": \"text\", \"text\": \"{}\"}], \"isError\": false}");

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            tools.provideTools(PROVIDER_REQUEST).toolExecutorByName("jira_get_issue")
                    .executeWithContext(getIssue(), InvocationContext.builder().build());
        }

        assertThat(mcpServer.requestsOf("tools/call")).hasSize(1);
        assertThat(mcpServer.authorizations()).hasSizeGreaterThanOrEqualTo(3)
                .containsOnly("Basic cWFAZXhhbXBsZS5jb206bWNwLWppcmEtdG9rZW4=");
    }

    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"none, mcp-jira-token", "qa@example.com, none"})
    void tools_shouldSendNoAuthorization_whenTheJiraAccountLacksTheUsernameOrTheApiToken(String username, String apiToken) {
        var incompleteAccount = jiraAccount(Optional.ofNullable(username), Optional.ofNullable(apiToken));

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), incompleteAccount,
                ALLOWED_TOOLS)) {
            tools.provideTools(PROVIDER_REQUEST);
        }

        assertThat(mcpServer.requestsOf("tools/list")).hasSize(1);
        assertThat(mcpServer.authorizations()).isNotEmpty().containsOnly("");
    }

    @Test
    void toolCall_shouldHandOverTheTextOfAResultTheServerAlsoSendsAsStructuredContent() {
        var issue = "{\"id\": \"10001\", \"key\": \"KAN-7\"}";
        mcpServer.answerToolCall("jira_get_issue", issue);

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            var executor = tools.provideTools(PROVIDER_REQUEST).toolExecutorByName("jira_get_issue");
            var result = executor.executeWithContext(getIssue(), InvocationContext.builder().build());

            assertThat(result.isError()).isFalse();
            assertThat(result.resultText()).isEqualTo(issue);
        }
    }

    @Test
    void toolCall_shouldGiveTheServersErrorToTheModel() {
        answerToolCall("""
                {"content": [{"type": "text", "text": "Issue KAN-404 does not exist"}], "isError": true}""");

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url()).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            var executor = tools.provideTools(PROVIDER_REQUEST).toolExecutorByName("jira_get_issue");

            assertThatThrownBy(() -> executor.executeWithContext(getIssue(), InvocationContext.builder().build()))
                    .isInstanceOfSatisfying(ToolExecutionException.class,
                            e -> assertThat(e.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR))
                    .hasMessageContaining("Issue KAN-404 does not exist");
        }
    }

    @Test
    @Timeout(value = 2_800, unit = MILLISECONDS)
    void toolCall_shouldEndAfterTheServerTimeout_whenTheServerDoesNotAnswer() {
        answerToolCall("{\"content\": [], \"isError\": false}", 3_000);

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url(), Duration.ofSeconds(1)).atlassianMcp(),
                JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            var executor = tools.provideTools(PROVIDER_REQUEST).toolExecutorByName("jira_create_issue");
            var createIssue = ToolExecutionRequest.builder().id("call-2").name("jira_create_issue").arguments("{\"summary\": \"Bug\"}").build();

            assertThatThrownBy(() -> executor.executeWithContext(createIssue, InvocationContext.builder().build()))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("timeout")
                    .hasMessageContaining("may already have applied it");
        }
    }

    @Test
    @Timeout(value = 2_800, unit = MILLISECONDS)
    void provideTools_shouldFail_whenTheServerDoesNotInitialiseWithinTheServerTimeout() {
        mcpServer.answer("initialize", """
                {"protocolVersion": "2025-11-25", "capabilities": {"tools": {}}, "serverInfo": {"name": "atlassian-mock", "version": "1.0"}}""",
                3_000);

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(mcpServer.url(), Duration.ofSeconds(1)).atlassianMcp(),
                JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            assertThatThrownBy(() -> tools.provideTools(PROVIDER_REQUEST)).isNotInstanceOf(McpSessionException.class);
        }
    }

    @Test
    void provideTools_shouldReportTheServerAsUnreachable_whenNothingListensAtItsUrl() throws IOException {
        var unreachableUrl = "http://localhost:%d/mcp".formatted(freePort());

        try (var tools = new AtlassianMcpTools(BUDGET_MANAGER, configFor(unreachableUrl).atlassianMcp(), JIRA_ACCOUNT, ALLOWED_TOOLS)) {
            assertThatThrownBy(() -> tools.provideTools(PROVIDER_REQUEST))
                    .isInstanceOf(McpSessionException.class)
                    .hasMessage("MCP connection failed: could not connect to MCP server %s. Ensure the MCP server is running and accessible."
                            .formatted(unreachableUrl));
        }
    }

    private void answerToolCall(String result) {
        answerToolCall(result, 0);
    }

    private void answerToolCall(String result, int delayMillis) {
        mcpServer.answer("tools/call", result, delayMillis);
    }

    private static ToolExecutionRequest getIssue() {
        return ToolExecutionRequest.builder().id("call-1").name("jira_get_issue").arguments("{\"issue_key\": \"KAN-7\"}").build();
    }

    private static AgentConfig configFor(String serverUrl) {
        return configFor(serverUrl, Duration.ofSeconds(5));
    }

    private static AgentConfig configFor(String serverUrl, Duration serverTimeout) {
        var config = mock(AgentConfig.class);
        when(config.atlassianMcp()).thenReturn(new AtlassianMcpSettings(serverUrl, serverTimeout, Duration.ofSeconds(5)));
        return config;
    }

    private static JiraSettings jiraAccount(Optional<String> username, Optional<String> apiToken) {
        return new JiraSettings(Optional.empty(), username, apiToken, "", 0, Duration.ZERO, List.of());
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
