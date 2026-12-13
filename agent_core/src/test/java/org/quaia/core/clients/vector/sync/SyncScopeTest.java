// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector.sync;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class SyncScopeTest {

    @ParameterizedTest
    @CsvSource({"jira, PROJ, jira:PROJ", "test_cases, PROJ, test_cases:PROJ", "confluence, ~dev, confluence:~dev",
            "sharepoint, b!drive-1, sharepoint:b!drive-1"})
    void key_shouldJoinTheSourceAndTheScopeId_withAColon(String source, String scopeId, String expectedKey) {
        var scope = new SyncScope(source, scopeId);

        assertThat(scope.key()).isEqualTo(expectedKey);
        assertThat(scope).hasToString(expectedKey);
    }
}
