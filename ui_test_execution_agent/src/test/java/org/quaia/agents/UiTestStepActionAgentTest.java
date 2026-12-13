// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.service.Result;
import org.junit.jupiter.api.Test;
import org.mockito.MockitoAnnotations;
import org.quaia.UiTestAgentConfig;
import org.quaia.core.dto.EmptyExecutionResult;
import org.quaia.core.dto.OperationExecutionResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.MockedStatic;
import org.mockito.Mock;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import org.quaia.agents.BaseUiAgent.UiOperationExecutionResult;

class UiTestStepActionAgentTest {

    private MockedStatic<UiCommonUtils> commonUtilsMockedStatic;
    @Mock
    private UiTestAgentConfig configMock;
    private AutoCloseable closeable;

    @BeforeEach
    void setUp() {
        closeable = MockitoAnnotations.openMocks(this);
        commonUtilsMockedStatic = mockStatic(UiCommonUtils.class, CALLS_REAL_METHODS);
        commonUtilsMockedStatic.when(UiCommonUtils::captureScreen).thenReturn(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB));

        
        lenient().when(configMock.isFullyUnattended()).thenReturn(false);
    }

    @AfterEach
    void tearDown() throws Exception {
        commonUtilsMockedStatic.close();
        closeable.close();
    }



    @Test
    void shouldHandleSuccessfulExecution() {
        UiTestStepActionAgent agent = mock(UiTestStepActionAgent.class, CALLS_REAL_METHODS);

        OperationExecutionResult<EmptyExecutionResult>
                result = agent.executeAndGetResult(() -> Result.<EmptyExecutionResult>builder().content(new EmptyExecutionResult(true, null)).build());

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getMessage()).isEqualTo("Execution successful");
    }

    @Test
    void shouldHandleFailedExecution() {
        UiTestStepActionAgent agent = mock(UiTestStepActionAgent.class, CALLS_REAL_METHODS);

        var result = agent.executeAndGetResult(() -> {
            throw new RuntimeException("Action execution error");
        });

        assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).isEqualTo("Action execution error");
        assertThat(((UiOperationExecutionResult<?>) result).screenshot()).isNotNull();
    }
}
