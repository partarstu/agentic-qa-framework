// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.service.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.quaia.UiTestAgentConfig;
import org.quaia.dto.AspectVerificationResult;
import org.quaia.dto.AspectVerificationResult.AspectCheck;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import org.quaia.agents.BaseUiAgent.UiOperationExecutionResult;

class UiTestStepVerificationUiTestAgentTest {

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
    void shouldHandleSuccessfulVerification() {
        UiTestStepVerificationAgent agent = mock(UiTestStepVerificationAgent.class,
                withSettings().defaultAnswer(CALLS_REAL_METHODS));

        AspectVerificationResult verificationResult = new AspectVerificationResult(
                List.of(new AspectCheck("the page is shown", "the page is shown", true)), "Verified");

        OperationExecutionResult<AspectVerificationResult> result = agent.executeAndGetResult(
                () -> Result.<AspectVerificationResult>builder().content(verificationResult).build());

        assertThat(result.getExecutionStatus()).isEqualTo(SUCCESS);
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getResultPayload()).isEqualTo(verificationResult);
    }

    @Test
    void shouldHandleFailedVerificationExecution() {
        UiTestStepVerificationAgent agent = mock(UiTestStepVerificationAgent.class,
                withSettings().defaultAnswer(CALLS_REAL_METHODS));

        var result = agent.executeAndGetResult(() -> {
            throw new RuntimeException("Verification error");
        });

        assertThat(result.getExecutionStatus()).isEqualTo(ERROR);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).isEqualTo("Verification error");
        assertThat(((UiOperationExecutionResult<?>) result).screenshot()).isNotNull();
    }
}
