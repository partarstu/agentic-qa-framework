// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.testmanagement;

final class RequiredSettings {
    private RequiredSettings() {
    }

    /** The failure of a client that cannot work without the setting of the environment variable. */
    static IllegalStateException notConfigured(String environmentVariable) {
        return new IllegalStateException("%s is not configured in the configuration or environment variables.".formatted(environmentVariable));
    }
}
