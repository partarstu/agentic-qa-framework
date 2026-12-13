// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.util.Optional;

/** @param xrayPreconditionsFieldId the Jira field of an Xray test that holds its preconditions */
public record TestManagementSettings(@NotNull TestManagementSystem system, @NotNull Optional<String> zephyrBaseUrl,
                                     @NotNull Optional<String> zephyrApiToken, @NotNull Optional<String> xrayBaseUrl,
                                     @NotNull Optional<String> xrayClientId, @NotNull Optional<String> xrayClientSecret,
                                     @NotNull String xrayPreconditionsFieldId) {

    public enum TestManagementSystem {
        ZEPHYR, XRAY
    }

    @Override
    public @NotNull String toString() {
        return "TestManagementSettings[system=%s, zephyrBaseUrl=%s, xrayBaseUrl=%s]".formatted(system, zephyrBaseUrl, xrayBaseUrl);
    }

    public static @NotNull TestManagementSettings load(@NotNull ConfigSource source) {
        return new TestManagementSettings(
                source.loadPropertyAsEnum("test.management.system", "TEST_MANAGEMENT_SYSTEM", TestManagementSystem.class).value(),
                ConfigSource.nonBlank(source.loadPropertyAsString("zephyr.base.url", "ZEPHYR_BASE_URL", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("zephyr.api.token", "ZEPHYR_API_TOKEN", true)),
                ConfigSource.nonBlank(source.loadPropertyAsString("xray.base.url", "XRAY_BASE_URL", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("xray.client.id", "XRAY_CLIENT_ID", true)),
                ConfigSource.nonBlank(source.loadPropertyAsString("xray.client.secret", "XRAY_CLIENT_SECRET", true)),
                source.loadPropertyKeepingBlank("xray.preconditions.field.id", "XRAY_PRECONDITIONS_FIELD_ID").value());
    }
}
