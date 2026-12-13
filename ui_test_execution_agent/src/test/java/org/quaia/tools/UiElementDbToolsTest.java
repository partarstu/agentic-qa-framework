// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.service.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.DbUiElementSelectionAgent;
import org.quaia.agents.UiElementExtendedDescriptionAgent;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.core.dto.OperationExecutionResult;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementDescription;
import org.quaia.agents.UiElementExtendedDescriptionAgent.UiElementIdentificationResult;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.repository.UiElementRepository;
import org.quaia.knowledge_graph.repository.UiElementRepository.UiElementMatch;
import org.quaia.knowledge_graph.service.UiElementAliasRegistry;
import org.quaia.model.ImageContentCreator;
import org.quaia.utils.UiCommonUtils;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.ERROR;
import static org.quaia.core.dto.OperationExecutionResult.ExecutionStatus.SUCCESS;
import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;

@ExtendWith(MockitoExtension.class)
class UiElementDbToolsTest {
    @Mock
    private UiElementRepository elementRepository;
    @Mock
    private UiStateCheckAgent uiStateCheckAgent;
    @Mock
    private UiElementExtendedDescriptionAgent descriptionAgent;
    @Mock
    private DbUiElementSelectionAgent selectionAgent;
    @Mock
    private UiElementRefinementHelper refinementHelper;
    @Mock
    private UiTestAgentConfig config;

    private UiElementAliasRegistry aliasRegistry;
    private UiElementDbTools tools;

    @BeforeEach
    void setUp() {
        aliasRegistry = new UiElementAliasRegistry();
        tools = new UiElementDbTools(elementRepository, uiStateCheckAgent, descriptionAgent, selectionAgent, refinementHelper, config,
                aliasRegistry);
    }

    @Test
    void searchElementInDb_shouldReturnResolvableAlias_whenElementIsFound() {
        var element = new UiElement(UUID.randomUUID(), "Search field", "description", "location", "navigation", null, false);
        when(refinementHelper.retrieveUiElementsWithTargetSimilarity(elementRepository, "search field"))
                .thenReturn(List.of(new UiElementMatch(element, 0.99)));

        var result = tools.searchElementInDb("search field", "dashboard name");

        assertThat(result.found()).isTrue();
        assertThat(result.elementId()).startsWith("E");
        assertThat(aliasRegistry.resolve(result.elementId())).contains(element.id());
    }

    @Test
    void createElementInDb_shouldReturnResolvableAlias_whenElementIsCreated() {
        var screenshot = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        var imageContentCreator = mock(ImageContentCreator.class);
        var imageContent = mock(ImageContent.class);
        var description = new UiElementDescription("Search field", "description", "location", "navigation", false);
        var identification = new UiElementIdentificationResult(true, false, description);
        when(descriptionAgent.getImageContentCreator(config)).thenReturn(imageContentCreator);
        when(imageContentCreator.createImageContent(screenshot)).thenReturn(imageContent);
        when(descriptionAgent.executeAndGetResult(any())).thenReturn(new OperationExecutionResult<>(SUCCESS, "success", identification));

        try (MockedStatic<UiCommonUtils> uiCommonUtils = mockStatic(UiCommonUtils.class)) {
            uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(screenshot);

            var result = tools.createElementInDb("search field", "dashboard name");

            var elementCaptor = ArgumentCaptor.forClass(UiElement.class);
            verify(elementRepository).create(elementCaptor.capture());
            assertThat(result.success()).isTrue();
            assertThat(result.elementId()).startsWith("E");
            assertThat(aliasRegistry.resolve(result.elementId())).contains(elementCaptor.getValue().id());
        }
    }

    @Test
    void createElementInDb_shouldSendTheDescriptionAndTheDataAsSectionsBeforeTheScreenshot() {
        var screenshot = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        var imageContentCreator = mock(ImageContentCreator.class);
        var imageContent = mock(ImageContent.class);
        when(descriptionAgent.getImageContentCreator(config)).thenReturn(imageContentCreator);
        when(imageContentCreator.createImageContent(screenshot)).thenReturn(imageContent);
        when(descriptionAgent.executeAndGetResult(any())).thenAnswer(invocation -> {
            invocation.<Supplier<Result<?>>>getArgument(0).get();
            return new OperationExecutionResult<>(SUCCESS, "success", new UiElementIdentificationResult(false, false, null));
        });

        try (MockedStatic<UiCommonUtils> uiCommonUtils = mockStatic(UiCommonUtils.class)) {
            uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(screenshot);

            tools.createElementInDb("search field", "dashboard name {{name}}");
        }

        verify(descriptionAgent).describeUiElement(List.of(TextContent.from("""
                ## Target element description
                search field

                ## Relevant data context
                dashboard name {{name}}

                ## Screenshot""")), imageContent);
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchElementInDb_shouldSendEveryCandidateAsItsOwnSection_whenSeveralElementsMatch() {
        var save = new UiElement(UUID.randomUUID(), "Save button", "Blue button", "Bottom right", "Order form", null, false);
        var cancel = new UiElement(UUID.randomUUID(), "Cancel button", "Grey button", "Left of 'Save'", "Order form", null, false);
        when(refinementHelper.retrieveUiElementsWithTargetSimilarity(elementRepository, "save button"))
                .thenReturn(List.of(new UiElementMatch(save, 0.9), new UiElementMatch(cancel, 0.8)));
        when(selectionAgent.getImageContentCreator(config)).thenReturn(mock(ImageContentCreator.class));
        when(selectionAgent.executeAndGetResult(any())).thenAnswer(invocation -> {
            invocation.<Supplier<Result<?>>>getArgument(0).get();
            return new OperationExecutionResult<>(SUCCESS, "success", null);
        });

        try (MockedStatic<UiCommonUtils> uiCommonUtils = mockStatic(UiCommonUtils.class)) {
            uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB));

            tools.searchElementInDb("save button", "order 17");
        }

        ArgumentCaptor<List<Content>> message = ArgumentCaptor.forClass(List.class);
        verify(selectionAgent).selectBestElementFromCandidates(message.capture(), any());
        assertThat(message.getValue()).singleElement().isInstanceOf(TextContent.class);
        assertThat(((TextContent) message.getValue().getFirst()).text())
                .startsWith("## Target element description\nsave button\n\n## Data related to this element\norder 17\n\n## Candidates\n\n")
                .contains("""
                        ### Candidate element_0
                        - Name: Save button
                        - Description: Blue button
                        - Location details: Bottom right
                        - Parent element info: Order form""")
                .contains("### Candidate element_1\n- Name: Cancel button\n- Description: Grey button\n")
                .endsWith("\n\n## Screenshot");
    }

    @Test
    void createElementInDb_shouldFailWithTheDescriptionError_whenDescribingTheElementFails() {
        var screenshot = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        var imageContentCreator = mock(ImageContentCreator.class);
        when(descriptionAgent.getImageContentCreator(config)).thenReturn(imageContentCreator);
        when(imageContentCreator.createImageContent(screenshot)).thenReturn(mock(ImageContent.class));
        when(descriptionAgent.executeAndGetResult(any())).thenReturn(new OperationExecutionResult<>(ERROR,
                "Retry policy exceeded because of max retries", null));

        try (MockedStatic<UiCommonUtils> uiCommonUtils = mockStatic(UiCommonUtils.class)) {
            uiCommonUtils.when(UiCommonUtils::captureScreen).thenReturn(screenshot);

            assertThatThrownBy(() -> tools.createElementInDb("search field", "dashboard name"))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessage("The UI element could not be described: Retry policy exceeded because of max retries")
                    .extracting(e -> ((ToolExecutionException) e).getErrorCategory())
                    .isEqualTo(TRANSIENT_TOOL_ERROR);
            verify(elementRepository, never()).create(any());
        }
    }
}
