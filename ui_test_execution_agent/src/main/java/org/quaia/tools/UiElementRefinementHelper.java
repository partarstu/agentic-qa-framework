// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.repository.UiElementRepository;
import org.quaia.knowledge_graph.repository.UiElementRepository.UiElementMatch;
import org.quaia.knowledge_graph.model.node.UiElement;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.quaia.knowledge_graph.model.node.UiElement.Screenshot.fromBufferedImage;

@Singleton
public class UiElementRefinementHelper {
    private static final Logger LOG = LoggerFactory.getLogger(UiElementRefinementHelper.class);

    private final UiTestAgentConfig uiTestAgentConfig;

    public UiElementRefinementHelper(UiTestAgentConfig uiTestAgentConfig) {
        this.uiTestAgentConfig = uiTestAgentConfig;
    }

    /** Replaces the element's screenshot, returning the updated element, or empty when no element has the id. */
    public Optional<UiElement> replaceElementScreenshot(UiElementRepository repository, UUID elementId, BufferedImage screenshot) {
        return findElementById(repository, elementId).map(elementToUpdate -> {
            var elementWithNewScreenshot = new UiElement(elementToUpdate.id(), elementToUpdate.name(), elementToUpdate.description(),
                    elementToUpdate.locationDetails(), elementToUpdate.parentElementSummary(), fromBufferedImage(screenshot, "png"),
                    elementToUpdate.isDataDependent());
            repository.update(elementWithNewScreenshot, false);
            LOG.info("Persisted the operator's new screenshot of element '{}'", elementToUpdate.name());
            return elementWithNewScreenshot;
        });
    }

    /** Replaces the element's info, returning the updated element, or empty when no element has the id. */
    public Optional<UiElement> updateElementInfo(UiElementRepository repository, UUID elementId, UiElementInfo newInfo) {
        return findElementById(repository, elementId).map(elementToUpdate -> {
            var updatedElement = new UiElement(elementToUpdate.id(), newInfo.name(), newInfo.description(), newInfo.locationDetails(),
                    newInfo.pageSummary(), elementToUpdate.screenshot(), newInfo.isDataDependent());
            repository.update(updatedElement);
            LOG.info("Persisted the operator's info of element '{}'", updatedElement.name());
            return updatedElement;
        });
    }

    public List<UiElementMatch> retrieveUiElementsWithMinimumSimilarity(UiElementRepository repository, String query) {
        return repository.findBySemanticSearch(query, uiTestAgentConfig.getRetrieverTopN(),
                uiTestAgentConfig.getElementRetrievalMinGeneralScore());
    }

    public List<UiElementMatch> retrieveUiElementsWithTargetSimilarity(UiElementRepository repository, String query) {
        return repository.findBySemanticSearch(query, uiTestAgentConfig.getRetrieverTopN(),
                uiTestAgentConfig.getElementRetrievalMinTargetScore());
    }

    private Optional<UiElement> findElementById(UiElementRepository repository, UUID elementId) {
        return repository.findById(elementId);
    }

    public record UiElementInfo(String name, String description, String locationDetails, String pageSummary,
                                boolean isDataDependent) {
    }
}