// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;
import org.quaia.core.model.ModelFactory.ModelAddress;
import org.quaia.core.model.ModelFactory.ModelSettings;
import org.quaia.core.model.ModelFactory.ProviderRoute;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.time.Duration;
import java.util.Locale;
import java.util.OptionalInt;

import static org.quaia.core.config.ConfigSource.requirePositive;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.LOW;
import static org.quaia.core.model.ModelFactory.ThinkingEffort.NONE;

/**
 * The sampling settings every model is built with and the connection settings of each model provider.
 *
 * @param requestTimeout the longest a model call may take to connect and to answer before it fails and is retried
 */
public record ModelProviderSettings(int maxOutputTokens, double temperature, double topP, boolean modelLoggingEnabled,
                                    boolean thinkingOutputEnabled, @NotNull String geminiThinkingLevel, @NotNull Duration requestTimeout,
                                    @NotNull Google google,
                                    @NotNull OpenAi openAi, @NotNull Groq groq, @NotNull Anthropic anthropic,
                                    @NotNull HCompany hCompany, @NotNull Qwen qwen) {

    private static final String REQUEST_TIMEOUT_VARIABLE = "MODEL_REQUEST_TIMEOUT_SECONDS";

    public enum GoogleApiProvider {
        STUDIO_AI, VERTEX_AI
    }

    public enum AnthropicApiProvider {
        ANTHROPIC_API, VERTEX_AI
    }

    public enum AnthropicEffort {
        LOW, MEDIUM, HIGH, XHIGH, MAX
    }

    /**
     * The address of an execution agent's sub-agent model, named by its provider setting ({@code google}, {@code anthropic},
     * {@code openai}, {@code groq}, {@code hcompany} or {@code qwen}, in any case) and its name; Google's route is the configured API.
     *
     * @throws IllegalArgumentException naming the setting if the provider is none of them
     */
    public @NotNull String addressOf(@NotNull String providerSetting, @NotNull String provider, @NotNull String modelName) {
        var route = switch (provider.strip().toUpperCase(Locale.ROOT)) {
            case "GOOGLE" -> google.provider() == GoogleApiProvider.VERTEX_AI ? ProviderRoute.GEMINI_VERTEX_AI : ProviderRoute.GEMINI_API;
            case "ANTHROPIC" -> ProviderRoute.CLAUDE;
            case "OPENAI" -> ProviderRoute.OPENAI_API;
            case "GROQ" -> ProviderRoute.GROQ_API;
            case "HCOMPANY" -> ProviderRoute.HCOMPANY_ENDPOINT;
            case "QWEN" -> ProviderRoute.QWEN_ENDPOINT;
            default -> throw new IllegalArgumentException("Unsupported model provider '%s' of %s".formatted(provider, providerSetting));
        };
        return "%s%s".formatted(route.prefix(), modelName);
    }

    /**
     * The settings an execution agent's sub-agent model runs with: the shared output cap and sampling, Claude without a temperature,
     * an H Company model with its own, and the thinking its provider's settings give.
     */
    public @NotNull ModelSettings subAgentSettings(@NotNull String address) {
        return switch (ModelAddress.parse(address).route()) {
            case GEMINI_API, GEMINI_VERTEX_AI ->
                    new ModelSettings(ThinkingEffort.valueOf(geminiThinkingLevel.toUpperCase(Locale.ROOT)), maxOutputTokens, temperature,
                            topP, null);
            case CLAUDE -> new ModelSettings(anthropic.thinkingEnabled() ? effortOf(anthropic.thinkingEffort()) : NONE, maxOutputTokens,
                    null, topP, null);
            case OPENAI_API, GROQ_API -> new ModelSettings(NONE, maxOutputTokens, temperature, topP, null);
            case HCOMPANY_ENDPOINT -> new ModelSettings(hCompany.agentThinkingEnabled() ? LOW : NONE, maxOutputTokens,
                    hCompany.agentTemperature(), topP, null);
            case QWEN_ENDPOINT -> new ModelSettings(qwen.agentThinkingEnabled() ? LOW : NONE, maxOutputTokens, temperature, topP, null);
        };
    }

    // The shared scale has no level above XHIGH.
    private static ThinkingEffort effortOf(AnthropicEffort effort) {
        return switch (effort) {
            case LOW -> ThinkingEffort.LOW;
            case MEDIUM -> ThinkingEffort.MEDIUM;
            case HIGH -> ThinkingEffort.HIGH;
            case XHIGH, MAX -> ThinkingEffort.XHIGH;
        };
    }

    public record Google(@NotNull GoogleApiProvider provider, @NotNull String apiToken, @NotNull String project,
                         @NotNull String location) {
        @Override
        public @NotNull String toString() {
            return "Google[provider=%s, project=%s, location=%s]".formatted(provider, project, location);
        }
    }

    public record OpenAi(@NotNull String apiKey, @NotNull String endpoint) {
        @Override
        public @NotNull String toString() {
            return "OpenAi[]";
        }
    }

    public record Groq(@NotNull String apiKey, @NotNull String endpoint) {
        @Override
        public @NotNull String toString() {
            return "Groq[]";
        }
    }

    /**
     * @param thinkingEnabled whether a Claude model on the Anthropic API thinks adaptively before it acts instead of running with
     *                        thinking disabled
     * @param thinkingEffort  the effort a thinking Claude model runs at
     */
    public record Anthropic(@NotNull AnthropicApiProvider provider, @NotNull String apiKey, @NotNull String endpoint,
                            boolean thinkingEnabled, @NotNull AnthropicEffort thinkingEffort) {
        @Override
        public @NotNull String toString() {
            return "Anthropic[provider=%s, thinkingEnabled=%s, thinkingEffort=%s]".formatted(provider, thinkingEnabled, thinkingEffort);
        }
    }

    /**
     * @param agentThinkingEnabled whether an H Company model driving a sub-agent thinks before it acts; grounding requests always keep
     *                             thinking off
     * @param agentTemperature     the sampling temperature for an H Company model driving a sub-agent, deliberately separate from the
     *                             shared temperature
     */
    public record HCompany(@NotNull String apiKey, @NotNull String endpoint, boolean agentThinkingEnabled, double agentTemperature) {
        @Override
        public @NotNull String toString() {
            return "HCompany[agentThinkingEnabled=%s, agentTemperature=%s]".formatted(agentThinkingEnabled, agentTemperature);
        }
    }

    /**
     * @param agentThinkingEnabled       whether a Qwen model driving a sub-agent thinks before it acts; grounding requests always keep
     *                                   thinking off
     * @param thinkingPresencePenalty    the presence penalty of a Qwen model asked through per-agent model settings with thinking on
     * @param nonThinkingPresencePenalty the presence penalty of a Qwen model asked through per-agent model settings with thinking off
     * @param contextWindow              the context window the self-hosted Qwen endpoint serves; empty when it is not configured
     */
    public record Qwen(@NotNull String apiKey, @NotNull String endpoint, boolean agentThinkingEnabled, double thinkingPresencePenalty,
                       double nonThinkingPresencePenalty, @NotNull OptionalInt contextWindow) {
        @Override
        public @NotNull String toString() {
            return "Qwen[agentThinkingEnabled=%s, contextWindow=%s]".formatted(agentThinkingEnabled, contextWindow);
        }
    }

    public static @NotNull ModelProviderSettings load(@NotNull ConfigSource source) {
        // Holo does not finish a tool-calling loop without planning: it reached the final-result tool 6/6 with thinking on and 0/6
        // with it off. Its agent temperature is 0.8, since greedy decoding doubles its latency (6694 ms at 0.0 against 3263 ms at 0.8)
        // with no accuracy gain; grounding keeps the shared temperature it was benchmarked at.
        var hCompany = new HCompany(
                source.loadPropertyAsString("hcompany.api.key", "HCOMPANY_API_KEY", true).value(),
                source.loadPropertyAsString("hcompany.endpoint", "HCOMPANY_ENDPOINT", true).value(),
                source.loadPropertyAsFlag("hcompany.agent.thinking.enabled", "HCOMPANY_AGENT_THINKING_ENABLED").value(),
                source.loadPropertyAsDouble("hcompany.agent.temperature", "HCOMPANY_AGENT_TEMPERATURE", false).value());
        var qwen = new Qwen(
                source.loadPropertyAsString("qwen.api.key", "QWEN_API_KEY", true).value(),
                source.loadPropertyAsString("qwen.endpoint", "QWEN_ENDPOINT", true).value(),
                source.loadPropertyAsFlag("qwen.agent.thinking.enabled", "QWEN_AGENT_THINKING_ENABLED").value(),
                source.loadPropertyAsDouble("qwen.thinking.presence.penalty", "QWEN_THINKING_PRESENCE_PENALTY", false).value(),
                source.loadPropertyAsDouble("qwen.non.thinking.presence.penalty", "QWEN_NON_THINKING_PRESENCE_PENALTY", false).value(),
                ConfigSource.optionalInt(source.loadOptionalPositiveInteger("qwen.context.window", "QWEN_CONTEXT_WINDOW")));
        return new ModelProviderSettings(
                source.loadPropertyAsInteger("model.max.output.tokens", "MAX_OUTPUT_TOKENS", false).value(),
                source.loadPropertyAsDouble("model.temperature", "TEMPERATURE", false).value(),
                source.loadPropertyAsDouble("model.top.p", "TOP_P", false).value(),
                source.loadPropertyAsFlag("model.logging.enabled", "LOG_MODEL_OUTPUT").value(),
                source.loadPropertyAsFlag("thinking.output.enabled", "OUTPUT_THINKING").value(),
                source.loadPropertyAsString("gemini.thinking.level", "GEMINI_THINKING_LEVEL", false).value(),
                Duration.ofSeconds(requirePositive(REQUEST_TIMEOUT_VARIABLE,
                        source.loadPropertyAsInteger("model.request.timeout.seconds", REQUEST_TIMEOUT_VARIABLE, false).value())),
                new Google(
                        source.loadPropertyAsEnum("google.api.provider", "GOOGLE_API_PROVIDER", GoogleApiProvider.class).value(),
                        source.loadPropertyAsString("google.api.token", "GOOGLE_API_KEY", true).value(),
                        source.loadPropertyAsString("google.project", "GOOGLE_PROJECT", false).value(),
                        source.loadPropertyAsString("google.location", "GOOGLE_LOCATION", false).value()),
                new OpenAi(
                        source.loadPropertyAsString("openai.api.key", "OPENAI_API_KEY", true).value(),
                        source.loadPropertyAsString("openai.endpoint", "OPENAI_ENDPOINT", true).value()),
                new Groq(
                        source.loadPropertyAsString("groq.api.key", "GROQ_API_KEY", true).value(),
                        source.loadPropertyAsString("groq.endpoint", "GROQ_ENDPOINT", true).value()),
                new Anthropic(
                        source.loadPropertyAsEnum("anthropic.api.provider", "ANTHROPIC_API_PROVIDER", AnthropicApiProvider.class).value(),
                        source.loadPropertyAsString("anthropic.api.key", "ANTHROPIC_API_KEY", true).value(),
                        source.loadPropertyAsString("anthropic.endpoint", "ANTHROPIC_ENDPOINT", true).value(),
                        source.loadPropertyAsFlag("anthropic.thinking.enabled", "ANTHROPIC_THINKING_ENABLED").value(),
                        source.loadPropertyAsEnum("anthropic.thinking.effort", "ANTHROPIC_THINKING_EFFORT", AnthropicEffort.class).value()),
                hCompany,
                qwen);
    }
}
