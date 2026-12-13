// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.agents;

import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailRequest;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.guardrail.config.OutputGuardrailsConfig;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.agents.GenericAiAgent.ExecutionInterruption;
import org.quaia.core.model.DefaultToolErrorHandler;
import org.quaia.core.tools.InheritanceAwareToolProvider;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

import static dev.langchain4j.model.output.FinishReason.TOOL_EXECUTION;
import static dev.langchain4j.service.AiServices.builder;

/**
 * The setup that every agent's AI service shares: its creation is logged, tool errors and invalid tool arguments go back to the model
 * within the retry policy of the error handler, and an answer without a tool call is asked again.
 */
public final class AgentServiceDefaults {
    private static final Logger LOG = LoggerFactory.getLogger(AgentServiceDefaults.class);
    private static final String NO_MCP_SERVER = "none";
    // Four attempts: the first answer and up to three reprompts of a plain-text answer.
    private static final int PLAIN_TEXT_ANSWER_ATTEMPTS = 4;
    private static final ToolCallRequiredGuardrail TOOL_CALL_REQUIRED_GUARDRAIL = new ToolCallRequiredGuardrail();
    private static final OutputGuardrailsConfig TOOL_CALL_REQUIRED_GUARDRAIL_CONFIG = OutputGuardrailsConfig.builder()
            .maxRetries(PLAIN_TEXT_ANSWER_ATTEMPTS)
            .build();
    private static final ExecutionInterruption INTERRUPTION_TOOL = new ExecutionInterruption("");

    private AgentServiceDefaults() {
    }

    /**
     * Applies the shared setup to a builder whose tools come from an {@link InheritanceAwareToolProvider}, which offers the
     * interruption tool itself.
     */
    public static <S> @NotNull AiServices<S> withAgentDefaults(@NotNull AiServices<S> builder, @NotNull AgentDescription agent,
                                                             @NotNull DefaultToolErrorHandler toolErrorHandler) {
        LOG.info("""
                        Creating agent '{}' with the following configuration:
                        - Model: {}
                        - Output Type: {}
                        - MCP Server: {}
                        - Tools: {}""", agent.name(), agent.modelName(), agent.resultType().getSimpleName(),
                Objects.requireNonNullElse(agent.mcpServerUrl(), NO_MCP_SERVER), agent.toolNames());
        return builder
                .toolExecutionErrorHandler(toolErrorHandler)
                .toolArgumentsErrorHandler(toolErrorHandler.toolArgumentsErrorHandler())
                .outputGuardrailsConfig(TOOL_CALL_REQUIRED_GUARDRAIL_CONFIG)
                .outputGuardrails(TOOL_CALL_REQUIRED_GUARDRAIL)
                .afterToolExecution(execution -> afterToolExecution(execution, toolErrorHandler));
    }

    /**
     * Applies the shared setup to a builder whose final result tool is given as an object, and offers the interruption tool next
     * to it.
     */
    public static <S> @NotNull AiServices<S> withAgentDefaults(@NotNull AiServices<S> builder, @NotNull AgentDescription agent,
                                                             @NotNull DefaultToolErrorHandler toolErrorHandler,
                                                             @NotNull Object resultTool) {
        return withAgentDefaults(builder, agent, toolErrorHandler).tools(resultTool, INTERRUPTION_TOOL);
    }

    /** A builder of a sub-agent with the shared setup on the chat model, whose tools and result tools come from the tool provider. */
    public static <A> @NotNull AiServices<A> subAgentBuilder(@NotNull Class<A> agentType, @NotNull AgentDescription agent,
                                                           @NotNull DefaultToolErrorHandler toolErrorHandler, @NotNull ChatModel chatModel,
                                                           @NotNull String systemPrompt,
                                                           @NotNull InheritanceAwareToolProvider<?> toolProvider) {
        return withAgentDefaults(builder(agentType), agent, toolErrorHandler)
                .chatModel(chatModel)
                .systemMessageProvider(_ -> systemPrompt)
                .toolProvider(toolProvider);
    }

    private static void afterToolExecution(ToolExecution execution, DefaultToolErrorHandler toolErrorHandler) {
        ToolCallRequiredGuardrail.recordToolExecution(execution);
        if (!execution.hasFailed()) {
            toolErrorHandler.resetRetries(execution);
        }
    }

    /**
     * What an agent is built from, as the log line of its creation names it.
     *
     * @param mcpServerUrl the MCP server the agent's tools connect to, or {@code null} when it uses none
     * @param toolNames    the agent's own tools, without its result tools and the tools of its MCP server
     */
    public record AgentDescription(@NotNull String name, @NotNull String modelName, @NotNull Class<?> resultType,
                                   @Nullable String mcpServerUrl, @NotNull List<String> toolNames) {

        public AgentDescription {
            toolNames = List.copyOf(toolNames);
        }

        /** Describes an agent whose own tools are the {@code @Tool} methods of the given objects, inherited ones included. */
        public static @NotNull AgentDescription of(@NotNull String name, @NotNull String modelName, @NotNull Class<?> resultType,
                                                   @Nullable String mcpServerUrl, @NotNull Collection<?> toolObjects) {
            return new AgentDescription(name, modelName, resultType, mcpServerUrl, InheritanceAwareToolProvider.toolNames(toolObjects));
        }
    }

    /**
     * Asks the model again when it answers with plain text although an agent must end its run through a tool call.
     * <p>
     * LangChain4j runs the tool calls of a reprompted answer but does not report them in the {@link Result} of the invocation, so
     * every tool execution is recorded with {@link #recordToolExecution(ToolExecution)} and the result of a reprompted answer is
     * handed back as a {@link Result} which carries its last tool execution.
     */
    static final class ToolCallRequiredGuardrail implements OutputGuardrail {
        private static final String LAST_TOOL_EXECUTION_KEY = ToolCallRequiredGuardrail.class.getName() + ".lastToolExecution";
        private static final String FAILURE_MESSAGE = "The model answered with plain text instead of calling a tool";
        private static final String REPROMPT_MESSAGE = "Your answer contained no tool call, but you must answer by calling one of " +
                "your tools. Do not answer with plain text.";

        static void recordToolExecution(@NotNull ToolExecution execution) {
            execution.invocationContext().invocationParameters().put(LAST_TOOL_EXECUTION_KEY, execution);
        }

        @Override
        public OutputGuardrailResult validate(OutputGuardrailRequest request) {
            var aiMessage = request.responseFromLLM().aiMessage();
            if (!aiMessage.hasToolExecutionRequests()) {
                LOG.warn("The model answered without a tool call, asking it again to answer through a tool call");
                return reprompt(FAILURE_MESSAGE, REPROMPT_MESSAGE);
            }
            ToolExecution lastExecution = request.requestParams().invocationContext().invocationParameters().get(LAST_TOOL_EXECUTION_KEY);
            if (lastExecution == null) {
                return fatal("The model called a tool after it was asked again, but no tool execution was recorded");
            }
            var result = Result.<String>builder()
                    .finishReason(TOOL_EXECUTION)
                    .toolExecutions(List.of(lastExecution))
                    .finalResponse(request.responseFromLLM())
                    .build();
            return successWith(lastExecution.result(), result);
        }
    }
}
