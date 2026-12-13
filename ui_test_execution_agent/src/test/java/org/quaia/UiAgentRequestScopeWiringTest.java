// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import org.junit.jupiter.api.Test;
import org.quaia.core.model.TestExecutionContext;

import static org.assertj.core.api.Assertions.assertThat;

class UiAgentRequestScopeWiringTest {

    /**
     * A second bean of the base context type would be resolved by name: the tools of {@code agent_core} ask for an
     * unqualified {@link TestExecutionContext} and would silently get another instance than the UI execution flow.
     */
    @Test
    void uiRequestScope_shouldNotProvideOwnTestExecutionContext() {
        assertThat(new UiAgentRequestModule().providesBeans())
                .doesNotContain(TestExecutionContext.class.getTypeName());
    }
}
