// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a.client;

import org.junit.jupiter.api.Test;
import org.quaia.core.a2a.client.PinnedTlsClients.PinningTrustManager;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PinnedTlsClientsTest {
    private static final String HOST = "127.0.0.1";

    private static String pem(String name) throws IOException {
        try (InputStream stream = Objects.requireNonNull(PinnedTlsClientsTest.class.getResourceAsStream("/tls/" + name), name)) {
            return new String(stream.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static X509Certificate certificate(String name) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem(name).getBytes(StandardCharsets.US_ASCII)));
    }

    private static SSLEngine engineFor(String host) {
        var engine = mock(SSLEngine.class);
        when(engine.getPeerHost()).thenReturn(host);
        return engine;
    }

    @Test
    void apply_shouldUseTheDefaultTrust_forAHostThatIsNotPinned() throws Exception {
        var clients = new PinnedTlsClients(pem("server.crt"), Set.of(HOST));

        try (var client = clients.apply("https://agent.example:443")) {
            assertThat(client.sslContext()).isSameAs(SSLContext.getDefault());
            assertThat(client.sslParameters().getProtocols()).isNotEqualTo(new String[]{"TLSv1.3"});
        }
    }

    @Test
    void apply_shouldPinAHost_whateverTheCaseOfItsNameInTheSettingAndTheUrl() throws Exception {
        var clients = new PinnedTlsClients(pem("server.crt"), Set.of("LocalHost"));

        try (var client = clients.apply("https://LOCALHOST:443")) {
            assertThat(client.sslParameters().getProtocols()).containsExactly("TLSv1.3");
            assertThat(client.sslContext()).isNotSameAs(SSLContext.getDefault());
        }
    }

    @Test
    void apply_shouldSpeakOnlyTls13_toAPinnedHost() throws IOException {
        var clients = new PinnedTlsClients(pem("server.crt"), Set.of(HOST));

        try (var client = clients.apply("https://127.0.0.1:443")) {
            assertThat(client.sslParameters().getProtocols()).containsExactly("TLSv1.3");
        }
    }

    @Test
    void apply_shouldRefuse_plainHttpToAPinnedHost() throws IOException {
        var clients = new PinnedTlsClients(pem("server.crt"), Set.of(HOST));

        assertThatThrownBy(() -> clients.apply("http://127.0.0.1:443")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only over TLS");
    }

    @Test
    void constructor_shouldRefuse_pinnedHostsWithoutACertificate() {
        assertThatThrownBy(() -> new PinnedTlsClients("", Set.of(HOST))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void constructor_shouldRefuse_aPinnedCertificateThatIsNoPemCertificate() {
        assertThatThrownBy(() -> new PinnedTlsClients("not a certificate", Set.of(HOST))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no readable PEM certificate");
    }

    @Test
    void constructor_shouldAcceptNoHostsWithoutACertificate() {
        assertThatCode(() -> new PinnedTlsClients(null, Set.of()).apply("http://agent:8001")).doesNotThrowAnyException();
    }

    @Test
    void trustManager_shouldAcceptThePinnedCertificate_forAHostItNames() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));

        assertThatCode(() -> trust.checkServerTrusted(new X509Certificate[]{certificate("server.crt")}, "EC", engineFor(HOST)))
                .doesNotThrowAnyException();
    }

    @Test
    void trustManager_shouldAcceptThePinnedCertificate_forTheAddressOfAConnectedSocket() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));
        var socket = mock(Socket.class);
        when(socket.getInetAddress()).thenReturn(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));

        assertThatCode(() -> trust.checkServerTrusted(new X509Certificate[]{certificate("server.crt")}, "EC", socket))
                .doesNotThrowAnyException();
    }

    @Test
    void trustManager_shouldRefuse_thePinnedCertificate_whenItNamesNoHostAtAll() throws Exception {
        var pinned = certificate("server.crt");
        var withoutNames = mock(X509Certificate.class);
        when(withoutNames.getEncoded()).thenReturn(pinned.getEncoded());
        when(withoutNames.getSubjectAlternativeNames()).thenReturn(null);
        var trust = new PinningTrustManager(pinned);

        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[]{withoutNames}, "EC", engineFor(HOST)))
                .isInstanceOf(CertificateException.class).hasMessageContaining("does not name the host " + HOST);
    }

    @Test
    void trustManager_shouldRefuse_anotherCertificate() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));

        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[]{certificate("other.crt")}, "EC", engineFor(HOST)))
                .isInstanceOf(CertificateException.class).hasMessageContaining("other than the pinned");
    }

    @Test
    void trustManager_shouldRefuse_thePinnedCertificate_forAHostItDoesNotName() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));

        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[]{certificate("server.crt")}, "EC", engineFor("10.0.0.9")))
                .isInstanceOf(CertificateException.class).hasMessageContaining("10.0.0.9");
    }

    @Test
    void trustManager_shouldRefuse_aPinnedCertificateOutsideItsValidity() throws Exception {
        var trust = new PinningTrustManager(certificate("expired.crt"));

        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[]{certificate("expired.crt")}, "EC", engineFor(HOST)))
                .isInstanceOf(CertificateException.class);
    }

    @Test
    void trustManager_shouldRefuse_anEmptyChain() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));

        assertThatThrownBy(() -> trust.checkServerTrusted(new X509Certificate[0], "EC", engineFor(HOST)))
                .isInstanceOf(CertificateException.class).hasMessageContaining("other than the pinned");
    }

    @Test
    void trustManager_shouldRefuse_thePinnedCertificate_whenTheHostIsUnknown() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));
        var chain = new X509Certificate[]{certificate("server.crt")};

        assertThatThrownBy(() -> trust.checkServerTrusted(chain, "EC")).isInstanceOf(CertificateException.class)
                .hasMessageContaining("does not name the host null");
        assertThatThrownBy(() -> trust.checkServerTrusted(chain, "EC", (Socket) null)).isInstanceOf(CertificateException.class)
                .hasMessageContaining("does not name the host null");
        assertThatThrownBy(() -> trust.checkServerTrusted(chain, "EC", (SSLEngine) null)).isInstanceOf(CertificateException.class)
                .hasMessageContaining("does not name the host null");
    }

    @Test
    void trustManager_shouldTrustNoClients() throws Exception {
        var trust = new PinningTrustManager(certificate("server.crt"));
        var chain = new X509Certificate[]{certificate("server.crt")};

        assertThatThrownBy(() -> trust.checkClientTrusted(chain, "EC")).isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> trust.checkClientTrusted(chain, "EC", mock(SSLEngine.class))).isInstanceOf(CertificateException.class);
        assertThatThrownBy(() -> trust.checkClientTrusted(chain, "EC", (Socket) null)).isInstanceOf(CertificateException.class);
        assertThat(trust.getAcceptedIssuers()).containsExactly(certificate("server.crt"));
    }
}
