// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.extension.Extension;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.jetbrains.annotations.NotNull;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

/**
 * A recording test double of an external HTTP system on its own WireMock server, started on a free port when it is created. Its
 * responses use WireMock's response templating, so that an answer can echo the request.
 */
public abstract class WireMockDouble implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String REDIRECTED_PREFIX = "/redirected";
    private static final String LOCAL_HOST = "localhost";
    private static final String OTHER_ORIGIN_HOST = "127.0.0.1";
    private static final int FOUND = 302;

    protected final WireMockServer server;
    private String answerHost = LOCAL_HOST;
    private String otherOriginHost = OTHER_ORIGIN_HOST;

    /** Starts the double with the extensions that compute the answers its stubs name. */
    protected WireMockDouble(@NotNull Extension... extensions) {
        this(wireMockConfig().dynamicPort().globalTemplating(true), extensions);
    }

    /** Starts the double on the port, for a caller that finds the system by a fixed port range, with the extensions of its stubs. */
    protected WireMockDouble(int port, @NotNull Extension... extensions) {
        this(wireMockConfig().port(port).globalTemplating(true), extensions);
    }

    /** Starts the double with a server configuration of its own, without the response templating of the other constructors. */
    protected WireMockDouble(@NotNull WireMockConfiguration configuration, @NotNull Extension... extensions) {
        server = new WireMockServer(configuration.extensions(extensions));
        server.start();
    }

    public @NotNull String baseUrl() {
        return server.baseUrl();
    }

    /**
     * Makes the URLs the double hands out from now on name the host its callers reach it under, and its redirects to another origin the
     * other host, for callers in containers to which {@code localhost} is their own.
     */
    public void answerAs(@NotNull String host, @NotNull String otherHost) {
        answerHost = host;
        otherOriginHost = otherHost;
    }

    /** Forgets every request received so far and keeps the stubs. */
    public void resetRequests() {
        server.resetRequests();
    }

    @Override
    public void close() {
        server.stop();
    }

    /** The base URL of the double under the host its callers reach it under. */
    protected @NotNull String answerBaseUrl() {
        return "http://%s:%d".formatted(answerHost, server.port());
    }

    /** The requests that followed a download's redirect to the other origin, in the order they arrived. */
    public @NotNull List<LoggedRequest> redirectedFetches() {
        return requests(getRequestedFor(urlPathMatching("%s/.+".formatted(REDIRECTED_PREFIX))));
    }

    protected @NotNull List<LoggedRequest> requests(@NotNull RequestPatternBuilder pattern) {
        return server.findAll(pattern);
    }

    /**
     * Answers a GET of the path with a 302 to a pre-signed URL on another origin of the same server ({@code 127.0.0.1} instead of the
     * base URL's {@code localhost}), which serves the content, as the real download endpoints do.
     */
    protected void serveRedirected(@NotNull String path, @NotNull ResponseDefinitionBuilder content) {
        var target = "%s%s".formatted(REDIRECTED_PREFIX, path);
        var location = "http://%s:%d%s?sig=smoke".formatted(otherOriginHost, server.port(), target);
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(FOUND).withHeader("Location", location)));
        server.stubFor(get(urlPathEqualTo(target)).willReturn(content));
    }

    protected static @NotNull JsonNode bodyOf(@NotNull LoggedRequest request) {
        return readJson(request.getBodyAsString());
    }

    protected static @NotNull JsonNode readJson(@NotNull String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The double received a body that is no JSON: %s".formatted(json), e);
        }
    }
}
