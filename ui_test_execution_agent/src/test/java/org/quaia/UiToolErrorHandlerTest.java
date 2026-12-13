// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.tools.ElementLocatorTools.ElementLocationException;
import org.quaia.tools.ElementLocatorTools.ElementLocationException.ElementLocationStatus;

import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TIMEOUT;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class UiToolErrorHandlerTest {

    private UiToolErrorHandler uiToolErrorHandler;

    @Mock
    private ToolErrorContext mockContext;

    @Mock
    private UiTestAgentConfig configMock;

    @BeforeEach
    void setUp() {
        lenient().when(configMock.isFullyUnattended()).thenReturn(true);
        lenient().when(mockContext.toolExecutionRequest())
                .thenReturn(ToolExecutionRequest.builder().id("call-1").name("locateKnownElementById").arguments("{}").build());
        // Use a real RetryPolicy to avoid mocking issues
        uiToolErrorHandler = new UiToolErrorHandler(new RetryPolicy(3, 100, 1000), configMock);
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    @DisplayName("handle should return retry result for retryable ElementLocationException in unattended mode")
    void handle_shouldReturnRetry_whenRetryableExceptionAndUnattended() {
        lenient().when(configMock.isSupervised()).thenReturn(false);
        ElementLocationException ex = new ElementLocationException(
                "not found",
                ElementLocationStatus.ELEMENT_NOT_FOUND_ON_SCREEN_VISUAL_AND_ALGORITHMIC_FAILED
        );
        
        ToolErrorHandlerResult result = uiToolErrorHandler.handle(ex, mockContext);

        assertThat(result).isNotNull();
    }

    @Test
    @DisplayName("handle should throw exception for ElementLocationException in supervised mode")
    void handle_shouldThrow_whenSupervised() {
        lenient().when(configMock.isSupervised()).thenReturn(true);
        ElementLocationException ex = new ElementLocationException(
                "not found",
                ElementLocationStatus.ELEMENT_NOT_FOUND_ON_SCREEN_VISUAL_AND_ALGORITHMIC_FAILED
        );

        assertThatThrownBy(() -> uiToolErrorHandler.handle(ex, mockContext))
                .isSameAs(ex);
    }

    @Test
    @DisplayName("handle should pass an unknown element ID back to the agent in supervised mode")
    void handle_shouldPassToAgent_whenUnknownElementIdAndSupervised() {
        lenient().when(configMock.isSupervised()).thenReturn(true);
        ElementLocationException ex = new ElementLocationException("No UI element with ID 'guessed' exists.",
                ElementLocationStatus.UNKNOWN_ELEMENT_ID);

        ToolErrorHandlerResult result = uiToolErrorHandler.handle(ex, mockContext);

        assertThat(result.text()).isEqualTo("No UI element with ID 'guessed' exists.");
    }

    @Test
    @DisplayName("handle should throw once the unknown element ID retries are exhausted, even in supervised mode")
    void handle_shouldThrow_whenUnknownElementIdRetriesAreExhaustedAndSupervised() {
        lenient().when(configMock.isSupervised()).thenReturn(true);
        ElementLocationException ex = new ElementLocationException("No UI element with ID 'guessed' exists.",
                ElementLocationStatus.UNKNOWN_ELEMENT_ID);
        uiToolErrorHandler.handle(ex, mockContext);
        uiToolErrorHandler.handle(ex, mockContext);
        uiToolErrorHandler.handle(ex, mockContext);

        assertThatThrownBy(() -> uiToolErrorHandler.handle(ex, mockContext))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("Retry policy exceeded because of max retries. Original error: No UI element with ID 'guessed' exists.")
                .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                .isEqualTo(TIMEOUT);
    }

    @Test
    @DisplayName("handle should pass an unknown element ID back to the agent in unattended mode")
    void handle_shouldPassToAgent_whenUnknownElementIdAndUnattended() {
        lenient().when(configMock.isSupervised()).thenReturn(false);
        ElementLocationException ex = new ElementLocationException("No UI element with ID 'guessed' exists.",
                ElementLocationStatus.UNKNOWN_ELEMENT_ID);

        ToolErrorHandlerResult result = uiToolErrorHandler.handle(ex, mockContext);

        assertThat(result.text()).isEqualTo("No UI element with ID 'guessed' exists.");
    }

    @Test
    @DisplayName("handle should throw transient ToolExecutionException immediately in supervised mode")
    void handle_shouldThrowImmediately_whenTransientToolExceptionAndSupervised() {
        lenient().when(configMock.isSupervised()).thenReturn(true);
        ToolExecutionException ex = new ToolExecutionException("tool failed", TRANSIENT_TOOL_ERROR);

        assertThatThrownBy(() -> uiToolErrorHandler.handle(ex, mockContext))
                .isSameAs(ex);
    }

    @Test
    @DisplayName("handle should pass transient ToolExecutionException back to agent in unattended mode")
    void handle_shouldPassToAgent_whenTransientToolExceptionAndUnattended() {
        lenient().when(configMock.isSupervised()).thenReturn(false);
        ToolExecutionException ex = new ToolExecutionException("tool failed", TRANSIENT_TOOL_ERROR);

        ToolErrorHandlerResult result = uiToolErrorHandler.handle(ex, mockContext);

        assertThat(result).isNotNull();
    }
}
