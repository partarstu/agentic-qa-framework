// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.junit.jupiter.api.Test;
import org.quaia.core.ManifestSettings;

import java.io.IOException;

class ManifestSettingsTest {

    @Test
    void settingsList_shouldNameEverySettingTheConfigurationReads() throws IOException {
        ManifestSettings.assertSettingsListIsCurrent("document-conversion-service", DocumentConversionConfig::new);
    }
}
