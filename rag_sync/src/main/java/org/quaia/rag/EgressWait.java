// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.config.TestManagementSettings.TestManagementSystem;
import org.quaia.core.dto.SyncSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Optional;

/**
 * Waits until the sync job reaches the source system, because a new Cloud Run instance with Direct VPC egress through Cloud NAT can need
 * 30 seconds or more before its first outbound connection opens, longer than the retries of the source's clients last.
 */
@Singleton
public class EgressWait {
    private static final Logger LOG = LoggerFactory.getLogger(EgressWait.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration PAUSE = Duration.ofSeconds(2);
    private static final int HTTPS_PORT = 443;
    private static final int HTTP_PORT = 80;

    private final RagSyncConfig config;
    private final Connector connector;
    private final Sleeper sleeper;
    private final InstantSource clock;

    /** Opens a TCP connection to the address within the timeout, or throws. */
    @FunctionalInterface
    interface Connector {
        void connect(@NotNull InetSocketAddress address, @NotNull Duration timeout) throws IOException;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(@NotNull Duration duration) throws InterruptedException;
    }

    @Inject
    public EgressWait(@NotNull RagSyncConfig config) {
        this(config, EgressWait::openAndClose, duration -> Thread.sleep(duration), InstantSource.system());
    }

    EgressWait(@NotNull RagSyncConfig config, @NotNull Connector connector, @NotNull Sleeper sleeper, @NotNull InstantSource clock) {
        this.config = config;
        this.connector = connector;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    /**
     * Returns once a TCP connection to the source's endpoint opens, or when the wait is over, leaving the failure to the sync's own calls;
     * returns at once for a source without a configured endpoint or a wait of zero.
     */
    public void awaitSource(@NotNull SyncSource source) throws InterruptedException {
        var maxWait = config.getEgressWait();
        var endpoint = endpointOf(source);
        if (maxWait.isZero() || endpoint.isEmpty()) {
            return;
        }
        var address = endpoint.get();
        var deadline = clock.instant().plus(maxWait);
        var attempts = 0;
        while (true) {
            attempts++;
            try {
                connector.connect(address, CONNECT_TIMEOUT);
                if (attempts > 1) {
                    LOG.info("Reached {}:{} after {} attempts", address.getHostString(), address.getPort(), attempts);
                }
                return;
            } catch (IOException e) {
                if (!clock.instant().plus(PAUSE).isBefore(deadline)) {
                    LOG.warn("Could not reach {}:{} within {} s; the sync starts anyway: {}", address.getHostString(), address.getPort(),
                            maxWait.toSeconds(), e.getMessage());
                    return;
                }
                sleeper.sleep(PAUSE);
            }
        }
    }

    private Optional<InetSocketAddress> endpointOf(SyncSource source) {
        var url = switch (source) {
            case JIRA -> config.jira().url();
            case CONFLUENCE -> config.confluence().url();
            case SHAREPOINT -> Optional.of(config.sharePoint().graphBaseUrl());
            case TEST_CASES -> config.testManagement().system() == TestManagementSystem.XRAY
                    ? config.testManagement().xrayBaseUrl()
                    : config.testManagement().zephyrBaseUrl();
        };
        return url.filter(value -> !value.isBlank()).map(URI::create).filter(uri -> uri.getHost() != null)
                .map(uri -> InetSocketAddress.createUnresolved(uri.getHost(), portOf(uri)));
    }

    private static int portOf(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "http".equalsIgnoreCase(uri.getScheme()) ? HTTP_PORT : HTTPS_PORT;
    }

    private static void openAndClose(InetSocketAddress address, Duration timeout) throws IOException {
        // The probe only opens and closes a TCP connection and sends no data, so there is nothing to encrypt.
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(address.getHostString(), address.getPort()), (int) timeout.toMillis());
        }
    }
}
