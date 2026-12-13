// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BestUiElementMatchSelectionAgent;
import org.quaia.agents.UiElementGrounder;
import org.quaia.agents.UiStateCheckAgent;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.repository.UiElementRepository;
import org.quaia.knowledge_graph.service.KnowledgeServicesBeanFactory.LocationHistoryRecorder;
import org.quaia.knowledge_graph.service.UiElementAliasRegistry;
import org.quaia.knowledge_graph.service.UiElementCache;
import org.quaia.tools.ElementLocatorTools.ElementLocationException.ElementLocationStatus;
import org.quaia.utils.NormalizedCoordinates.ScreenRegion;

import java.awt.Color;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static java.nio.file.Files.createDirectories;
import static java.time.LocalDateTime.now;
import static java.time.format.DateTimeFormatter.ofPattern;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;
import static java.util.Optional.of;
import static java.util.Optional.ofNullable;
import static java.util.concurrent.CompletableFuture.supplyAsync;
import static java.util.stream.Stream.concat;
import static javax.imageio.ImageIO.write;
import static org.quaia.core.utils.ImageUtils.cloneImage;
import static org.quaia.tools.MatchSelector.getBoxesWithIds;
import static org.quaia.tools.MatchSelector.getIntersections;
import static org.quaia.utils.BoundingBoxUtil.drawBoundingBoxes;
import static org.quaia.utils.BoundingBoxUtil.mergeOverlappingRectangles;
import static org.quaia.utils.ImageMatchingUtil.findMatchingRegionsWithORB;
import static org.quaia.utils.ImageMatchingUtil.findMatchingRegionsWithTemplateMatching;
import static org.quaia.utils.NormalizedCoordinates.normalize;
import static org.quaia.utils.NormalizedCoordinates.toNormalizedRegion;
import static org.quaia.utils.UiCommonUtils.captureScreen;
import static org.quaia.utils.UiCommonUtils.getColorByName;

@UiAgentRequestScope
public class ElementLocatorTools extends UiAbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(ElementLocatorTools.class);

    private final UiElementCache uiElementCache;
    private final UiElementRepository elementRepository;
    private final UiElementAliasRegistry uiElementAliasRegistry;
    private final LocationHistoryRecorder locationHistoryRecorder;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final BoundingBoxIdentifier boundingBoxIdentifier;
    private final MatchSelector matchSelector;
    private final DebugImages debugImages;
    private final LocatedElements locatedElements;

    @Inject
    public ElementLocatorTools(UiElementCache uiElementCache, UiElementRepository uiElementRepository, UiStateCheckAgent uiStateCheckAgent,
                               LocationHistoryRecorder locationHistoryRecorder,
                               UiElementGrounder uiElementGrounder,
                               BestUiElementMatchSelectionAgent bestUiElementMatchSelectionAgent,
                               UiElementAliasRegistry uiElementAliasRegistry,
                               UiTestAgentConfig uiTestAgentConfig,
                               LocatedElements locatedElements) {
        super(uiStateCheckAgent);
        this.locatedElements = requireNonNull(locatedElements, "locatedElements");
        this.uiElementCache = requireNonNull(uiElementCache, "uiElementCache");
        this.elementRepository = requireNonNull(uiElementRepository, "uiElementRepository");
        this.uiElementAliasRegistry = requireNonNull(uiElementAliasRegistry, "uiElementAliasRegistry");
        this.locationHistoryRecorder = locationHistoryRecorder != null ?
                locationHistoryRecorder : (elementId, located, locationTimeMs) -> {
        };
        this.uiTestAgentConfig = requireNonNull(uiTestAgentConfig, "uiTestAgentConfig");
        this.debugImages = new DebugImages(uiTestAgentConfig.isDebugMode(), getColorByName(uiTestAgentConfig.getElementBoundingBoxColorName()),
                uiTestAgentConfig.getScreenshotsSaveFolder());
        this.boundingBoxIdentifier = new BoundingBoxIdentifier(requireNonNull(uiElementGrounder, "uiElementGrounder"), uiTestAgentConfig,
                debugImages);
        this.matchSelector = new MatchSelector(requireNonNull(bestUiElementMatchSelectionAgent, "bestUiElementMatchSelectionAgent"),
                uiTestAgentConfig, debugImages);
    }

    /**
     * Execution flow: locates a known UI element by the ID under which the model was shown it
     */
    @Tool("Locates UI element on the screen, first retrieving it from DB based on its ID")
    public LocatedElementInfo locateKnownElementById(
            @P("ID of the UI element to locate")
            String elementIdOrAlias,
            @P(value = "Data which is needed for locating this UI element, e.g. specific names, values, positions etc. This parameter is " +
                    "only required if the UI element depends on data", required = false)
            String dataRelevantForLocatingTheElement) {
        requireNonNull(elementIdOrAlias, "elementIdOrAlias");
        try {
            var elementId = uiElementAliasRegistry.resolve(elementIdOrAlias)
                    .orElseThrow(() -> new ElementLocationException(
                            ("No UI element with ID '%s' exists. Use only the target UI element ID given in the task; if none " +
                                    "was given, this tool must not be called.").formatted(elementIdOrAlias),
                            ElementLocationStatus.UNKNOWN_ELEMENT_ID));
            var uiElement = uiElementCache.get(elementId)
                    .or(() -> elementRepository.findById(elementId))
                    .orElseThrow(() -> new ElementLocationException("UI element with id %s not found in the database".formatted(elementId),
                            ElementLocationStatus.NO_ELEMENTS_FOUND_IN_DB));
            LOG.info("Retrieved UiElement '{}' by UUID {}, proceeding with on-screen location", uiElement.name(), elementId);
            long startMs = System.currentTimeMillis();
            try {
                var result = findElementAndProcessLocationResult(
                        () -> getFinalElementLocation(uiElement, dataRelevantForLocatingTheElement), uiElement.name());
                locationHistoryRecorder.record(elementId, true, System.currentTimeMillis() - startMs);
                return result;
            } catch (ElementLocationException e) {
                locationHistoryRecorder.record(elementId, false, System.currentTimeMillis() - startMs);
                throw e;
            }
        } catch (ToolExecutionException | ElementLocationException e) {
            throw e;
        } catch (Exception e) {
            throw rethrowAsToolException(e, "locating known UI element by UUID");
        }
    }

    private LocatedElementInfo findElementAndProcessLocationResult(Supplier<UiElementLocationInternalResult> resultSupplier,
                                                                   String elementDescription) {
        var locationResult = resultSupplier.get();
        return ofNullable(locationResult.boundingBox())
                .map(_ -> processSuccessfulMatchCase(locationResult, elementDescription))
                .orElseThrow(() -> processNoVisualMatchCase(locationResult, elementDescription));
    }

    private LocatedElementInfo processSuccessfulMatchCase(UiElementLocationInternalResult locationResult, String elementDescription) {
        var boundingBox = locationResult.boundingBox();
        LOG.info("The best visual match for the description '{}' has been located at: {}", elementDescription, boundingBox);
        int screenshotWidth = locationResult.screenshot().getWidth();
        int screenshotHeight = locationResult.screenshot().getHeight();
        var locatedElement = new LocatedElementInfo(locationResult.elementUsedForLocation().name(),
                uiElementAliasRegistry.aliasFor(locationResult.elementUsedForLocation().id()),
                normalize((int) boundingBox.getCenterX(), screenshotWidth), normalize((int) boundingBox.getCenterY(), screenshotHeight),
                toNormalizedRegion(boundingBox, screenshotWidth, screenshotHeight));
        locatedElements.add(locatedElement);
        return locatedElement;
    }

    private ElementLocationException processNoVisualMatchCase(UiElementLocationInternalResult locationResult, String elementDescription) {
        String rootCause;
        ElementLocationStatus status;

        if (!locationResult.algorithmicMatchFound() && !locationResult.visualGroundingMatchFound()) {
            rootCause = "Neither visual grounding nor algorithmic matching provided any results";
            status = ElementLocationStatus.ELEMENT_NOT_FOUND_ON_SCREEN_VISUAL_AND_ALGORITHMIC_FAILED;
        } else {
            if (locationResult.algorithmicMatchFound() && locationResult.visualGroundingMatchFound()) {
                rootCause = "Both visual grounding and algorithmic matching provided results, but the validation model decided that none " +
                        "of them are valid";
            } else if (locationResult.algorithmicMatchFound()) {
                rootCause = "Only algorithmic matching provided results, but the validation model decided that none of them are valid";
            } else {
                rootCause = "Only visual grounding provided results, but the validation model decided that none of them are valid";
            }
            status = ElementLocationStatus.ELEMENT_NOT_FOUND_ON_SCREEN_VALIDATION_FAILED;
        }

        var failureReason = String.format("Element with description '%s' was not found on the screen. %s.", elementDescription, rootCause);
        return new ElementLocationException(failureReason, status);
    }

    private UiElementLocationInternalResult getFinalElementLocation(UiElement elementRetrievedFromMemory,
                                                                    String elementTestData) {
        var elementScreenshot =
                elementRetrievedFromMemory.screenshot() != null ? elementRetrievedFromMemory.screenshot().toBufferedImage() : null;
        BufferedImage wholeScreenshot = captureScreen();
        boolean isAlgorithmicSearchAllowed = uiTestAgentConfig.isAlgorithmicSearchEnabled()
                && !elementRetrievedFromMemory.isDataDependent();
        var result = getUiElementLocationResult(elementRetrievedFromMemory, elementTestData, wholeScreenshot,
                elementScreenshot, isAlgorithmicSearchAllowed && elementScreenshot != null);
        if (isAlgorithmicSearchAllowed && !result.algorithmicMatchFound() && !result.visualGroundingMatchFound()) {
            return locateByExpiredAppearances(elementRetrievedFromMemory, elementTestData, wholeScreenshot).orElse(result);
        }
        return result;
    }

    /**
     * Matches the screenshots of the element's expired appearances algorithmically, since the UI may have returned to an earlier
     * look, and lets the model validate the merged candidates.
     */
    private Optional<UiElementLocationInternalResult> locateByExpiredAppearances(UiElement element, String elementTestData,
                                                                                 BufferedImage wholeScreenshot) {
        List<Rectangle> featureMatchedBoundingBoxes = new ArrayList<>();
        List<Rectangle> templateMatchedBoundingBoxes = new ArrayList<>();
        for (var appearance : elementRepository.findExpiredAppearances(element.id())) {
            if (appearance.screenshot() == null) {
                continue;
            }
            var expiredScreenshot = appearance.screenshot().toBufferedImage();
            var featureMatches = findMatchingRegionsWithORB(wholeScreenshot, expiredScreenshot, uiTestAgentConfig);
            var templateMatches = mergeOverlappingRectangles(
                    findMatchingRegionsWithTemplateMatching(wholeScreenshot, expiredScreenshot, uiTestAgentConfig));
            if (!featureMatches.isEmpty() || !templateMatches.isEmpty()) {
                LOG.info("UiElement '{}' matched its appearance that expired at {}", element.name(), appearance.validTo());
            }
            featureMatchedBoundingBoxes.addAll(featureMatches);
            templateMatchedBoundingBoxes.addAll(templateMatches);
        }
        if (featureMatchedBoundingBoxes.isEmpty() && templateMatchedBoundingBoxes.isEmpty()) {
            return empty();
        }
        return of(matchSelector.chooseBestAlgorithmicMatch(element, elementTestData, wholeScreenshot, featureMatchedBoundingBoxes,
                templateMatchedBoundingBoxes));
    }


    private UiElementLocationInternalResult getUiElementLocationResult(UiElement elementRetrievedFromMemory,
                                                                       String elementTestData,
                                                                       BufferedImage wholeScreenshot,
                                                                       @Nullable BufferedImage elementScreenshot,
                                                                       boolean useAlgorithmicSearch) {
        var identifiedByVisionBoundingBoxes = boundingBoxIdentifier.identify(elementRetrievedFromMemory, wholeScreenshot, elementTestData);
        List<Rectangle> featureMatchedBoundingBoxes = new LinkedList<>();
        List<Rectangle> templateMatchedBoundingBoxes = new LinkedList<>();
        if (useAlgorithmicSearch && elementScreenshot != null) {
            var featureMatchedBoundingBoxesByElementFuture = supplyAsync(
                    () -> findMatchingRegionsWithORB(wholeScreenshot, elementScreenshot, uiTestAgentConfig));
            var templateMatchedBoundingBoxesByElementFuture = supplyAsync(() -> mergeOverlappingRectangles(
                    findMatchingRegionsWithTemplateMatching(wholeScreenshot, elementScreenshot, uiTestAgentConfig)));
            featureMatchedBoundingBoxes = featureMatchedBoundingBoxesByElementFuture.join();
            templateMatchedBoundingBoxes = templateMatchedBoundingBoxesByElementFuture.join();
            if (debugImages.enabled()) {
                markElementsToPlotWithBoundingBoxes(cloneImage(wholeScreenshot),
                        getElementToPlot(elementRetrievedFromMemory, featureMatchedBoundingBoxes), "opencv_features_original");
                markElementsToPlotWithBoundingBoxes(cloneImage(wholeScreenshot),
                        getElementToPlot(elementRetrievedFromMemory, templateMatchedBoundingBoxes), "opencv_template_original");
            }
        }

        return getUiElementLocationResult(elementRetrievedFromMemory, elementTestData, wholeScreenshot, identifiedByVisionBoundingBoxes,
                featureMatchedBoundingBoxes, templateMatchedBoundingBoxes);
    }

    private UiElementLocationInternalResult getUiElementLocationResult(UiElement elementRetrievedFromMemory,
                                                                       String elementTestData,
                                                                       BufferedImage wholeScreenshot,
                                                                       List<Rectangle> identifiedByVisionBoundingBoxes,
                                                                       List<Rectangle> featureMatchedBoundingBoxes,
                                                                       List<Rectangle> templateMatchedBoundingBoxes) {
        if (identifiedByVisionBoundingBoxes.isEmpty() && featureMatchedBoundingBoxes.isEmpty() &&
                templateMatchedBoundingBoxes.isEmpty()) {
            return new UiElementLocationInternalResult(false, false, null, elementRetrievedFromMemory,
                    wholeScreenshot);
        } else if (identifiedByVisionBoundingBoxes.isEmpty()) {
            LOG.info("Vision model provided no detection results, proceeding with algorithmic matches");
            return matchSelector.chooseBestAlgorithmicMatch(elementRetrievedFromMemory, elementTestData, wholeScreenshot,
                    featureMatchedBoundingBoxes, templateMatchedBoundingBoxes);
        } else {
            if (featureMatchedBoundingBoxes.isEmpty() && templateMatchedBoundingBoxes.isEmpty()) {
                if (uiTestAgentConfig.skipBestUiElementMatchSelection()) {
                    LOG.info("Skipping selection of the best UI element visual match as per configuration. Returning the first " +
                            "identified element out of {} elements.", identifiedByVisionBoundingBoxes.size());
                    return new UiElementLocationInternalResult(false, true, identifiedByVisionBoundingBoxes.getFirst(),
                            elementRetrievedFromMemory, wholeScreenshot);
                } else {
                    return matchSelector.selectUsingModel(elementRetrievedFromMemory, elementTestData,
                            identifiedByVisionBoundingBoxes, wholeScreenshot, "vision_only", false, true);
                }
            } else {
                return matchSelector.chooseBestCommonMatch(elementRetrievedFromMemory, elementTestData, identifiedByVisionBoundingBoxes,
                                wholeScreenshot, featureMatchedBoundingBoxes, templateMatchedBoundingBoxes)
                        .orElseGet(() -> {
                            var algorithmicIntersections = getIntersections(featureMatchedBoundingBoxes, templateMatchedBoundingBoxes);
                            if (!algorithmicIntersections.isEmpty()) {
                                var boxes = concat(identifiedByVisionBoundingBoxes.stream(), algorithmicIntersections.stream()).toList();
                                return matchSelector.selectUsingModel(elementRetrievedFromMemory, elementTestData, boxes,
                                        wholeScreenshot, "vision_and_algorithmic_only_intersections", true, true);
                            } else {
                                var boxes = Stream.of(identifiedByVisionBoundingBoxes, featureMatchedBoundingBoxes,
                                                templateMatchedBoundingBoxes)
                                        .flatMap(Collection::stream)
                                        .toList();
                                return matchSelector.selectUsingModel(elementRetrievedFromMemory, elementTestData, boxes,
                                        wholeScreenshot, "vision_and_algorithmic_regions_separately", true, true);
                            }
                        });
            }
        }
    }

    @NotNull
    private PlottedUiElement getElementToPlot(UiElement element, List<Rectangle> matchedBoundingBoxes) {
        return new PlottedUiElement(element.name(), element, getBoxesWithIds(matchedBoundingBoxes));
    }

    private void markElementsToPlotWithBoundingBoxes(BufferedImage resultingScreenshot,
                                                     PlottedUiElement elementToPlot,
                                                     String postfix) {
        var elementBoundingBoxesByLabel = elementToPlot.boundingBoxesByIds();
        drawBoundingBoxes(resultingScreenshot, elementBoundingBoxesByLabel);
        if (debugImages.enabled()) {
            debugImages.save(resultingScreenshot, postfix);
        }
    }

    private record PlottedUiElement(String id, UiElement uiElement, Map<String, Rectangle> boundingBoxesByIds) {
    }

    record UiElementLocationInternalResult(boolean algorithmicMatchFound, boolean visualGroundingMatchFound,
                                           Rectangle boundingBox, UiElement elementUsedForLocation, BufferedImage screenshot) {
    }

    /** Whether the location steps save their intermediate screenshots, the colour of the boxes drawn on them and where they go. */
    record DebugImages(boolean enabled, Color boundingBoxColor, String folder) {
        void save(BufferedImage image, String postfix) {
            String timestamp = now().format(ofPattern("yyyy_MM_dd_HH_mm_ss_SSS"));
            var filePath = Paths.get(folder).resolve("%s_%s.png".formatted(timestamp, postfix)).toAbsolutePath();
            try {
                createDirectories(filePath.getParent());
                write(image, "png", filePath.toFile());
                LOG.info("Saved image {}", filePath.toAbsolutePath());
            } catch (IOException e) {
                String message = "Couldn't save screenshot %s.".formatted(filePath);
                LOG.error(message, e);
            }
        }
    }

    @Description("Represents the location of UI element on the screen.")
    public record LocatedElementInfo(
            @Description("The name of the element retrieved from DB and used during location.") String name,
            @Description("The ID of the UI element, in the same short form it was provided in.") String elementId,
            @Description("The X coordinate of the center point of UI element, normalized to the screen width in [0, 1000].")
            int centerXCoordinate,
            @Description("The Y coordinate of the center point of UI element, normalized to the screen height in [0, 1000].")
            int centerYCoordinate,
            @Description("The screen region where the UI element was identified, normalized to [0, 1000].")
            ScreenRegion elementScreenRegion) {
    }

    /**
     * Exception thrown when an element cannot be located on the screen.
     * This exception provides detailed information about why the location failed.
     */
    public static class ElementLocationException extends RuntimeException {
        private final ElementLocationStatus status;

        public ElementLocationException(String locationFailureDescriptionReason, ElementLocationStatus status) {
            super(locationFailureDescriptionReason);
            this.status = status;
        }

        public ElementLocationStatus getStatus() {
            return status;
        }

        public enum ElementLocationStatus {
            UNKNOWN_ELEMENT_ID,
            NO_ELEMENTS_FOUND_IN_DB,
            SIMILAR_ELEMENTS_IN_DB_BUT_SCORE_TOO_LOW,
            MODEL_COULD_NOT_SELECT_FROM_DB_CANDIDATES,
            ELEMENT_NOT_FOUND_ON_SCREEN_VISUAL_AND_ALGORITHMIC_FAILED,
            ELEMENT_NOT_FOUND_ON_SCREEN_VALIDATION_FAILED,
            UNKNOWN_ERROR
        }
    }
}
