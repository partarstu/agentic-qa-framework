// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContentHashTest {

    @Test
    void of_shouldHashTheTextsUtf8Bytes() {
        assertThat(ContentHash.of("Body")).isEqualTo("6ccaa6415b5ee449e3c5c716f57b4608ebe3b780f5aa6b077bc5d8eee5d961f9");
        assertThat(ContentHash.of("")).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }

    @Test
    void of_shouldHashEachFieldAfterAZeroByte() {
        assertThat(ContentHash.of("<p>Gr\u00FC\u00DFe</p>", "Release notes", "3"))
                .isEqualTo("5965a84f5d8d0d59dfe3958c5d01b07603bd5164e83fdf19c20a5211b113a380");
    }

    @Test
    void of_shouldHashRawBytes_withTheirFields() {
        assertThat(ContentHash.of(new byte[]{0, 1, (byte) 0xff}, "report.pdf"))
                .isEqualTo("9b9347eff53524d8aee26545d905096e73402b89478f71045c240b48574e6329");
    }

    @Test
    void ingestionSchemaVersion_shouldBe3() {
        assertThat(ContentHash.INGESTION_SCHEMA_VERSION).isEqualTo(3);
    }
}
