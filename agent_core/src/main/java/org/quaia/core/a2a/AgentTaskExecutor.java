// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.quaia.core.AgentConfig;
import org.quaia.core.agents.AgentServiceDefaults.AgentDescription;
import org.quaia.core.agents.GenericAiAgent;
import org.quaia.core.agents.SubAgents;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.config.AtlassianMcpSettings;
import org.quaia.core.config.JiraSettings;
import org.quaia.core.clients.mcp.AtlassianMcpTools;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.model.ModelFactory;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.telemetry.GenAiMetrics;
import org.quaia.core.telemetry.TokenUsageRecord;
import org.quaia.core.tools.ActivityTools;
import org.quaia.core.tools.InheritanceAwareToolProvider;
import org.quaia.core.utils.LogCapture;
import org.quaia.core.utils.JsonMappers;

import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static dev.langchain4j.service.AiServices.builder;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.a2a.TaskEvents.redactedText;
import static org.quaia.core.agents.AgentServiceDefaults.withAgentDefaults;
import static org.quaia.core.logging.StructuredLogFieldsProvider.AGENT_NAME;
import static org.quaia.core.logging.StructuredLogFieldsProvider.TASK_ID;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;

/**
 * Runs one agent per A2A task and answers the task with the agent's result, its usage and its logs, which stream while the agent runs.
 * Thread-safe.
 */
public abstract class AgentTaskExecutor<R extends FinalResult> extends BoundedTaskExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTaskExecutor.class);
    private static final ActivityTools ACTIVITY_TOOLS = new ActivityTools();
    static final String NO_MESSAGE_ERROR = "No message found in the request message.";
    private static final Duration CANCEL_GRACE_PERIOD = Duration.ofSeconds(30);
    private static final String NO_MCP_SERVER = "none";
    static final String UNKNOWN_TOOL = "There is no tool named '%s'; call one of the tools you have.";
    private static final String LLM_COMMENTS_COMPONENT = "llmComments";
    private static final Object UNREADABLE_COMPONENT = new Object();

    private final AgentIdentity agent;
    private final Class<R> resultType;
    private final AgentConfig config;
    private final BudgetManager budgetManager;
    private final ModelFactory modelFactory;
    private final TaskTokenUsage taskUsage;
    private final RetryPolicy toolRetryPolicy;
    private final SubAgents subAgents;
    private final Duration logFlushInterval;
    private final ChatModel mainModel;

    /**
     * Who runs the tasks, as the logs name it.
     *
     * @param mcpServerUrl the MCP server the agent's tools connect to, or {@code null} when it uses none
     */
    public record AgentIdentity(@NotNull String name, @NotNull String version, @NotNull String modelName,
                                @Nullable String mcpServerUrl) {
    }

    /**
     * The executor of the agent the card names, on the configured model, whose usage is priced and whose failing tools go back to their
     * model as the configuration says; its main agent runs on the model with the agent's own model settings.
     *
     * @param mainOperation the action of the main agent, under which its model's usage is accounted
     */
    protected AgentTaskExecutor(@NotNull AgentConfig config, @NotNull AgentCard card, @NotNull Class<R> resultType,
                                @NotNull String mainOperation, @NotNull BudgetManager budgetManager, @NotNull GenAiMetrics metrics,
                                @NotNull ModelFactory modelFactory) {
        this(new AgentIdentity(card.name(), config.getAgentVersion(), config.getModelName(), config.atlassianMcp().serverUrl()),
                resultType, mainOperation, config, budgetManager, metrics, modelFactory, TaskLogStream.FLUSH_INTERVAL);
    }

    AgentTaskExecutor(AgentIdentity agent, Class<R> resultType, String mainOperation, AgentConfig config, BudgetManager budgetManager,
                      GenAiMetrics metrics, ModelFactory modelFactory, Duration logFlushInterval) {
        super(CANCEL_GRACE_PERIOD, config.getMaxConcurrentTasks());
        this.agent = agent;
        this.resultType = resultType;
        this.config = config;
        this.budgetManager = budgetManager;
        this.modelFactory = modelFactory;
        this.taskUsage = new TaskTokenUsage(budgetManager, metrics, agent.name(), agent.modelName(), config.telemetry().modelPricing());
        this.toolRetryPolicy = config.getToolRetryPolicy();
        this.subAgents = new SubAgents(budgetManager, agent.modelName(), toolRetryPolicy);
        this.logFlushInterval = logFlushInterval;
        this.mainModel = chatModel(mainOperation, config.getAgentModelSettings());
    }

    /** The agent's model for the operation, with the given settings. */
    protected final @NotNull ChatModel chatModel(@NotNull String operation, @NotNull ModelSettings settings) {
        return modelFactory.getModel(operation, agent.modelName(), settings).chatModel();
    }

    /**
     * How a task's main agent runs: its system prompt, its own tools, the result tools that check its result (none for the plain result
     * tool), the names of the MCP server's tools it may call (none for an agent without them), the call of the task and whether it may
     * end the task with the interruption tool.
     */
    protected record MainAgentRun<A>(@NotNull Class<A> agentType, @NotNull String prompt, @NotNull List<Object> tools,
                                     @NotNull List<Object> resultTools, @NotNull Set<String> mcpToolNames,
                                     @NotNull Function<A, Result<String>> call, @NotNull String noResultMessage,
                                     boolean offersInterruption) {
        public MainAgentRun {
            tools = List.copyOf(tools);
            resultTools = List.copyOf(resultTools);
            mcpToolNames = Set.copyOf(mcpToolNames);
        }

        /** A run whose main agent may end the task with the interruption tool. */
        public MainAgentRun(@NotNull Class<A> agentType, @NotNull String prompt, @NotNull List<Object> tools,
                            @NotNull List<Object> resultTools, @NotNull Set<String> mcpToolNames,
                            @NotNull Function<A, Result<String>> call, @NotNull String noResultMessage) {
            this(agentType, prompt, tools, resultTools, mcpToolNames, call, noResultMessage, true);
        }
    }

    /**
     * Runs the task's main agent on the main model, with the MCP tools open for the run when it may call any, and returns its result.
     *
     * @throws IllegalStateException with the run's message when the agent ends without a result
     */
    protected <A extends GenericAiAgent<R>> @NotNull R runMainAgent(@NotNull TaskRequest request, @NotNull MainAgentRun<A> run) {
        var setup = mainAgentSetup(request, run.prompt(), run.tools().toArray());
        if (run.mcpToolNames().isEmpty()) {
            return runMainAgent(run, mainAgent(run.agentType(), resultType, mainModel, setup, null, run.resultTools(),
                    run.offersInterruption()));
        }
        try (var mcpTools = mcpTools(config.atlassianMcp(), config.jira(), run.mcpToolNames())) {
            return runMainAgent(run, mainAgent(run.agentType(), resultType, mainModel, setup, mcpTools, run.resultTools(),
                    run.offersInterruption()));
        }
    }

    private <A extends GenericAiAgent<R>> R runMainAgent(MainAgentRun<A> run, A agent) {
        return agent.executeAndGetResult(() -> run.call().apply(agent)).resultOrThrow(run.noResultMessage());
    }

    /** Runs the agent on the request of a task; an exception fails the task with its message. */
    protected abstract @NotNull R run(@NotNull TaskRequest request);

    /**
     * The tools and the system prompt of a task's main agent, or of a sub-agent that reports its activity to the task too, with the
     * activity tool and the instruction to report its activity added, and the task's tool-call allowance for those reports granted.
     */
    protected @NotNull MainAgentSetup mainAgentSetup(@NotNull TaskRequest request, @NotNull String agentPrompt,
                                                     @NotNull Object... agentTools) {
        budgetManager.allowActivityReports(request.taskId());
        var tools = Stream.concat(Arrays.stream(agentTools), Stream.of(ACTIVITY_TOOLS)).toList();
        return new MainAgentSetup(tools, "%s\n%s".formatted(agentPrompt, ActivityTools.SYSTEM_PROMPT_INSTRUCTION));
    }

    /** The own tools of a main agent, the activity tool last, and its system prompt. */
    public record MainAgentSetup(@NotNull List<Object> tools, @NotNull String systemPrompt) {
        public MainAgentSetup {
            tools = List.copyOf(tools);
        }
    }

    /**
     * The task's main agent on the chat model: the prompt and the own tools of the setup, the result tool of the result type and the
     * tools of the MCP server, whose failing tools go back to the model as often as the server allows.
     */
    protected <A> @NotNull A mainAgent(@NotNull Class<A> agentType, @NotNull Class<R> resultType, @NotNull ChatModel chatModel,
                                       @NotNull MainAgentSetup setup, @NotNull AtlassianMcpTools mcpTools) {
        return mainAgent(agentType, resultType, chatModel, setup, mcpTools, List.of());
    }

    /**
     * The task's main agent as {@link #mainAgent(Class, Class, ChatModel, MainAgentSetup, AtlassianMcpTools)} builds it, without the
     * tools of an MCP server when {@code mcpTools} is {@code null}, whose result is returned by the {@code @Tool} methods of the result
     * tool objects (e.g. a result tool that checks the result against the state of the task) when there are any.
     */
    protected <A> @NotNull A mainAgent(@NotNull Class<A> agentType, @NotNull Class<R> resultType, @NotNull ChatModel chatModel,
                                       @NotNull MainAgentSetup setup, @Nullable AtlassianMcpTools mcpTools,
                                       @NotNull List<?> resultTools) {
        return mainAgent(agentType, resultType, chatModel, setup, mcpTools, resultTools, true);
    }

    // Without the interruption tool, a call of it, like of any tool the agent lacks, goes back to the model as a tool error.
    private <A> A mainAgent(Class<A> agentType, Class<R> resultType, ChatModel chatModel, MainAgentSetup setup,
                            @Nullable AtlassianMcpTools mcpTools, List<?> resultTools, boolean offersInterruption) {
        var mcpServerUrl = mcpTools == null ? null : agent.mcpServerUrl();
        var description = AgentDescription.of(agent.name(), agent.modelName(), resultType, mcpServerUrl, setup.tools());
        var maxRetriesByToolName = mcpTools == null ? Map.<String, Integer>of() : mcpTools.maxRetriesByToolName();
        var toolErrorHandler = new DefaultToolErrorHandler(toolRetryPolicy, true, maxRetriesByToolName);
        ToolProvider ownTools = new InheritanceAwareToolProvider<>(budgetManager, setup.tools(), resultTools, resultType,
                offersInterruption);
        var builder = withAgentDefaults(builder(agentType), description, toolErrorHandler)
                .chatModel(chatModel)
                .systemMessageProvider(_ -> setup.systemPrompt())
                .toolProviders(mcpTools == null ? List.of(ownTools) : List.of(ownTools, mcpTools));
        if (!offersInterruption) {
            builder.hallucinatedToolNameStrategy(request -> ToolExecutionResultMessage.from(request,
                    UNKNOWN_TOOL.formatted(request.name())));
        }
        return builder.build();
    }

    /** The tools of the MCP server, by their names, that the main agent of a task may call; closed when the task ends. */
    protected @NotNull AtlassianMcpTools mcpTools(@NotNull AtlassianMcpSettings settings, @NotNull JiraSettings jira,
                                                  @NotNull Set<String> allowedToolNames) {
        return new AtlassianMcpTools(budgetManager, settings, jira, allowedToolNames);
    }

    /** A sub-agent of the operation on the chat model, with no tools but its result tool, which it is created once for and shares. */
    protected <A, S extends FinalResult> @NotNull A subAgent(@NotNull Class<A> agentType, @NotNull String operation,
                                                             @NotNull Class<S> resultType, @NotNull ChatModel chatModel,
                                                             @NotNull String systemPrompt) {
        return subAgent(agentType, operation, resultType, chatModel, systemPrompt, List.of(), List.of());
    }

    /**
     * A sub-agent of the operation on the chat model with its own tools, whose result is returned by the {@code @Tool} methods of the
     * result tool objects (e.g. a result tool that checks the result against the state of the task) when there are any.
     */
    protected <A, S extends FinalResult> @NotNull A subAgent(@NotNull Class<A> agentType, @NotNull String operation,
                                                             @NotNull Class<S> resultType, @NotNull ChatModel chatModel,
                                                             @NotNull String systemPrompt, @NotNull List<?> tools,
                                                             @NotNull List<?> resultTools) {
        return subAgents.builder(agentType, operation, resultType, chatModel, systemPrompt, tools, resultTools).build();
    }

    @Override
    protected @NotNull String errorStatusOf(@NotNull Error error) {
        return "An error occurred: %s".formatted(errorMessageOf(error));
    }

    @PostConstruct
    public void announceStart() {
        LOG.info("{} started.", agent.name());
        LOG.info("Using following MCP server: {}", Objects.requireNonNullElse(agent.mcpServerUrl(), NO_MCP_SERVER));
    }

    @PreDestroy
    public void announceShutdown() {
        LOG.info("Shutting down.");
    }

    @Override
    protected void executeTask(@NotNull RequestContext context, @NotNull TaskEvents events, @NotNull TaskRun run) {
        var taskId = context.getTaskId();
        MDC.put(AGENT_NAME, agent.name());
        MDC.put(TASK_ID, taskId);
        try {
            LOG.info("Executing task {} with agent version {} using model {}", taskId, agent.version(), agent.modelName());
            var message = context.getMessage();
            if (message == null) {
                throw new IllegalArgumentException(NO_MESSAGE_ERROR);
            }
            events.startWork();
            var request = TaskRequest.from(taskId, message);
            // Bound to the task's thread, so that tasks running at the same time keep separate budget accounts.
            budgetManager.callInTask(taskId, () -> {
                runTask(request, events, run);
                return null;
            });
        } catch (RuntimeException e) {
            LOG.error("Error executing task {}", taskId, e);
            events.fail("An error occurred: %s".formatted(errorMessageOf(e)));
        } finally {
            MDC.remove(AGENT_NAME);
            MDC.remove(TASK_ID);
        }
    }

    /**
     * Runs the agent while its logs stream and its activity is reported, logs the check of its result and its usage while the logs
     * are still captured, then sends the last log chunk before the result, because a finished task accepts no further artifact.
     */
    private void runTask(TaskRequest request, TaskEvents events, TaskRun run) {
        var taskId = request.taskId();
        var logs = new TaskLogStream(events);
        Outcome<R> outcome;
        List<TokenUsageRecord> usage;
        budgetManager.beginTask(taskId);
        try {
            try (var _ = logs.startFlushing(logFlushInterval); var capture = LogCapture.structured(taskId, logs::add)) {
                capture.start();
                try {
                    outcome = runAgent(request, events, run);
                } finally {
                    usage = taskUsage.release(taskId);
                }
                if (outcome instanceof Succeeded<R>(var result)) {
                    taskUsage.logSummary(usage);
                    warnIfOnlyCommented(result);
                }
            }
        } finally {
            logs.sendLastChunk();
        }
        switch (outcome) {
            case Succeeded<R>(var result) -> complete(taskId, result, usage, events);
            case Failed<R>(var failure) -> failWithError(failure, events);
            case Cancelled<R>() -> LOG.debug("Task {} ends as canceled by its cancel request", taskId);
        }
    }

    private Outcome<R> runAgent(TaskRequest request, TaskEvents events, TaskRun run) {
        try {
            var result = ActivityTools.callReportingTo(events::workingStatus, () -> run(request));
            return run.endWork() ? new Cancelled<>() : new Succeeded<>(result);
        } catch (RuntimeException e) {
            if (run.endWork()) {
                return new Cancelled<>();
            }
            LOG.error("Agent execution failed for task {}", request.taskId(), e);
            return new Failed<>(e);
        }
    }

    private void complete(String taskId, R result, List<TokenUsageRecord> usage, TaskEvents events) {
        events.artifact(RESULT_ARTIFACT, List.of(redactedText(JsonMappers.toJson(result))));
        taskUsage.emit(events, taskId, usage);
        events.complete();
        LOG.info("Task {} completed successfully.", taskId);
    }

    /**
     * Logs the model's comments when they are all a result with other components holds, which usually explains why the result is
     * empty; a component it cannot read counts as content, because the check must never fail a task.
     */
    static void warnIfOnlyCommented(@NotNull FinalResult result) {
        var components = result.getClass().getRecordComponents();
        if (components == null) {
            return;
        }
        var otherComponents = Arrays.stream(components).filter(component -> !component.getName().equals(LLM_COMMENTS_COMPONENT)).toList();
        if (otherComponents.size() == components.length || otherComponents.isEmpty()) {
            return;
        }
        var comments = Arrays.stream(components)
                .filter(component -> component.getName().equals(LLM_COMMENTS_COMPONENT))
                .map(component -> valueOf(component, result))
                .filter(value -> value instanceof String text && !text.isBlank())
                .findFirst();
        if (comments.isPresent() && otherComponents.stream().noneMatch(component -> hasContent(valueOf(component, result)))) {
            LOG.warn("Agent returned incomplete result. LLM comments: {}", comments.get());
        }
    }

    private static @Nullable Object valueOf(RecordComponent component, FinalResult result) {
        try {
            return component.getAccessor().invoke(result);
        } catch (ReflectiveOperationException e) {
            LOG.debug("Cannot read the component '{}' of the result; it counts as content.", component.getName(), e);
            return UNREADABLE_COMPONENT;
        }
    }

    private static boolean hasContent(@Nullable Object value) {
        return switch (value) {
            case null -> false;
            case String text -> !text.isBlank();
            case Collection<?> collection -> !collection.isEmpty();
            case Map<?, ?> map -> !map.isEmpty();
            case Boolean flag -> flag;
            case Number number -> number.doubleValue() != 0;
            default -> true;
        };
    }

    private static void failWithError(RuntimeException failure, TaskEvents events) {
        var error = new AgentExecutionError("Agent execution failed with error: %s".formatted(errorMessageOf(failure)));
        events.artifact(RESULT_ARTIFACT, List.of(redactedText(JsonMappers.toJson(error))));
        events.fail(failureText(failure));
    }

    /** The message of the failure, or every failure it carries as {@code Type: message} joined by {@code ; } when it carries several. */
    private static String failureText(Throwable failure) {
        if (failure.getSuppressed().length == 0) {
            return errorMessageOf(failure);
        }
        return Stream.concat(Stream.of(failure), Arrays.stream(failure.getSuppressed()))
                .map(each -> "%s: %s".formatted(each.getClass().getSimpleName(), errorMessageOf(each)))
                .collect(joining("; "));
    }

    private sealed interface Outcome<R> permits Succeeded, Failed, Cancelled {
    }

    private record Succeeded<R>(R result) implements Outcome<R> {
    }

    private record Failed<R>(RuntimeException failure) implements Outcome<R> {
    }

    private record Cancelled<R>() implements Outcome<R> {
    }

    /**
     * The result a QuAIA agent returns for a task it could not complete.
     */
    public record AgentExecutionError(@NotNull String errorMessage) {
    }
}