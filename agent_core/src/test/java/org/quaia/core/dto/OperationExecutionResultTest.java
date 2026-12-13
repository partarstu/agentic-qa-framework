// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.*;

class OperationExecutionResultTest {

    @Test
    void testAccessors() {
        OperationExecutionResult<String> result = new OperationExecutionResult<>(SUCCESS, "msg", "payload");
        
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.getMessage()).isEqualTo("msg");
        assertThat(result.getResultPayload()).isEqualTo("payload");
        
        OperationExecutionResult<String> error = new OperationExecutionResult<>(ERROR, "error");
        assertThat(error.isSuccess()).isFalse();
        assertThat(error.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(error.getMessage()).isEqualTo("error");
        assertThat(error.getResultPayload()).isNull();
    }

    @Test
    void testEqualsAndHashCode() {
        OperationExecutionResult<Integer> r1 = new OperationExecutionResult<>(SUCCESS, "ok", 123);
        OperationExecutionResult<Integer> r2 = new OperationExecutionResult<>(SUCCESS, "ok", 123);
        OperationExecutionResult<Integer> r3 = new OperationExecutionResult<>(INTERRUPTED_BY_USER, "stop", null);

        assertThat(r1).isEqualTo(r2);
        assertThat(r1).hasSameHashCodeAs(r2);
        assertThat(r1).isNotEqualTo(r3);
        assertThat(r1).isNotEqualTo(null);
    }

    @Test
    void testToString() {
        OperationExecutionResult<String> result = new OperationExecutionResult<>(SUCCESS, "m", "p");
        assertThat(result.toString()).contains("OperationExecutionResult", "SUCCESS", "m", "p");
    }

    @Test
    void resultOrThrow_shouldGiveThePayloadOfASuccessfulExecution() {
        assertThat(new OperationExecutionResult<>(SUCCESS, "m", "p").resultOrThrow("no result")).isEqualTo("p");
    }

    @Test
    void resultOrThrow_shouldFailWithTheExecutionsMessage_whenItFailed() {
        assertThatThrownBy(() -> new OperationExecutionResult<String>(ERROR, "provider down").resultOrThrow("no result"))
                .isInstanceOf(IllegalStateException.class).hasMessage("provider down");
    }

    @Test
    void resultOrThrow_shouldFailWithTheGivenMessage_whenTheSuccessfulExecutionHasNoPayload() {
        assertThatThrownBy(() -> new OperationExecutionResult<String>(SUCCESS, "m").resultOrThrow("no result"))
                .isInstanceOf(IllegalStateException.class).hasMessage("no result");
    }
}
