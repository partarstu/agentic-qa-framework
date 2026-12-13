// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.core.TlsIdentity;
import org.quaia.core.a2a.client.A2aAgentClient;
import org.quaia.core.a2a.client.A2aAgentClient.AgentStream.FollowedTask;
import org.quaia.core.a2a.client.PinnedTlsClients;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.integration.A2aAgentDouble.completedWith;
import static org.quaia.core.integration.A2aAgentDouble.textArtifactUpdate;

/**
 * The orchestrator's A2A client with a pinned certificate: it completes a task with an agent that serves exactly that
 * certificate over TLS, and refuses an agent that serves another certificate or plain HTTP.
 */
@Tag("integration")
class PinnedTlsA2aIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PASSWORD = "integration-test";
    private static final A2aAgentDouble.CardInfo CARD = new A2aAgentDouble.CardInfo("UI Test Execution Agent", "Runs UI tests", "1.0.0",
            List.of());

    @TempDir
    Path directory;

    @Test
    void pinnedClient_shouldCompleteATask_withAnAgentServingThePinnedCertificate() throws Exception {
        try (var agent = A2aAgentDouble.overTls(keystore("server"), PASSWORD, CARD)) {
            agent.answerWith(completedWith(textArtifactUpdate("result", "done")));
            var client = new A2aAgentClient(new PinnedTlsClients(pem("server.crt"), Set.of("localhost")));

            var card = client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT);
            try (var stream = client.send(card, message(), Map.of())) {
                var task = stream.follow(TIMEOUT, InstantSource.system(), _ -> {
                });

                assertThat(agent.interfaceUrl()).startsWith("https://localhost:");
                assertThat(task.end()).isNotEqualTo(FollowedTask.End.DEADLINE_PASSED);
                assertThat(Objects.requireNonNull(task.status()).state()).isEqualTo(TASK_STATE_COMPLETED);
            }
        }
    }

    @Test
    void pinnedClient_shouldRefuse_anAgentServingAnotherCertificate() throws Exception {
        try (var agent = A2aAgentDouble.overTls(keystore("other"), PASSWORD, CARD)) {
            var client = new A2aAgentClient(new PinnedTlsClients(pem("server.crt"), Set.of("localhost")));

            assertThatThrownBy(() -> client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT)).isNotNull();
            assertThat(agent.sentMessages()).isEmpty();
        }
    }

    @Test
    void pinnedClient_shouldRefuse_plainHttpToAPinnedHost() throws Exception {
        try (var agent = new A2aAgentDouble()) {
            var client = new A2aAgentClient(new PinnedTlsClients(pem("server.crt"), Set.of("localhost")));

            assertThatThrownBy(() -> client.fetchCard(agent.interfaceUrl(), Map.of(), TIMEOUT)).isNotNull();
            assertThat(agent.cardHeaderValues("Accept")).isEmpty();
        }
    }

    private Path keystore(String name) throws Exception {
        var identity = TlsIdentity.of(Optional.of(pem(name + ".crt")), Optional.of(pem(name + ".key")), "certificate", "key")
                .orElseThrow();
        var keyBody = identity.privateKeyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        var privateKey = KeyFactory.getInstance(identity.certificate().getPublicKey().getAlgorithm())
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyBody)));
        var keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("agent", privateKey, PASSWORD.toCharArray(), new Certificate[]{identity.certificate()});
        var file = directory.resolve(name + ".p12");
        try (OutputStream out = Files.newOutputStream(file)) {
            keyStore.store(out, PASSWORD.toCharArray());
        }
        return file;
    }

    private static String pem(String name) throws IOException {
        try (InputStream stream = Objects.requireNonNull(PinnedTlsA2aIntegrationTest.class.getResourceAsStream("/tls/" + name), name)) {
            return new String(stream.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static Message message() {
        return Message.builder().role(Message.Role.ROLE_USER).messageId(UUID.randomUUID().toString()).parts(new TextPart("Run TC-1"))
                .build();
    }
}
