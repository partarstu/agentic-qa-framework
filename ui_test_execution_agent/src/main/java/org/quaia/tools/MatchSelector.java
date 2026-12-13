// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.BestUiElementMatchSelectionAgent;
import org.quaia.agents.BestUiElementMatchSelectionAgent.BestUiElementVisualMatchResult;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.tools.ElementLocatorTools.DebugImages;
import org.quaia.tools.ElementLocatorTools.UiElementLocationInternalResult;
import org.quaia.utils.UiCommonUtils;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkArgument;
import static java.lang.Thread.currentThread;
import static java.time.Duration.between;
import static java.util.Collections.max;
import static java.util.Comparator.comparingDouble;
import static java.util.Optional.empty;
import static java.util.Optional.of;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.IntStream.range;
import static java.util.stream.Stream.concat;
import static org.quaia.core.utils.CommonUtils.getFutureResult;
import static org.quaia.core.utils.ImageUtils.cloneImage;
import static org.quaia.core.utils.MarkdownSections.SECTION_LEVEL;
import static org.quaia.core.utils.MarkdownSections.bulletList;
import static org.quaia.core.utils.MarkdownSections.heading;
import static org.quaia.core.utils.MarkdownSections.joinSections;
import static org.quaia.core.utils.MarkdownSections.section;
import static org.quaia.core.utils.MarkdownSections.userMessageContents;
import static org.quaia.utils.BoundingBoxUtil.drawBoundingBoxes;
import static org.quaia.utils.UserMessageSections.SCREENSHOT_LABEL;

/** Selects the bounding box of a UI element among candidate regions, narrowing them by their intersections and letting the model vote. */
final class MatchSelector {
    private static final Logger LOG = LoggerFactory.getLogger(MatchSelector.class);

    private final BestUiElementMatchSelectionAgent bestUiElementMatchSelectionAgent;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final DebugImages debugImages;

    MatchSelector(BestUiElementMatchSelectionAgent bestUiElementMatchSelectionAgent, UiTestAgentConfig uiTestAgentConfig,
                  DebugImages debugImages) {
        this.bestUiElementMatchSelectionAgent = bestUiElementMatchSelectionAgent;
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.debugImages = debugImages;
    }

    static String getBestElementVisualMatchUserMessage(UiElement uiElement, String elementTestData, List<String> boundingBoxIds) {
        var elementSpecificData = uiElement.isDataDependent() ? elementTestData : null;
        return joinSections(
                section(SECTION_LEVEL, "Target element",
                        "%s. %s %s".formatted(uiElement.name(), uiElement.description(), uiElement.locationDetails())),
                section(SECTION_LEVEL, "Specific data of this data-dependent element", elementSpecificData),
                section(SECTION_LEVEL, "Bounding box IDs", bulletList(boundingBoxIds)),
                heading(SECTION_LEVEL, SCREENSHOT_LABEL));
    }

    @NotNull
    static List<Rectangle> getIntersections(List<Rectangle> firstSet, List<Rectangle> secondSet) {
        return firstSet.stream()
                .flatMap(r1 -> secondSet.stream()
                        .map(r1::intersection)
                        .filter(intersection -> !intersection.isEmpty()))
                .toList();
    }

    static Map<String, Rectangle> getBoxesWithIds(List<Rectangle> boundingBoxes) {
        Map<String, Rectangle> boxesWithIds = new LinkedHashMap<>();
        for (Rectangle box : boundingBoxes) {
            String id;
            do {
                id = randomUUID().toString().substring(0, 4);
            } while (boxesWithIds.containsKey(id));
            boxesWithIds.put(id, box);
        }
        return boxesWithIds;
    }

    @NotNull
    Optional<UiElementLocationInternalResult> chooseBestCommonMatch(UiElement matchingUiElement,
                                                                    String elementTestData,
                                                                    List<Rectangle> identifiedByVisionBoundingBoxes,
                                                                    BufferedImage wholeScreenshot,
                                                                    List<Rectangle> featureRects,
                                                                    List<Rectangle> templateRects) {
        LOG.info("Mapping provided by vision model results to the algorithmic ones");
        var visionAndFeatureIntersections = getIntersections(identifiedByVisionBoundingBoxes, featureRects);
        var visionAndTemplateIntersections = getIntersections(identifiedByVisionBoundingBoxes, templateRects);
        var bestIntersections = getIntersections(visionAndFeatureIntersections, visionAndTemplateIntersections);

        if (!bestIntersections.isEmpty()) {
            if (bestIntersections.size() > 1) {
                LOG.info("Found {} common vision model and algorithmic regions, using them for further refinement by " +
                        "the model.", bestIntersections.size());
                return of(selectUsingModel(matchingUiElement, elementTestData, bestIntersections, wholeScreenshot,
                        "intersection_all", true, true));
            } else {
                LOG.info("Found a single common vision model and common algorithmic region, returning it");
                return of(new UiElementLocationInternalResult(true, true, bestIntersections.getFirst(),
                        matchingUiElement, wholeScreenshot));
            }
        } else {
            var goodIntersections = Stream
                    .of(visionAndFeatureIntersections.stream(),
                            visionAndTemplateIntersections.stream())
                    .flatMap(Stream::distinct)
                    .toList();
            if (!goodIntersections.isEmpty()) {
                LOG.info("Found {} common regions between vision model and either template or feature matching algorithms, " +
                        "using them for further refinement by the model.", goodIntersections.size());
                return of(selectUsingModel(matchingUiElement, elementTestData, goodIntersections, wholeScreenshot,
                        "intersection_vision_and_one_algorithm", true, true));
            } else {
                LOG.info("Found no common regions between vision model and either template or feature matching algorithms");
                return empty();
            }
        }
    }

    UiElementLocationInternalResult chooseBestAlgorithmicMatch(UiElement matchingUiElement,
                                                               String elementTestData,
                                                               BufferedImage wholeScreenshot,
                                                               List<Rectangle> featureMatchedBoxes,
                                                               List<Rectangle> templateMatchedBoxes) {
        if (templateMatchedBoxes.isEmpty() && featureMatchedBoxes.isEmpty()) {
            LOG.info("No algorithmic matches provided for selection");
            return new UiElementLocationInternalResult(false, false, null, matchingUiElement, wholeScreenshot);
        }

        var algorithmicIntersections = getIntersections(templateMatchedBoxes, featureMatchedBoxes);
        if (!algorithmicIntersections.isEmpty()) {
            LOG.info("Found {} common detection regions between algorithmic matches, using them for further refinement by the model.",
                    algorithmicIntersections.size());
            return selectUsingModel(matchingUiElement, elementTestData, algorithmicIntersections, wholeScreenshot,
                    "intersection_feature_and_template", true, false);
        } else {
            LOG.info("Found no common detection regions between algorithmic matches, using all originally detected regions for " +
                    "further refinement by the model.");
            var combinedBoundingBoxes = concat(featureMatchedBoxes.stream(), templateMatchedBoxes.stream()).toList();
            return selectUsingModel(matchingUiElement, elementTestData, combinedBoundingBoxes, wholeScreenshot,
                    "all_feature_and_template", true, false);
        }
    }

    UiElementLocationInternalResult selectUsingModel(UiElement uiElement,
                                                     String elementTestData,
                                                     List<Rectangle> matchedBoundingBoxes,
                                                     BufferedImage screenshot, String matchAlgorithm,
                                                     boolean algorithmicSearchDone,
                                                     boolean visualGroundingDone) {
        var startTime = Instant.now();
        LOG.info("Selecting the best visual match for UI element '{}'", uiElement.name());
        try {
            var boxedAmount = matchedBoundingBoxes.size();
            checkArgument(boxedAmount > 0, "Amount of bounding boxes to plot must be > 0");
            Map<String, Rectangle> boxesWithIds = getBoxesWithIds(matchedBoundingBoxes);
            var resultingScreenshot = cloneImage(screenshot);
            drawBoundingBoxes(resultingScreenshot, boxesWithIds);
            if (debugImages.enabled()) {
                debugImages.save(resultingScreenshot, "model_selection_%s".formatted(matchAlgorithm));
            }

            var successfulIdentificationResults = getValidSuccessfulIdentificationResultsFromModelUsingQuorum(
                    uiElement, elementTestData, resultingScreenshot, new ArrayList<>(boxesWithIds.keySet()));
            LOG.info("Model provided {} successful identification results for the element '{}' with {} vote(s).",
                    successfulIdentificationResults.size(), uiElement.name(), uiTestAgentConfig.getElementLocatorValidationVoteCount());
            if (successfulIdentificationResults.isEmpty()) {
                return new UiElementLocationInternalResult(algorithmicSearchDone, visualGroundingDone, null, uiElement, screenshot);
            }
            var votesById = successfulIdentificationResults.stream()
                    .collect(groupingBy(r -> r.boundingBoxId().toLowerCase(), counting()));
            var maxVotes = max(votesById.values());
            var winners = votesById.entrySet().stream()
                    .filter(entry -> entry.getValue().equals(maxVotes))
                    .map(Map.Entry::getKey)
                    .toList();
            if (winners.size() > 1) {
                LOG.warn("Found multiple winners with {} votes for element '{}': {}. Selecting the one with the largest bounding box area.",
                        maxVotes, uiElement.name(), winners);
                return winners.stream()
                        .map(boxesWithIds::get)
                        .max(comparingDouble(box -> box.getWidth() * box.getHeight()))
                        .map(box -> new UiElementLocationInternalResult(true, true, box, uiElement, screenshot))
                        .orElseGet(() -> new UiElementLocationInternalResult(true, false, null, uiElement, screenshot));
            } else {
                return new UiElementLocationInternalResult(true, true, boxesWithIds.get(winners.getFirst()), uiElement, screenshot);
            }
        } finally {
            LOG.info("Finished selecting best matching UI element using model in {} ms", between(startTime, Instant.now()).toMillis());
        }
    }

    @NotNull
    private List<BestUiElementVisualMatchResult> getValidSuccessfulIdentificationResultsFromModelUsingQuorum(
            @NotNull UiElement uiElement,
            String elementTestData,
            @NotNull BufferedImage resultingScreenshot,
            @NotNull List<String> boxIds) {
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var prompt = getBestElementVisualMatchUserMessage(uiElement, elementTestData, boxIds);
            var boundingBoxColorName = UiCommonUtils.getColorName(debugImages.boundingBoxColor()).toLowerCase();

            List<Callable<BestUiElementVisualMatchResult>> tasks = range(0, uiTestAgentConfig.getElementLocatorValidationVoteCount())
                    .mapToObj(_ -> (Callable<BestUiElementVisualMatchResult>) () -> bestUiElementMatchSelectionAgent.executeAndGetResult(
                            () -> bestUiElementMatchSelectionAgent.selectBestElement(userMessageContents(prompt),
                                    bestUiElementMatchSelectionAgent.getImageContentCreator(uiTestAgentConfig)
                                            .createImageContent(resultingScreenshot),
                                    boundingBoxColorName)
                    ).getResultPayload())
                    .toList();
            return executor.invokeAll(tasks).stream()
                    .map(future -> getFutureResult(future, "UI element identification by the model"))
                    .flatMap(Optional::stream)
                    .filter(r -> r.success() && boxIds.contains(r.boundingBoxId()))
                    .toList();
        } catch (InterruptedException e) {
            currentThread().interrupt();
            LOG.error("Got interrupted while collecting UI element identification results by the model", e);
            return List.of();
        }
    }
}
