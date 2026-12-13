// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import org.junit.jupiter.api.Test;
import org.quaia.core.dto.SyncSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.TestAgentConfigs.environment;

class EgressWaitTest {
    private static final Instant START = Instant.parse("2026-11-30T12:00:00Z");

    private final List<String> attempts = new ArrayList<>();
    private Instant now = START;
    private int failuresLeft;

    @Test
    void awaitSource_shouldConnectOnce_whenTheSourceAnswersAtOnce() throws Exception {
        egressWait(Map.of("ZEPHYR_BASE_URL", "https://zephyr.example.com/v2")).awaitSource(SyncSource.TEST_CASES);

        assertThat(attempts).containsExactly("zephyr.example.com:443");
        assertThat(now).isEqualTo(START);
    }

    @Test
    void awaitSource_shouldRetryUntilTheSourceAnswers_whenTheFirstConnectionsFail() throws Exception {
        failuresLeft = 3;

        egressWait(Map.of("JIRA_URL", "https://jira.example.com")).awaitSource(SyncSource.JIRA);

        assertThat(attempts).hasSize(4).containsOnly("jira.example.com:443");
        assertThat(now).isEqualTo(START.plusSeconds(6));
    }

    @Test
    void awaitSource_shouldGiveUpAtTheWaitLimit_andLeaveTheFailureToTheSync() throws Exception {
        failuresLeft = Integer.MAX_VALUE;

        egressWait(Map.of("JIRA_URL", "https://jira.example.com", "RAG_SYNC_EGRESS_WAIT_SECONDS", "10")).awaitSource(SyncSource.JIRA);

        assertThat(attempts).hasSize(5);
        assertThat(now).isEqualTo(START.plusSeconds(8));
    }

    @Test
    void awaitSource_shouldProbeTheConfiguredSystemOfEachSource() throws Exception {
        var egressWait = egressWait(Map.of("TEST_MANAGEMENT_SYSTEM", "XRAY", "XRAY_BASE_URL", "http://xray.example.com:8080",
                "CONFLUENCE_URL", "https://wiki.example.com/wiki", "SHAREPOINT_GRAPH_BASE_URL", "https://graph.example.com/v1.0"));

        egressWait.awaitSource(SyncSource.TEST_CASES);
        egressWait.awaitSource(SyncSource.CONFLUENCE);
        egressWait.awaitSource(SyncSource.SHAREPOINT);

        assertThat(attempts).containsExactly("xray.example.com:8080", "wiki.example.com:443", "graph.example.com:443");
    }

    @Test
    void awaitSource_shouldNotWait_whenTheSourceHasNoEndpointOrTheWaitIsZero() throws Exception {
        failuresLeft = Integer.MAX_VALUE;

        egressWait(Map.of()).awaitSource(SyncSource.JIRA);
        egressWait(Map.of("JIRA_URL", "https://jira.example.com", "RAG_SYNC_EGRESS_WAIT_SECONDS", "0")).awaitSource(SyncSource.JIRA);

        assertThat(attempts).isEmpty();
    }

    private EgressWait egressWait(Map<String, String> variables) {
        return new EgressWait(new RagSyncConfig(environment(variables)), this::connect, duration -> now = now.plus(duration),
                () -> now);
    }

    private void connect(InetSocketAddress address, Duration timeout) throws IOException {
        attempts.add("%s:%d".formatted(address.getHostString(), address.getPort()));
        if (failuresLeft > 0) {
            failuresLeft--;
            throw new ConnectException("connect timed out");
        }
    }
}
