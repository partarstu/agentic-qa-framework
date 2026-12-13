// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import io.avaje.inject.PostConstruct;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.ProcedureRepository;

import static java.util.Objects.requireNonNull;

/**
 * Startup migration that backfills missing {@code HAS_EFFECT}, {@code HAS_PREREQUISITE} and {@code HAS_NEGATED_EFFECT}
 * {@link org.quaia.knowledge_graph.model.node.PhraseEmbedding} nodes for legacy procedures
 * that were ingested before phrase-node creation was part of the ingestion pipeline.
 */
@Singleton
class PhraseNodeMigrationService {
    private static final Logger LOG = LoggerFactory.getLogger(PhraseNodeMigrationService.class);

    private final ProcedureRepository procedureRepository;
    private final PhraseEmbeddingRepository phraseEmbeddingRepository;
    private final KnowledgeIngestionService knowledgeIngestionService;

    PhraseNodeMigrationService(@NotNull ProcedureRepository procedureRepository,
                               @NotNull PhraseEmbeddingRepository phraseEmbeddingRepository,
                               @NotNull KnowledgeIngestionService knowledgeIngestionService) {
        this.procedureRepository = requireNonNull(procedureRepository, "procedureRepository");
        this.phraseEmbeddingRepository = requireNonNull(phraseEmbeddingRepository, "phraseEmbeddingRepository");
        this.knowledgeIngestionService = requireNonNull(knowledgeIngestionService, "knowledgeIngestionService");
    }

    @PostConstruct
    void migrateMissingPhraseNodes() {
        StartupDatabaseTasks.runUnlessDatabaseUnreachable("phrase node migration", () -> {
            forwardMigration();
            backwardRepair();
        });
    }

    /**
     * Forward pass: procedures with non-empty prerequisites/effects but no linked phrase nodes get phrase nodes created.
     */
    private void forwardMigration() {
        var orphans = procedureRepository.findWithMissingPhraseNodes();
        if (orphans.isEmpty()) {
            LOG.debug("Phrase node migration: all procedures have up-to-date phrase nodes");
            return;
        }
        LOG.info("Phrase node migration: found {} procedure(s) with missing HAS_EFFECT/HAS_PREREQUISITE nodes — backfilling", orphans.size());
        int migrated = 0;
        int failed = 0;
        for (var procedure : orphans) {
            try {
                phraseEmbeddingRepository.deleteForProcedure(procedure.id());
                knowledgeIngestionService.createAndSavePhraseNodes(procedure);
                migrated++;
                LOG.debug("Migrated phrase nodes for procedure '{}' (id={})", procedure.description(), procedure.id());
            } catch (Exception e) {
                var msg = "Phrase node migration failed for procedure '%s' (id=%s)".formatted(procedure.description(), procedure.id());
                LOG.error(msg, e);
                failed++;
            }
        }
        if (failed > 0) {
            LOG.error("Phrase node migration failed: {}/{} procedure(s) failed to migrate", failed, orphans.size());
            throw new IllegalStateException(
                    "Phrase node migration failed for %d procedure(s) — startup aborted. Check logs above for details.".formatted(failed));
        }
        LOG.info("Phrase node migration complete: {}/{} procedure(s) migrated", migrated, orphans.size());
    }

    /** Repairs procedures whose node-property lists differ from their ordered phrase nodes, which are authoritative. */
    private void backwardRepair() {
        // Unlike the forward pass, a failure here never aborts the startup: the phrase nodes still hold the right values, so the
        // procedure stays usable and the repair is retried on the next start.
        var mismatches = procedureRepository.findWithPhrasePropertyMismatches();
        if (mismatches.isEmpty()) {
            LOG.debug("Phrase property repair: all procedure node properties are in sync with phrase nodes");
            return;
        }
        LOG.info("Phrase property repair: found {} procedure(s) with stale prerequisites/effects — repairing", mismatches.size());
        int repaired = 0;
        int failed = 0;
        for (var mismatch : mismatches) {
            try {
                procedureRepository.updatePhraseProperties(mismatch.procedure().id(), mismatch.phrasePrerequisites(), mismatch.phraseEffects(),
                        mismatch.phraseNegatedEffects());
                repaired++;
                LOG.debug("Repaired phrase properties for procedure '{}' (id={})", mismatch.procedure().description(), mismatch.procedure().id());
            } catch (Exception e) {
                var msg = "Phrase property repair failed for procedure '%s' (id=%s)".formatted(mismatch.procedure().description(), mismatch.procedure().id());
                LOG.warn(msg, e);
                failed++;
            }
        }
        if (failed > 0) {
            LOG.warn("Phrase property repair incomplete: {}/{} procedure(s) repaired, {} failed — startup continues, "
                    + "the phrase nodes remain authoritative and the repair is retried on the next start",
                    repaired, mismatches.size(), failed);
            return;
        }
        LOG.info("Phrase property repair complete: {}/{} procedure(s) repaired", repaired, mismatches.size());
    }
}
