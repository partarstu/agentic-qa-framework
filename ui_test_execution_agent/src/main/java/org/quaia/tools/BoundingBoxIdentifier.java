// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import org.apache.commons.math3.ml.clustering.Cluster;
import org.apache.commons.math3.ml.clustering.Clusterable;
import org.apache.commons.math3.ml.clustering.DBSCANClusterer;
import org.apache.commons.math3.ml.distance.DistanceMeasure;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.UiTestAgentConfig;
import org.quaia.agents.UiElementGrounder;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.tools.ElementLocatorTools.DebugImages;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

import static java.lang.Thread.currentThread;
import static java.time.Duration.between;
import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.stream.IntStream.range;
import static org.quaia.core.utils.CommonUtils.getFutureResult;
import static org.quaia.core.utils.CommonUtils.isNotBlank;
import static org.quaia.core.utils.ImageUtils.cloneImage;
import static org.quaia.core.utils.ImageUtils.getRescaledBox;
import static org.quaia.core.utils.ImageUtils.getScalingRatio;
import static org.quaia.core.utils.ImageUtils.scaleImage;
import static org.quaia.utils.BoundingBoxUtil.calculateIoU;
import static org.quaia.utils.BoundingBoxUtil.drawBoundingBox;

/** Finds the bounding boxes of a UI element on a screenshot by visual grounding, merging the boxes of several votes by clustering. */
final class BoundingBoxIdentifier {
    private static final Logger LOG = LoggerFactory.getLogger(BoundingBoxIdentifier.class);

    private final UiElementGrounder uiElementGrounder;
    private final UiTestAgentConfig uiTestAgentConfig;
    private final DebugImages debugImages;

    BoundingBoxIdentifier(UiElementGrounder uiElementGrounder, UiTestAgentConfig uiTestAgentConfig, DebugImages debugImages) {
        this.uiElementGrounder = uiElementGrounder;
        this.uiTestAgentConfig = uiTestAgentConfig;
        this.debugImages = debugImages;
    }

    static String elementInfo(String name, String description, String locationDetails, @Nullable String elementTestData) {
        if (isNotBlank(elementTestData)) {
            return "%s. %s. %s. This element is data-dependent, available specific data for this element: %s"
                    .formatted(name, description, locationDetails, elementTestData);
        } else {
            return "%s. %s. %s".formatted(name, description, locationDetails);
        }
    }

    List<Rectangle> identify(UiElement element, BufferedImage wholeScreenshot, String elementTestData) {
        var startTime = Instant.now();
        LOG.info("Asking sub-agent to identify bounding boxes for element '{}'.", element.name());
        try {
            var scalingRatio = getScalingRatio(wholeScreenshot, uiTestAgentConfig.getBboxScreenshotLongestAllowedDimensionPixels(),
                    uiTestAgentConfig.getBboxScreenshotMaxSizeMegapixels());
            var imageToSend = scalingRatio < 1.0 ? scaleImage(wholeScreenshot, scalingRatio) : wholeScreenshot;
            var elementInfo = elementInfo(element.name(), element.description(), element.locationDetails(),
                    element.isDataDependent() ? elementTestData : null);
            int voteCount = uiTestAgentConfig.getElementLocatorVisualGroundingVoteCount();
            var screenshotBounds = new Rectangle(wholeScreenshot.getWidth(), wholeScreenshot.getHeight());
            try (var executor = newVirtualThreadPerTaskExecutor()) {
                List<Callable<List<Rectangle>>> tasks = range(0, voteCount)
                        .mapToObj(_ -> (Callable<List<Rectangle>>) () -> uiElementGrounder.locate(elementInfo, imageToSend))
                        .toList();
                List<Rectangle> allBoundingBoxes = executor.invokeAll(tasks).stream()
                        .map(future -> getFutureResult(future, "getting bounding boxes from vision model"))
                        .flatMap(Optional::stream)
                        .flatMap(Collection::stream)
                        .map(bb -> scalingRatio < 1.0 ? getRescaledBox(bb, scalingRatio) : bb)
                        // A model answering in another coordinate space than configured yields boxes off the screen
                        .filter(bb -> screenshotBounds.contains(bb.getCenterX(), bb.getCenterY()))
                        .map(screenshotBounds::intersection)
                        .filter(bb -> bb.width > 0 && bb.height > 0)
                        .toList();
                saveWithBoxes(wholeScreenshot, allBoundingBoxes, "vision_identified_boxes_before_clustering");
                if (allBoundingBoxes.isEmpty()) {
                    return List.of();
                }
                if (voteCount <= 1) {
                    LOG.info("Model identified {} bounding boxes", allBoundingBoxes.size());
                    return allBoundingBoxes;
                }
                var result = clustered(allBoundingBoxes);
                saveWithBoxes(wholeScreenshot, result, "vision_identified_boxes_after_clustering");
                LOG.info("Model identified {} bounding boxes with {} votes, resulting in {} common regions", allBoundingBoxes.size(),
                        voteCount, result.size());
                return result;
            } catch (InterruptedException e) {
                currentThread().interrupt();
                LOG.error("Got interrupted while collecting bounding boxes from the model", e);
                return List.of();
            }
        } finally {
            LOG.info("Finished identifying bounding boxes using vision in {} ms", between(startTime, Instant.now()).toMillis());
        }
    }

    private List<Rectangle> clustered(List<Rectangle> boundingBoxes) {
        DBSCANClusterer<RectangleAdapter> clusterer =
                new DBSCANClusterer<>(uiTestAgentConfig.getBboxClusteringMinIntersectionRatio(), 0, new IoUDistance());
        List<RectangleAdapter> points = boundingBoxes.stream().map(RectangleAdapter::new).toList();
        List<Cluster<RectangleAdapter>> clusters = clusterer.cluster(points);
        return clusters.stream()
                .map(cluster -> averageBoundingBox(cluster.getPoints().stream().map(RectangleAdapter::getRectangle).toList()))
                .toList();
    }

    private void saveWithBoxes(BufferedImage screenshot, List<Rectangle> boxes, String postfix) {
        if (debugImages.enabled()) {
            var imageWithBoxes = cloneImage(screenshot);
            boxes.forEach(box -> drawBoundingBox(imageWithBoxes, box, debugImages.boundingBoxColor()));
            debugImages.save(imageWithBoxes, postfix);
        }
    }

    private static Rectangle averageBoundingBox(List<Rectangle> boxes) {
        if (boxes.isEmpty()) {
            return new Rectangle();
        }
        int x = (int) boxes.stream().mapToDouble(Rectangle::getX).average().orElse(0);
        int y = (int) boxes.stream().mapToDouble(Rectangle::getY).average().orElse(0);
        int width = (int) boxes.stream().mapToDouble(Rectangle::getWidth).average().orElse(0);
        int height = (int) boxes.stream().mapToDouble(Rectangle::getHeight).average().orElse(0);
        return new Rectangle(x, y, width, height);
    }

    private static final class RectangleAdapter implements Clusterable {
        private final Rectangle rectangle;
        private final double[] points;

        private RectangleAdapter(Rectangle rectangle) {
            this.rectangle = rectangle;
            this.points = new double[]{rectangle.x, rectangle.y, rectangle.width, rectangle.height};
        }

        private Rectangle getRectangle() {
            return rectangle;
        }

        @Override
        public double[] getPoint() {
            return points;
        }
    }

    private static final class IoUDistance implements DistanceMeasure {
        @Override
        public double compute(double[] a, double[] b) {
            Rectangle r1 = new Rectangle((int) a[0], (int) a[1], (int) a[2], (int) a[3]);
            Rectangle r2 = new Rectangle((int) b[0], (int) b[1], (int) b[2], (int) b[3]);
            return 1 - calculateIoU(r1, r2);
        }
    }
}
