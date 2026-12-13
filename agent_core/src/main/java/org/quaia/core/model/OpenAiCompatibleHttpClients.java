// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import org.jetbrains.annotations.NotNull;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.net.http.HttpClient.Version.HTTP_2;

/**
 * HTTP clients for OpenAI-compatible endpoints. A cleartext endpoint is spoken to in HTTP/1.1, because the JDK client's h2c upgrade
 * request makes uvicorn-based servers such as vLLM drop the request body and answer 400.
 */
public final class OpenAiCompatibleHttpClients {
    private static final String CLEARTEXT_SCHEME = "http";

    private OpenAiCompatibleHttpClients() {
    }

    /** HTTP/1.1 for an {@code http://} endpoint, and the JDK default of HTTP/2, negotiated through TLS, for any other. */
    public static @NotNull Version httpVersionFor(@NotNull String endpoint) {
        var scheme = URI.create(endpoint.trim()).getScheme();
        return CLEARTEXT_SCHEME.equalsIgnoreCase(scheme) ? HTTP_1_1 : HTTP_2;
    }

    public static @NotNull JdkHttpClientBuilder httpClientBuilderFor(@NotNull String endpoint) {
        return JdkHttpClient.builder().httpClientBuilder(HttpClient.newBuilder().version(httpVersionFor(endpoint)));
    }
}
