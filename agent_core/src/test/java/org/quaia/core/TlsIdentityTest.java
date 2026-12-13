// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TlsIdentityTest {
    private static final String CERT_SETTING = "x.tls.cert (X_TLS_CERT)";
    private static final String KEY_SETTING = "x.tls.key (X_TLS_KEY)";

    static String pem(String name) throws IOException {
        try (InputStream stream = Objects.requireNonNull(TlsIdentityTest.class.getResourceAsStream("/tls/" + name), name)) {
            return new String(stream.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    @Test
    void of_shouldBeEmpty_whenNeitherIsConfigured() {
        assertThat(TlsIdentity.of(Optional.empty(), Optional.empty(), CERT_SETTING, KEY_SETTING)).isEmpty();
    }

    @Test
    void of_shouldRefuse_whenOnlyOneIsConfigured_namingBothSettings() throws IOException {
        assertThatThrownBy(() -> TlsIdentity.of(Optional.of(pem("server.crt")), Optional.empty(), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(CERT_SETTING).hasMessageContaining(KEY_SETTING);
        assertThatThrownBy(() -> TlsIdentity.of(Optional.empty(), Optional.of(pem("server.key")), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void of_shouldRefuse_anUnreadableCertificate() throws IOException {
        assertThatThrownBy(() -> TlsIdentity.of(Optional.of("no certificate"), Optional.of(pem("server.key")), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(CERT_SETTING);
    }

    @Test
    void of_shouldRefuse_anUnreadableKey() throws IOException {
        assertThatThrownBy(() -> TlsIdentity.of(Optional.of(pem("server.crt")), Optional.of("no key"), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(KEY_SETTING).hasMessageContaining("PKCS#8");
    }

    @Test
    void of_shouldRefuse_aPkcs8KeyThatIsNoKeyOfTheCertificatesAlgorithm() throws IOException {
        var noKey = "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n";

        assertThatThrownBy(() -> TlsIdentity.of(Optional.of(pem("server.crt")), Optional.of(noKey), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(KEY_SETTING).hasMessageContaining("no readable EC private key");
        assertThatThrownBy(() -> TlsIdentity.of(Optional.of(pem("server.crt")), Optional.of(pem("weak-rsa.key")), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no readable EC private key");
    }

    @Test
    void of_shouldRefuse_aKeyOfAnotherCertificate() throws IOException {
        assertThatThrownBy(() -> TlsIdentity.of(Optional.of(pem("server.crt")), Optional.of(pem("other.key")), CERT_SETTING, KEY_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not belong");
    }

    @Test
    void of_shouldLoadAMatchingPair_andHideTheKeyFromToString() throws IOException {
        var identity = TlsIdentity.of(Optional.of(pem("server.crt")), Optional.of(pem("server.key")), CERT_SETTING, KEY_SETTING);

        assertThat(identity).hasValueSatisfying(loaded -> {
            assertThat(loaded.certificate().getSubjectX500Principal().getName()).isEqualTo("CN=localhost");
            assertThat(loaded.toString()).doesNotContain("PRIVATE KEY");
            assertThat(loaded.requireCurrentAndStrong(CERT_SETTING)).isSameAs(loaded);
        });
    }

    @Test
    void requireCurrentAndStrong_shouldRefuse_anExpiredCertificate() throws IOException {
        var expired = TlsIdentity.of(Optional.of(pem("expired.crt")), Optional.of(pem("expired.key")), CERT_SETTING, KEY_SETTING)
                .orElseThrow();

        assertThatThrownBy(() -> expired.requireCurrentAndStrong(CERT_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(CERT_SETTING).hasMessageContaining("validity");
    }

    @Test
    void requireCurrentAndStrong_shouldRefuse_anRsaKeyShorterThan3072Bits() throws IOException {
        var weak = TlsIdentity.of(Optional.of(pem("weak-rsa.crt")), Optional.of(pem("weak-rsa.key")), CERT_SETTING, KEY_SETTING)
                .orElseThrow();

        assertThatThrownBy(() -> weak.requireCurrentAndStrong(CERT_SETTING))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2048 bits").hasMessageContaining("3072");
    }
}
