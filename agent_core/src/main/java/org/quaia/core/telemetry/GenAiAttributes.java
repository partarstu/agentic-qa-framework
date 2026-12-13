// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.telemetry;

import io.opentelemetry.api.common.AttributeKey;
import org.quaia.core.model.ModelFactory.ProviderRoute;

/**
 * The OpenTelemetry semantic-convention attribute keys of the GenAI metrics this agent records. They are defined here
 * rather than taken from the incubating semantic-conventions artifact, whose coordinates and constants still change
 * between releases.
 */
public final class GenAiAttributes {

    /** What was done: the sub-agent operation of a call, e.g. {@code execute_test_step}, or {@code invoke_agent} for a task's usage. */
    public static final AttributeKey<String> OPERATION_NAME = AttributeKey.stringKey("gen_ai.operation.name");
    /** The agent whose task spent the tokens. */
    public static final AttributeKey<String> AGENT_NAME = AttributeKey.stringKey("gen_ai.agent.name");
    /** The operation of the task the tokens were spent in: {@code main} for the agent itself, otherwise the sub-agent's name. */
    public static final AttributeKey<String> AGENT_OPERATION = AttributeKey.stringKey("quaia.operation");
    /** The provider serving the model, e.g. {@code gcp.gen_ai} or {@code anthropic}. */
    public static final AttributeKey<String> PROVIDER_NAME = AttributeKey.stringKey("gen_ai.provider.name");
    /** The model the request asked for. */
    public static final AttributeKey<String> REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");
    /** The model the response reports, which may differ from the requested one. */
    public static final AttributeKey<String> RESPONSE_MODEL = AttributeKey.stringKey("gen_ai.response.model");
    /** {@code input}, {@code output}, {@code cache_read} or {@code cache_creation}. */
    public static final AttributeKey<String> TOKEN_TYPE = AttributeKey.stringKey("gen_ai.token.type");
    /** Host of the endpoint the request went to. */
    public static final AttributeKey<String> SERVER_ADDRESS = AttributeKey.stringKey("server.address");

    public static final String TOKEN_TYPE_INPUT = "input";
    public static final String TOKEN_TYPE_OUTPUT = "output";
    public static final String TOKEN_TYPE_CACHE_READ = "cache_read";
    public static final String TOKEN_TYPE_CACHE_CREATION = "cache_creation";

    private GenAiAttributes() {
    }

    /**
     * The semantic-convention name of a provider: {@code gcp.gen_ai} or {@code gcp.vertex_ai} for Google depending on the
     * configured API, and their own name for the self-hosted providers, which have no registered one.
     */
    public static String providerName(ProviderRoute route, boolean servedByVertexAi) {
        return switch (route) {
            case GEMINI_API, GEMINI_VERTEX_AI -> servedByVertexAi ? "gcp.vertex_ai" : "gcp.gen_ai";
            case OPENAI_API -> "openai";
            case CLAUDE -> servedByVertexAi ? "gcp.vertex_ai" : "anthropic";
            case GROQ_API -> "groq";
            case HCOMPANY_ENDPOINT -> "hcompany";
            case QWEN_ENDPOINT -> "qwen";
        };
    }
}
