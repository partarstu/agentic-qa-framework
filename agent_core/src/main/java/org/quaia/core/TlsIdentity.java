// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import io.javalin.community.ssl.SslPlugin;
import io.javalin.community.ssl.TlsConfig;
import org.jetbrains.annotations.NotNull;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A server's TLS certificate and private key (PEM contents), checked when it is loaded: both or neither must be configured, both must be
 * readable, and the key must belong to the certificate.
 */
public record TlsIdentity(@NotNull X509Certificate certificate, @NotNull String certificatePem, @NotNull String privateKeyPem) {
    private static final int MIN_RSA_KEY_BITS = 3072;
    private static final Pattern PKCS8_PEM = Pattern.compile("-----BEGIN PRIVATE KEY-----(.+?)-----END PRIVATE KEY-----", Pattern.DOTALL);
    private static final byte[] PAIR_PROBE = "tls-identity-pair-check".getBytes(StandardCharsets.UTF_8);

    /**
     * The identity from a certificate and a key setting, or none when neither is configured.
     *
     * @throws IllegalStateException naming the settings when only one is configured, one cannot be read or the two do not match
     */
    public static @NotNull Optional<TlsIdentity> of(@NotNull Optional<String> certificatePem, @NotNull Optional<String> privateKeyPem,
                                                    @NotNull String certificateSetting, @NotNull String keySetting) {
        if (certificatePem.isPresent() != privateKeyPem.isPresent()) {
            throw new IllegalStateException("%s and %s must be set together".formatted(certificateSetting, keySetting));
        }
        if (certificatePem.isEmpty()) {
            return Optional.empty();
        }
        var certificate = certificate(certificatePem.get(), certificateSetting);
        var privateKey = privateKey(privateKeyPem.get(), certificate.getPublicKey().getAlgorithm(), keySetting);
        if (!belongsTogether(certificate, privateKey)) {
            throw new IllegalStateException("The key of %s does not belong to the certificate of %s".formatted(keySetting,
                    certificateSetting));
        }
        return Optional.of(new TlsIdentity(certificate, certificatePem.get(), privateKeyPem.get()));
    }

    /**
     * Refuses a certificate outside its validity period and an RSA key shorter than 3072 bits.
     *
     * @throws IllegalStateException naming the setting and the problem
     */
    public @NotNull TlsIdentity requireCurrentAndStrong(@NotNull String certificateSetting) {
        try {
            certificate.checkValidity();
        } catch (CertificateExpiredException | CertificateNotYetValidException e) {
            throw new IllegalStateException("The certificate of %s is outside its validity period: %s".formatted(certificateSetting,
                    e.getMessage()), e);
        }
        if (certificate.getPublicKey() instanceof RSAKey rsaKey && rsaKey.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
            throw new IllegalStateException("The RSA key of %s has %d bits; at least %d are required".formatted(certificateSetting,
                    rsaKey.getModulus().bitLength(), MIN_RSA_KEY_BITS));
        }
        return this;
    }

    /** The Javalin plugin that serves this identity on the port, with no plain-HTTP listener; {@code tlsConfig} sets the protocols. */
    public @NotNull SslPlugin sslPlugin(@NotNull String host, int port, @NotNull TlsConfig tlsConfig) {
        return new SslPlugin(ssl -> {
            ssl.pemFromString(certificatePem, privateKeyPem);
            ssl.insecure = false;
            ssl.secure = true;
            ssl.host = host;
            ssl.securePort = port;
            ssl.tlsConfig = tlsConfig;
            // A client that reaches the server by its IP address sends no SNI, and Jetty would answer it with 400 Invalid SNI.
            ssl.sniHostCheck = false;
            // The event streams and the panel's live view stay on the HTTP/1.1 upgrade path that browsers and Jetty share by default.
            ssl.http2 = false;
        });
    }

    @Override
    public @NotNull String toString() {
        return "TlsIdentity[subject=%s]".formatted(certificate.getSubjectX500Principal());
    }

    private static X509Certificate certificate(String pem, String setting) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException | ClassCastException e) {
            throw new IllegalStateException("%s holds no readable PEM certificate".formatted(setting), e);
        }
    }

    private static PrivateKey privateKey(String pem, String algorithm, String setting) {
        var matcher = PKCS8_PEM.matcher(pem);
        if (!matcher.find()) {
            throw new IllegalStateException("%s holds no PEM private key in PKCS#8 form (BEGIN PRIVATE KEY)".formatted(setting));
        }
        try {
            var encoded = Base64.getMimeDecoder().decode(matcher.group(1));
            return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("%s holds no readable %s private key".formatted(setting, algorithm), e);
        }
    }

    private static boolean belongsTogether(X509Certificate certificate, PrivateKey privateKey) {
        var algorithm = switch (privateKey.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            default -> privateKey.getAlgorithm();
        };
        try {
            var signer = Signature.getInstance(algorithm);
            signer.initSign(privateKey);
            signer.update(PAIR_PROBE);
            var signature = signer.sign();
            var verifier = Signature.getInstance(algorithm);
            verifier.initVerify(certificate.getPublicKey());
            verifier.update(PAIR_PROBE);
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }
}
