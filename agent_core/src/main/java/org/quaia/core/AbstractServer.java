// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import io.avaje.inject.BeanScope;
import io.avaje.inject.Lazy;
import io.javalin.Javalin;
import io.javalin.community.ssl.TlsConfig;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.InboundCredentialCheck.Refusal;
import org.quaia.core.InboundCredentialCheck.Settings;
import org.quaia.core.a2a.AgentExecutionResource;

import java.util.Optional;

import static io.avaje.inject.Lazy.Kind.PROVIDER;
import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.HttpStatus.UNAUTHORIZED;
import static org.quaia.core.JavalinAppFactory.TEXT_REQUEST_MAX_BYTES;
import static org.quaia.core.clients.HttpCalls.BEARER_SCHEME;

/**
 * Base class for agent servers. Bootstraps the application DI container and provides
 * common server initialization logic.
 */
// Lazy, so that a service which hosts no agent can use the shared beans without an agent executor and card.
@Lazy(PROVIDER)
@Singleton
public class AbstractServer {
    private static final Logger LOG = LoggerFactory.getLogger(AbstractServer.class);
    private static final String MAIN_PATH = "/";
    private static final String AGENT_CARD_PATH = "/.well-known/agent-card.json";
    private static final String SOURCE_PATH = "/source";
    private static final String TLS_CERT_SETTING = "agent.tls.cert (AGENT_TLS_CERT)";
    private static final String TLS_KEY_SETTING = "agent.tls.key (AGENT_TLS_KEY)";

    private final AgentConfig agentConfig;
    private final AgentExecutionResource agentExecutionResource;

    @Inject
    public AbstractServer(AgentExecutionResource agentExecutionResource, AgentConfig agentConfig) {
        this.agentExecutionResource = agentExecutionResource;
        this.agentConfig = agentConfig;
    }

    /**
     * The application scope of a service's main class, closed by the JVM's shutdown hook: the server keeps serving after its start
     * returns, and closing the scope would shut down the beans it owns, such as the OpenTelemetry SDK.
     */
    public static @NotNull BeanScope launch() {
        return BeanScope.builder().shutdownHook(true).build();
    }

    /** Starts the agent server of the application scope, as an agent's main class does. */
    public static void run() {
        launch().get(AbstractServer.class).start();
    }

    public Javalin start() {
        int port = agentConfig.getStartPort();
        String host = agentConfig.getHost();
        Optional<String> authToken = agentConfig.getAuthToken();
        if (authToken.isEmpty()) {
            LOG.warn("No agent auth token configured (agent.auth.token / AGENT_AUTH_TOKEN); the main endpoint accepts "
                    + "unauthenticated requests. Configure a token for any non-local deployment.");
        }

        var credentialCheck = new InboundCredentialCheck(new Settings(AUTHORIZATION, BEARER_SCHEME, authToken.orElse(null), null,
                new Refusal(UNAUTHORIZED, null)));
        var tls = TlsIdentity.of(agentConfig.getTlsCert(), agentConfig.getTlsKey(), TLS_CERT_SETTING, TLS_KEY_SETTING)
                .map(identity -> identity.requireCurrentAndStrong(TLS_CERT_SETTING));
        Javalin configured = JavalinAppFactory.create(config -> {
            config.http.maxRequestSize = TEXT_REQUEST_MAX_BYTES;
            // The agent-card discovery endpoint stays public; only the high-privilege main endpoint is guarded.
            config.routes.before(MAIN_PATH, credentialCheck);
            config.routes.post(MAIN_PATH, agentExecutionResource::handle);
            config.routes.get(AGENT_CARD_PATH, agentExecutionResource::getAgentCard);
            agentConfig.getSourceUrl().ifPresent(sourceUrl -> config.routes.get(SOURCE_PATH,
                    context -> context.json(SourceOffer.of(agentExecutionResource.agentCard().name(), sourceUrl))));
            // Only TLS 1.3, and no plain-HTTP listener, so that the bearer token never travels in plain text.
            tls.ifPresent(identity -> config.registerPlugin(identity.sslPlugin(host, port, TlsConfig.MODERN)));
        });
        Javalin app = tls.isPresent() ? configured.start() : configured.start(host, port);

        LOG.info("Agent server started on {}:{} (TLS {})", host, port, tls.isPresent() ? "1.3 only" : "off");
        return app;
    }

    /** The offer of the Corresponding Source to users interacting with a service over the network (AGPL-3.0 section 13). */
    public record SourceOffer(@NotNull String name, @NotNull String copyright, @NotNull String license, @NotNull String licenseUrl,
                              @NotNull String sourceUrl) {
        private static final String COPYRIGHT = "Copyright (C) 2025-2026 Taras Paruta";
        private static final String LICENSE = "AGPL-3.0-only";
        private static final String LICENSE_URL = "https://www.gnu.org/licenses/agpl-3.0.html";

        public static @NotNull SourceOffer of(@NotNull String serviceName, @NotNull String sourceUrl) {
            return new SourceOffer(serviceName, COPYRIGHT, LICENSE, LICENSE_URL, sourceUrl);
        }
    }
}