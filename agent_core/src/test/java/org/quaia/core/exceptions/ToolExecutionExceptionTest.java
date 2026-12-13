// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.exceptions;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

class ToolExecutionExceptionTest {

    @Test
    void retryable_shouldCarryTheMessage_asATransientToolError() {
        var exception = ToolExecutionException.retryable("Try again with another key.");

        assertThat(exception).hasMessage("Try again with another key.").hasNoCause();
        assertThat(exception.getErrorCategory()).isEqualTo(TRANSIENT_TOOL_ERROR);
    }
}
