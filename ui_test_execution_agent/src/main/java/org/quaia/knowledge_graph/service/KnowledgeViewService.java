// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import com.google.common.base.Enums;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.UiTestAgentConfig;
import org.quaia.knowledge_graph.model.node.Procedure.TimingProfile;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.ElementTile;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.GraphEdge;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.ResolutionView;
import org.quaia.knowledge_graph.service.KnowledgeViewService.ElementDetails.Appearance;
import org.quaia.knowledge_graph.service.KnowledgeViewService.ElementPage.Sort;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.GraphNode;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.KnowledgeSummary;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.ProcedureRef;
import org.quaia.knowledge_graph.service.KnowledgeViewService.WeeklyTrends.Week;
import org.quaia.knowledge_graph.model.node.ExecutionAnomaly;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.StepResolution;
import org.quaia.knowledge_graph.model.node.UiElement;
import org.quaia.knowledge_graph.model.node.UiElement.Screenshot;
import org.quaia.knowledge_graph.model.node.UiElement.UiElementAppearance;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository;
import org.quaia.knowledge_graph.repository.KnowledgeViewRepository.TrendRow;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import org.quaia.knowledge_graph.repository.ProcedureUsageByTestCaseTrackingRepository;
import org.quaia.knowledge_graph.repository.UiElementRepository;

import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static java.time.DayOfWeek.MONDAY;
import static java.time.ZoneOffset.UTC;
import static java.time.temporal.TemporalAdjusters.previousOrSame;

/** Answers the questions of the panel's *Knowledge* tab from the graph, within the fixed caps of each view. */
@Singleton
public class KnowledgeViewService {
    public static final int MAX_SEARCH_HITS = 50;
    public static final int MAX_MAP_NODES = 300;
    public static final int MAX_OVERVIEW_NODES = 5000;
    public static final int ELEMENT_PAGE_SIZE = 60;
    static final int MAX_CHOSEN_FOR = 20;
    private static final int MAX_FAILURE_HINTS = 200;
    // Edges grow with the nodes they connect; four per node bounds the densest graphs the views can still draw
    private static final int EDGES_PER_NODE = 4;

    private final KnowledgeViewRepository viewRepository;
    private final ProcedureRepository procedureRepository;
    private final ProcedureUsageByTestCaseTrackingRepository usageRepository;
    private final UiElementRepository elementRepository;
    private final UiTestAgentConfig config;
    private final InstantSource clock;

    @Inject
    KnowledgeViewService(KnowledgeViewRepository viewRepository, ProcedureRepository procedureRepository,
                         ProcedureUsageByTestCaseTrackingRepository usageRepository, UiElementRepository elementRepository,
                         UiTestAgentConfig config) {
        this(viewRepository, procedureRepository, usageRepository, elementRepository, config, InstantSource.system());
    }

    public KnowledgeViewService(@NotNull KnowledgeViewRepository viewRepository, @NotNull ProcedureRepository procedureRepository,
                                @NotNull ProcedureUsageByTestCaseTrackingRepository usageRepository,
                                @NotNull UiElementRepository elementRepository, @NotNull UiTestAgentConfig config,
                                @NotNull InstantSource clock) {
        this.viewRepository = viewRepository;
        this.procedureRepository = procedureRepository;
        this.usageRepository = usageRepository;
        this.elementRepository = elementRepository;
        this.config = config;
        this.clock = clock;
    }

    public KnowledgeSummary summary() {
        return viewRepository.summary();
    }

    public SearchResults search(@NotNull String query) {
        var hits = viewRepository.search(query, MAX_SEARCH_HITS + 1);
        return new SearchResults(capped(hits, MAX_SEARCH_HITS), hits.size() > MAX_SEARCH_HITS);
    }

    public Optional<GraphSlice> neighbourhood(@NotNull UUID procedureId) {
        var nodes = viewRepository.neighbourhood(procedureId, MAX_MAP_NODES + 1);
        return nodes.isEmpty() ? Optional.empty() : Optional.of(slice(nodes, MAX_MAP_NODES));
    }

    public Optional<TestCaseLens> testCaseLens(@NotNull String testCaseName) {
        var nodes = viewRepository.testCaseLens(testCaseName, MAX_MAP_NODES + 1);
        if (nodes.isEmpty()) {
            return Optional.empty();
        }
        var latestRun = viewRepository.latestRunPath(testCaseName, MAX_MAP_NODES);
        return Optional.of(new TestCaseLens(slice(nodes, MAX_MAP_NODES),
                latestRun.map(KnowledgeViewRepository.LatestRun::runId).orElse(null),
                latestRun.map(KnowledgeViewRepository.LatestRun::procedureIds).orElse(List.of())));
    }

    public GraphSlice overview() {
        return slice(viewRepository.overview(MAX_OVERVIEW_NODES + 1), MAX_OVERVIEW_NODES);
    }

    public Optional<ProcedureDetails> procedureDetails(@NotNull UUID procedureId) {
        var procedure = procedureRepository.findById(procedureId);
        var extras = viewRepository.procedureExtras(procedureId);
        if (procedure.isEmpty() || extras.isEmpty()) {
            return Optional.empty();
        }
        var found = procedure.get();
        return Optional.of(new ProcedureDetails(found.id(), found.description(), found.isAtomic(), found.isPrecondition(),
                found.optional(), found.prerequisites(), found.effects(), found.negatedEffects(), found.testData(),
                found.expectedResults(), found.additionalInfo(), found.createdAt(), found.updatedAt(), extras.get().successCount(),
                found.timingProfile(), refs(procedureRepository.findParents(procedureId)),
                refs(procedureRepository.findChildrenOrdered(procedureId)), extras.get().target(),
                usageRepository.findTestCasesUsingProcedure(procedureId), extras.get().recentAnomalies(),
                viewRepository.resolutionsChoosing(procedureId, MAX_CHOSEN_FOR)));
    }

    public ElementPage elements(@NotNull Sort sort, int offset) {
        var tiles = viewRepository.elements(sort, offset, ELEMENT_PAGE_SIZE + 1);
        return new ElementPage(capped(tiles, ELEMENT_PAGE_SIZE), offset, tiles.size() > ELEMENT_PAGE_SIZE);
    }

    public Optional<ElementDetails> elementDetails(@NotNull UUID elementId) {
        var extras = viewRepository.elementExtras(elementId);
        var element = elementRepository.findById(elementId);
        if (extras.isEmpty() || element.isEmpty()) {
            return Optional.empty();
        }
        var appearances = elementRepository.findExpiredAppearances(elementId).stream()
                .map(appearance -> new Appearance(appearance.id(), appearance.ownDescription(), appearance.anchorsDescription(),
                        appearance.parentElementSummary(), appearance.validFrom(), appearance.validTo(), appearance.screenshot() != null))
                .toList();
        var found = element.get();
        return Optional.of(new ElementDetails(extras.get().tile(), found.description(), found.locationDetails(),
                found.parentElementSummary(), extras.get().targetedBy(), appearances));
    }

    public Optional<Screenshot> elementScreenshot(@NotNull UUID elementId) {
        return elementRepository.findById(elementId).map(UiElement::screenshot);
    }

    public Optional<Screenshot> appearanceScreenshot(@NotNull UUID elementId, @NotNull UUID appearanceId) {
        return elementRepository.findExpiredAppearances(elementId).stream()
                .filter(appearance -> appearance.id().equals(appearanceId))
                .findFirst()
                .map(UiElementAppearance::screenshot);
    }

    /** Returns the given number of ISO weeks in UTC up to the current one, each present even without events. */
    public WeeklyTrends trends(int weeks) {
        var currentWeek = LocalDate.ofInstant(clock.instant(), UTC).with(previousOrSame(MONDAY));
        var firstWeek = currentWeek.minusWeeks(weeks - 1L);
        var rowsByWeek = new HashMap<LocalDate, List<TrendRow>>();
        viewRepository.trendRows(firstWeek, firstWeek.atStartOfDay(UTC).toInstant())
                .forEach(row -> rowsByWeek.computeIfAbsent(row.week(), _ -> new ArrayList<>()).add(row));
        var result = new ArrayList<Week>(weeks);
        for (var week = firstWeek; !week.isAfter(currentWeek); week = week.plusWeeks(1)) {
            result.add(weekOf(week, rowsByWeek.getOrDefault(week, List.of())));
        }
        return new WeeklyTrends(result);
    }

    public Optional<FailureHistory> failures(@NotNull UUID procedureId) {
        return procedureRepository.findById(procedureId)
                .map(procedure -> new FailureHistory(new ProcedureRef(procedure.id(), procedure.description()),
                        config.getFailureHintsStaleDays(), viewRepository.failureHints(procedureId, MAX_FAILURE_HINTS)));
    }

    private static Week weekOf(LocalDate start, List<TrendRow> rows) {
        int procedures = 0;
        var anomalies = new EnumMap<ExecutionAnomaly.Kind, Integer>(ExecutionAnomaly.Kind.class);
        var resolutions = new EnumMap<StepResolution.Source, Integer>(StepResolution.Source.class);
        var outcomes = new EnumMap<StepResolution.Outcome, Integer>(StepResolution.Outcome.class);
        for (var row : rows) {
            int count = Math.toIntExact(row.count());
            switch (row.series()) {
                case "PROCEDURES" -> procedures += count;
                case "ANOMALIES" -> addCount(anomalies, ExecutionAnomaly.Kind.class, row.key(), count);
                case "RESOLUTIONS" -> addCount(resolutions, StepResolution.Source.class, row.key(), count);
                case "OUTCOMES" -> addCount(outcomes, StepResolution.Outcome.class, row.key(), count);
                default -> throw new IllegalStateException("Unknown trend series: %s".formatted(row.series()));
            }
        }
        return new Week(start, procedures, anomalies, resolutions, outcomes);
    }

    // A value the graph holds but this version does not know, e.g. from a newer agent, is left out rather than failing the view
    private static <E extends Enum<E>> void addCount(Map<E, Integer> counts, Class<E> type, @Nullable String key, int count) {
        if (key != null) {
            Enums.getIfPresent(type, key).toJavaUtil().ifPresent(value -> counts.merge(value, count, Integer::sum));
        }
    }

    private GraphSlice slice(List<GraphNode> nodes, int cap) {
        var kept = capped(nodes, cap);
        return new GraphSlice(kept, viewRepository.edgesBetween(kept, cap * EDGES_PER_NODE), nodes.size() > cap);
    }

    private static <T> List<T> capped(List<T> rows, int cap) {
        return rows.size() > cap ? rows.subList(0, cap) : rows;
    }

    private static List<ProcedureRef> refs(List<Procedure> procedures) {
        return procedures.stream().map(procedure -> new ProcedureRef(procedure.id(), procedure.description())).toList();
    }

    /** A UI element with its descriptions, the procedures targeting it and its expired appearances, newest first, without image bytes. */
    record ElementDetails(ElementTile tile, String description, String locationDetails, String parentElementSummary,
                                 List<ProcedureRef> targetedBy, List<Appearance> appearances) {

        public ElementDetails {
            targetedBy = List.copyOf(targetedBy);
            appearances = List.copyOf(appearances);
        }

        public record Appearance(UUID id, String ownDescription, String anchorsDescription, String parentElementSummary,
                                 @Nullable Instant validFrom, Instant validTo, boolean hasScreenshot) {
        }
    }

    public record ElementPage(List<ElementTile> elements, int offset, boolean hasMore) {

        public ElementPage {
            elements = List.copyOf(elements);
        }

        /** The orders the element gallery offers; each puts the elements that need attention first. */
        public enum Sort { STABILITY, UPDATED, RETRIES }
    }

    /**
     * The failure hints of a procedure, current ones first; hints that expired more than {@code staleDays} ago are deleted at startup
     * and so are missing.
     */
    public record FailureHistory(ProcedureRef procedure, int staleDays, List<Hint> hints) {

        public FailureHistory {
            hints = List.copyOf(hints);
        }

        /** A hint with an empty resolution is unresolved; {@code expiredAt} is null while it is current. */
        public record Hint(UUID id, String category, String symptom, String resolution, int occurrences, Instant lastOccurred,
                           @Nullable Instant expiredAt, String mode) {
        }
    }

    /** A part of the graph; {@code capped} tells that nodes beyond the view's cap were left out. */
    public record GraphSlice(List<GraphNode> nodes, List<GraphEdge> edges, boolean capped) {

        public GraphSlice {
            nodes = List.copyOf(nodes);
            edges = List.copyOf(edges);
        }
    }

    /**
     * A procedure as the details panel shows it; {@code timing} holds the last success, and {@code chosenFor} the newest step
     * resolutions that chose it.
     */
    public record ProcedureDetails(UUID id, String description, boolean atomic, boolean precondition, boolean optional,
                                   List<String> prerequisites, List<String> effects, List<String> negatedEffects, List<String> testData,
                                   String expectedResults, @Nullable String additionalInfo, Instant createdAt, Instant updatedAt,
                                   long successCount, @Nullable TimingProfile timing, List<ProcedureRef> parents,
                                   List<ProcedureRef> children, @Nullable ElementRef target, List<String> testCases,
                                   List<Anomaly> recentAnomalies, List<ResolutionView> chosenFor) {

        public ProcedureDetails {
            prerequisites = List.copyOf(prerequisites);
            effects = List.copyOf(effects);
            negatedEffects = List.copyOf(negatedEffects);
            testData = List.copyOf(testData);
            parents = List.copyOf(parents);
            children = List.copyOf(children);
            testCases = List.copyOf(testCases);
            recentAnomalies = List.copyOf(recentAnomalies);
            chosenFor = List.copyOf(chosenFor);
        }

        public record ElementRef(UUID id, String name) {
        }

        public record Anomaly(String kind, Instant occurredAt, @Nullable String testCaseName, String details) {
        }
    }

    public record SearchResults(List<GraphNode> hits, boolean capped) {

        public SearchResults {
            hits = List.copyOf(hits);
        }
    }

    /** A test case with the procedures it uses, and the procedures its latest recorded run chose in the order of its items. */
    record TestCaseLens(GraphSlice slice, @Nullable UUID latestRunId, List<UUID> latestRunPath) {

        public TestCaseLens {
            latestRunPath = List.copyOf(latestRunPath);
        }
    }

    /** Knowledge growth and run quality per ISO week in UTC, oldest week first, with a row for every week of the range. */
    public record WeeklyTrends(List<Week> weeks) {

        public WeeklyTrends {
            weeks = List.copyOf(weeks);
        }

        /** The counts of the week starting on Monday {@code start}; a kind or a source without events is missing from its map. */
        public record Week(LocalDate start, int proceduresCreated, Map<ExecutionAnomaly.Kind, Integer> anomalies,
                           Map<StepResolution.Source, Integer> resolutions, Map<StepResolution.Outcome, Integer> outcomes) {
            public Week {
                anomalies = Map.copyOf(anomalies);
                resolutions = Map.copyOf(resolutions);
                outcomes = Map.copyOf(outcomes);
            }
        }
    }
}
