// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.mcp;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpException;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.DefaultToolErrorHandler;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.langchain4j.mcp.client.McpToolMetadataKeys.IDEMPOTENT_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.READ_ONLY_HINT;
import static io.javalin.http.Header.AUTHORIZATION;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toUnmodifiableMap;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.clients.HttpCalls.basicAuthorization;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpVersionFor;
import static org.quaia.core.tools.InheritanceAwareToolProvider.withToolCallBudgetTracking;
import static org.quaia.core.utils.CommonUtils.cancellationOf;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.JsonMappers.toJson;

/**
 * The allow-listed tools of the Atlassian MCP server for one agent task, served by a session of their own that the task opens on first
 * use and closes at its end. An operation that fails because its session broke runs once more on a fresh session, but only when
 * repeating it cannot duplicate a change on the server.
 */
public final class AtlassianMcpTools implements ToolProvider, AutoCloseable {
    private static final int TOOL_RETRIES = 1;
    private static final Logger LOG = LoggerFactory.getLogger(AtlassianMcpTools.class);
    private static final String TOOL_DISCOVERY = "tool discovery";
    private static final String WRAPPED_VALUE_KEY = "result";
    private static final String CONNECTION_FAILED_MESSAGE =
            "MCP connection failed: could not connect to MCP server %s. Ensure the MCP server is running and accessible.";
    private static final String MAY_BE_APPLIED_MESSAGE =
            "%s failed: %s. The Atlassian MCP server may already have applied it, so check its effect before calling it again.";

    private final BudgetManager budgetManager;
    private final String serverUrl;
    private final Duration sessionLifecycleTimeout;
    private final Set<String> allowedToolNames;
    private final Supplier<McpClient> sessionOpener;
    // Not closed but shut down, because a session set-up that overran its time limit may never end.
    private final ExecutorService lifecycleExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private @Nullable McpClient taskSession;

    /**
     * Serves the tools of the configured server whose names are in the allowlist, every request authenticated with the Jira account's
     * basic auth; an empty allowlist hides every tool.
     */
    public AtlassianMcpTools(@NotNull BudgetManager budgetManager, @NotNull AtlassianMcpSettings settings, @NotNull JiraSettings jira,
                             @NotNull Set<String> allowedToolNames) {
        var authorizationHeaders = authorizationHeaders(jira);
        this(budgetManager, settings.serverUrl(), settings.sessionLifecycleTimeout(), allowedToolNames,
                () -> openSession(settings.serverUrl(), settings.serverTimeout(), authorizationHeaders));
    }

    AtlassianMcpTools(@NotNull BudgetManager budgetManager, @NotNull String serverUrl, @NotNull Duration sessionLifecycleTimeout,
                      @NotNull Set<String> allowedToolNames, @NotNull Supplier<McpClient> sessionOpener) {
        this.budgetManager = budgetManager;
        this.serverUrl = serverUrl;
        this.sessionLifecycleTimeout = sessionLifecycleTimeout;
        this.allowedToolNames = Set.copyOf(allowedToolNames);
        this.sessionOpener = sessionOpener;
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        var tools = healing(TOOL_DISCOVERY, McpClient::listTools, true);
        var result = ToolProviderResult.builder();
        tools.stream()
                .filter(tool -> allowedToolNames.contains(tool.name()))
                .forEach(tool -> result.add(tool, withToolCallBudgetTracking(toolExecutor(tool), true, budgetManager)));
        return result.build();
    }

    /**
     * How often the model may call each of the tools again after it failed, for the agent's {@link DefaultToolErrorHandler}: a failed
     * Jira or Confluence call gets one retry, not the whole retry budget of the agent's own tools.
     */
    public @NotNull Map<String, Integer> maxRetriesByToolName() {
        return allowedToolNames.stream().collect(toUnmodifiableMap(identity(), _ -> TOOL_RETRIES));
    }

    @Override
    public synchronized void close() {
        if (taskSession != null) {
            closeSession(taskSession);
            taskSession = null;
        }
        lifecycleExecutor.shutdownNow();
    }

    private ToolExecutor toolExecutor(ToolSpecification tool) {
        var operation = "the '%s' tool".formatted(tool.name());
        boolean isRepeatable = isSafeToRepeat(tool);
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return executeWithContext(request, InvocationContext.builder().chatMemoryId(memoryId).build()).resultText();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                return callTool(operation, session -> unwrapped(failOnTimeout(session.executeTool(request, context))), isRepeatable);
            }
        };
    }

    /** Hands a failure the model can react to back to it, as every agent tool does; any other failure ends the run. */
    private ToolExecutionResult callTool(String operation, Function<McpClient, ToolExecutionResult> call, boolean isRepeatable) {
        try {
            return healing(operation, call, isRepeatable);
        } catch (ToolExecutionException | ToolArgumentsException | McpSessionException | CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            if (isRecoverable(e) || e instanceof LangChain4jException) {
                throw new ToolExecutionException("%s failed: %s".formatted(operation, errorMessageOf(e)), TRANSIENT_TOOL_ERROR, e);
            }
            throw e;
        }
    }

    private <T> T healing(String operation, Function<McpClient, T> mcpOperation, boolean isRepeatable) {
        var session = taskSession();
        try {
            return mcpOperation.apply(session);
        } catch (RuntimeException e) {
            if (!isRecoverable(e)) {
                throw e;
            }
            if (!isRepeatable) {
                LOG.warn("Not repeating {}: the server may already have applied it.", operation);
                throw new ToolExecutionException(MAY_BE_APPLIED_MESSAGE.formatted(operation, errorMessageOf(e)), TRANSIENT_TOOL_ERROR, e);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw cancellationOf("%s is not repeated, because the task is cancelled".formatted(operation), e);
            }
            return retryOnFreshSession(operation, mcpOperation);
        }
    }

    private <T> T retryOnFreshSession(String operation, Function<McpClient, T> mcpOperation) {
        LOG.warn("Atlassian MCP session broke while serving {}; retrying on a fresh session.", operation);
        var freshSession = openFreshSession(operation);
        try {
            return mcpOperation.apply(freshSession);
        } finally {
            closeFreshSession(freshSession, operation);
        }
    }

    private synchronized McpClient taskSession() {
        if (taskSession == null) {
            taskSession = open();
        }
        return taskSession;
    }

    private McpClient open() {
        try {
            return sessionOpener.get();
        } catch (RuntimeException e) {
            if (causesOf(e).anyMatch(ConnectException.class::isInstance)) {
                throw new McpSessionException(CONNECTION_FAILED_MESSAGE.formatted(serverUrl), e);
            }
            throw e;
        }
    }

    private McpClient openFreshSession(String operation) {
        var opening = CompletableFuture.supplyAsync(this::open, lifecycleExecutor);
        try {
            return opening.get(sessionLifecycleTimeout.toMillis(), MILLISECONDS);
        } catch (TimeoutException e) {
            opening.thenAccept(AtlassianMcpTools::closeSession);
            throw new McpSessionException("Atlassian MCP session set-up for %s did not complete within %ds."
                    .formatted(operation, sessionLifecycleTimeout.toSeconds()), e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new McpSessionException("Atlassian MCP session set-up for %s failed".formatted(operation), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            opening.thenAccept(AtlassianMcpTools::closeSession);
            throw new McpSessionException("Atlassian MCP session set-up for %s was interrupted".formatted(operation), e);
        }
    }

    private void closeFreshSession(McpClient freshSession, String operation) {
        var closing = CompletableFuture.runAsync(() -> closeSession(freshSession), lifecycleExecutor);
        try {
            closing.get(sessionLifecycleTimeout.toMillis(), MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            LOG.warn("Atlassian MCP session tear-down after {} failed: {}", operation, errorMessageOf(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Atlassian MCP session tear-down after {} was interrupted", operation);
        }
    }

    private static void closeSession(McpClient session) {
        try {
            session.close();
        } catch (Exception e) {
            LOG.warn("Could not close an Atlassian MCP session: {}", errorMessageOf(e));
        }
    }

    // Without credentials the server refuses the request, unless it is set to run such requests as its own Jira account.
    private static Map<String, String> authorizationHeaders(JiraSettings jira) {
        return jira.username()
                .flatMap(username -> jira.apiToken().map(apiToken -> Map.of(AUTHORIZATION, basicAuthorization(username, apiToken))))
                .orElse(Map.of());
    }

    private static McpClient openSession(String serverUrl, Duration serverTimeout, Map<String, String> authorizationHeaders) {
        var transport = StreamableHttpMcpTransport.builder().url(serverUrl).timeout(serverTimeout).customHeaders(authorizationHeaders);
        if (httpVersionFor(serverUrl) == HTTP_1_1) {
            transport.setHttpVersion1_1();
        }
        return DefaultMcpClient.builder()
                .transport(transport.build())
                .initializationTimeout(serverTimeout)
                .toolExecutionTimeout(serverTimeout)
                .build();
    }

    // The client answers a tool call that overran its time limit with an error result instead of an exception.
    private static ToolExecutionResult failOnTimeout(ToolExecutionResult result) {
        if (result.isError() && mentionsTimeout(result.resultText())) {
            throw new dev.langchain4j.exception.TimeoutException(result.resultText());
        }
        return result;
    }

    // An MCP server may send the text or list a tool returns also as the structured content {"result": <value>}, which the client
    // prefers to the text content.
    private static ToolExecutionResult unwrapped(ToolExecutionResult result) {
        if (!(result.result() instanceof Map<?, ?> structuredContent) || structuredContent.size() != 1) {
            return result;
        }
        var value = structuredContent.get(WRAPPED_VALUE_KEY);
        if (value == null) {
            return result;
        }
        var text = value instanceof String string ? string : toJson(value);
        return ToolExecutionResult.builder()
                .isError(result.isError())
                .result(value)
                .resultText(text)
                .attributes(result.attributes())
                .build();
    }

    /** Whether opening a fresh session can plausibly repair the failure: a broken transport, or a timeout the server reported. */
    static boolean isRecoverable(@NotNull Throwable failure) {
        var causes = causesOf(failure).toList();
        // Malformed arguments fail before anything is sent, and the JSON parser's exception behind them is an IOException.
        if (causes.stream().anyMatch(ToolArgumentsException.class::isInstance)) {
            return false;
        }
        return causes.stream().anyMatch(cause -> switch (cause) {
            case IOException _, TimeoutException _ -> true;
            case McpException mcpError -> mentionsTimeout(mcpError.errorMessage());
            case LangChain4jException toolError -> mentionsTimeout(toolError.getMessage());
            default -> false;
        });
    }

    /**
     * Whether repeating the tool after a broken session cannot duplicate a change on the server: the server marks it read-only or
     * idempotent.
     */
    static boolean isSafeToRepeat(@NotNull ToolSpecification tool) {
        var metadata = tool.metadata();
        return Boolean.TRUE.equals(metadata.get(READ_ONLY_HINT)) || Boolean.TRUE.equals(metadata.get(IDEMPOTENT_HINT));
    }

    private static boolean mentionsTimeout(@Nullable String message) {
        if (message == null) {
            return false;
        }
        var lowerCaseMessage = message.toLowerCase(Locale.ROOT);
        return lowerCaseMessage.contains("timed out") || lowerCaseMessage.contains("timeout");
    }

    private static Stream<Throwable> causesOf(Throwable failure) {
        return Stream.iterate(failure, cause -> cause != null, Throwable::getCause).limit(32);
    }

    /**
     * No session with the MCP server could be opened, so the agent run cannot use its tools; it ends the run, which neither the model nor
     * a retry of the run can repair.
     */
    public static class McpSessionException extends RuntimeException {
        public McpSessionException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }
}
