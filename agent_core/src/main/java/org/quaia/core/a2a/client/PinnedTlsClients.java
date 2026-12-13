// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a.client;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpVersionFor;

/**
 * The HTTP clients of {@link A2aAgentClient}: for the pinned hosts a client that speaks only TLS 1.3 and accepts exactly the pinned
 * certificate, for every other host the JDK's default trust. A plain-HTTP URL of a pinned host is refused.
 */
public final class PinnedTlsClients implements Function<String, HttpClient> {
    private static final String TLS_1_3 = "TLSv1.3";
    private static final String HTTPS = "https";
    private static final int SUBJECT_ALTERNATIVE_DNS_NAME = 2;
    private static final int SUBJECT_ALTERNATIVE_IP_ADDRESS = 7;

    private final Set<String> pinnedHosts;
    private final @Nullable SSLContext pinnedContext;

    /**
     * Clients that pin the PEM certificate for the hosts; with no hosts every client uses the default trust.
     *
     * @throws IllegalStateException when hosts are given without a readable certificate
     */
    public PinnedTlsClients(@Nullable String certificatePem, @NotNull Set<String> pinnedHosts) {
        this.pinnedHosts = Set.copyOf(pinnedHosts.stream().map(host -> host.toLowerCase(Locale.ROOT)).toList());
        if (this.pinnedHosts.isEmpty()) {
            this.pinnedContext = null;
            return;
        }
        if (certificatePem == null || certificatePem.isBlank()) {
            throw new IllegalStateException("Pinned hosts %s are configured without a pinned certificate".formatted(this.pinnedHosts));
        }
        this.pinnedContext = contextPinning(certificate(certificatePem));
    }

    @Override
    public @NotNull HttpClient apply(@NotNull String url) {
        var uri = URI.create(url);
        var host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (pinnedContext == null || !pinnedHosts.contains(host)) {
            return HttpClient.newBuilder().version(httpVersionFor(url)).build();
        }
        if (!HTTPS.equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("The host %s is reached only over TLS, but the URL is %s".formatted(host, url));
        }
        var parameters = new SSLParameters();
        parameters.setProtocols(new String[]{TLS_1_3});
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(pinnedContext).sslParameters(parameters).build();
    }

    private static X509Certificate certificate(String pem) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException | ClassCastException e) {
            throw new IllegalStateException("The pinned certificate is no readable PEM certificate", e);
        }
    }

    private static SSLContext contextPinning(X509Certificate pinned) {
        try {
            var context = SSLContext.getInstance(TLS_1_3);
            context.init(null, new PinningTrustManager[]{new PinningTrustManager(pinned)}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("No TLS 1.3 context could be created for the pinned certificate", e);
        }
    }

    /** Trusts a server only when it presents exactly the pinned certificate, within its validity period, for the host it was asked. */
    static final class PinningTrustManager extends X509ExtendedTrustManager {
        private final X509Certificate pinned;
        private final byte[] pinnedFingerprint;

        PinningTrustManager(@NotNull X509Certificate pinned) {
            this.pinned = pinned;
            this.pinnedFingerprint = fingerprint(pinned);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            check(chain, engine == null ? null : engine.getPeerHost());
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            check(chain, socket == null || socket.getInetAddress() == null ? null : socket.getInetAddress().getHostAddress());
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            check(chain, null);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("The pinned client trusts no client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("The pinned client trusts no client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("The pinned client trusts no client certificates");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[]{pinned};
        }

        private void check(X509Certificate[] chain, @Nullable String host) throws CertificateException {
            if (chain == null || chain.length == 0 || !MessageDigest.isEqual(fingerprint(chain[0]), pinnedFingerprint)) {
                throw new CertificateException("The server presented a certificate other than the pinned one");
            }
            chain[0].checkValidity();
            if (host == null || !namesHost(chain[0], host)) {
                throw new CertificateException("The pinned certificate does not name the host %s".formatted(host));
            }
        }

        private static boolean namesHost(X509Certificate certificate, String host) throws CertificateParsingException {
            Collection<List<?>> names = certificate.getSubjectAlternativeNames();
            if (names == null) {
                return false;
            }
            return names.stream().anyMatch(name -> {
                var type = (Integer) name.get(0);
                var value = String.valueOf(name.get(1));
                return (type == SUBJECT_ALTERNATIVE_DNS_NAME || type == SUBJECT_ALTERNATIVE_IP_ADDRESS) && value.equalsIgnoreCase(host);
            });
        }

        private static byte[] fingerprint(X509Certificate certificate) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("The certificate cannot be fingerprinted", e);
            }
        }
    }
}
