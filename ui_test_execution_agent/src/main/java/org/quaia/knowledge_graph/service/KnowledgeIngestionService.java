// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import jakarta.inject.Singleton;

import dev.langchain4j.data.embedding.Embedding;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding.PhraseType;
import org.quaia.knowledge_graph.repository.PhraseEmbeddingRepository;
import org.quaia.knowledge_graph.repository.ProcedureRepository;
import org.quaia.knowledge_graph.repository.SatisfiesEdgeRepository;
import org.quaia.knowledge_graph.repository.Neo4jRepositorySupport;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * Service for ingesting collected procedures into the knowledge graph.
 *
 * <p>Accepts {@link IngestionNode} trees produced by the dialog layer. The ingestion process:</p>
 * <ol>
 *   <li>Collects all descriptions needing embeddings</li>
 *   <li>Generates embeddings in batch</li>
 *   <li>Persists Procedure nodes via the embedding store</li>
 *   <li>Creates CONTAINS relationships for parent-child hierarchies</li>
 *   <li>Creates TARGETS relationships for atomic steps with UI elements</li>
 *   <li>Batch-creates PhraseEmbedding nodes for all prerequisites, effects and negated effects</li>
 *   <li>Invalidates the decomposition cache</li>
 * </ol>
 */
@Singleton
public class KnowledgeIngestionService {
    private static final Logger LOG = LoggerFactory.getLogger(KnowledgeIngestionService.class);

    private final ProcedureRepository procedureRepository;
    private final EmbeddingService embeddingService;
    private final DecompositionService decompositionService;
    private final SatisfiesEdgeRepository satisfiesEdgeRepository;
    private final FailureContextService failureContextService;
    private final PhraseEmbeddingRepository phraseEmbeddingRepository;
    private final Neo4jRepositorySupport repositorySupport;

    public KnowledgeIngestionService(ProcedureRepository procedureRepository,
                                     EmbeddingService embeddingService,
                                     DecompositionService decompositionService,
                                     SatisfiesEdgeRepository satisfiesEdgeRepository,
                                     FailureContextService failureContextService,
                                     PhraseEmbeddingRepository phraseEmbeddingRepository,
                                     Neo4jRepositorySupport repositorySupport) {
        this.procedureRepository = requireNonNull(procedureRepository, "procedureRepository");
        this.embeddingService = requireNonNull(embeddingService, "embeddingService");
        this.decompositionService = requireNonNull(decompositionService, "decompositionService");
        this.satisfiesEdgeRepository = requireNonNull(satisfiesEdgeRepository, "satisfiesEdgeRepository");
        this.failureContextService = requireNonNull(failureContextService, "failureContextService");
        this.phraseEmbeddingRepository = requireNonNull(phraseEmbeddingRepository, "phraseEmbeddingRepository");
        this.repositorySupport = requireNonNull(repositorySupport, "repositorySupport");
    }

    /**
     * Ingests a complete procedure tree into the knowledge graph.
     * All DB writes — procedure nodes, CONTAINS/TARGETS relationships, and phrase embedding nodes —
     * are committed in a single Neo4j transaction so they are atomically visible or absent together.
     *
     * @param node the ingestion node tree from the dialog
     * @return the UUID of the root procedure created or referenced
     */
    public UUID ingest(IngestionNode node) {
        requireNonNull(node, "node");
        String description = nodeDescription(node);
        LOG.info("Starting ingestion of procedure: '{}'", description);

        try {
            List<String> descriptions = collectDescriptions(node);
            LOG.debug("Collected {} description(s) for embedding", descriptions.size());

            List<Embedding> embeddings = embeddingService.embedBatch(descriptions);
            var embeddingIterator = embeddings.iterator();

            var pendingNodes = new ArrayList<PendingNode>();
            var pendingContains = new ArrayList<PendingContains>();
            var pendingTargets = new ArrayList<PendingTargets>();
            var pendingPhraseTexts = new ArrayList<PendingPhraseTexts>();
            UUID rootId = ingestRecursive(node, null, 0, embeddingIterator, pendingNodes, pendingContains, pendingTargets, pendingPhraseTexts);

            // Embed all phrase texts before opening the tx so the external API call is outside the transaction
            var pendingPhraseNodes = buildAllPhraseNodes(pendingPhraseTexts);

            // Single transaction: procedure nodes + relationships + phrase nodes
            repositorySupport.executeComplexWriteQuery(tx -> {
                pendingNodes.forEach(pn -> procedureRepository.save(pn.procedure(), pn.embedding().vector(), tx));
                pendingContains.forEach(r -> procedureRepository.linkToParent(r.childId(), r.parentId(), r.sequence(), tx));
                pendingTargets.forEach(r -> procedureRepository.linkToUiElement(r.spId(), r.elId(), tx));
                pendingPhraseNodes.forEach(ppn -> phraseEmbeddingRepository.saveBatchForProcedure(ppn.procedureId(), ppn.prerequisites(), ppn.effects(), ppn.negatedEffects(), tx));
            });

            decompositionService.invalidateCache();
            LOG.info("Successfully ingested procedure '{}' (id={}) and invalidated decomposition cache", description, rootId);
            return rootId;

        } catch (Exception e) {
            LOG.error("Failed to ingest procedure '{}': {}", description, e.getMessage(), e);
            throw new RuntimeException("Knowledge ingestion failed: " + e.getMessage(), e);
        }
    }

    /**
     * Updates an existing complete procedure tree in the knowledge graph.
     *
     * @param existingId the UUID of the existing Procedure to update
     * @param node       the ingestion node with updated values
     */
    public void update(UUID existingId, IngestionNode node) {
        requireNonNull(node, "node");
        requireNonNull(existingId, "existingId");
        String description = nodeDescription(node);
        LOG.info("Starting update of procedure: '{}' (id={})", description, existingId);

        try {
            List<String> descriptions = collectDescriptions(node);
            List<Embedding> embeddings = embeddingService.embedBatch(descriptions);
            var embeddingIterator = embeddings.iterator();

            updateRecursive(existingId, node, null, 0, embeddingIterator);

            decompositionService.invalidateCache();
            failureContextService.cleanupOrphanedFailureContexts();
            LOG.info("Successfully updated procedure '{}' (id={})", description, existingId);
        } catch (Exception e) {
            LOG.error("Failed to update procedure '{}': {}", description, e.getMessage(), e);
            throw new RuntimeException("Knowledge update failed: " + e.getMessage(), e);
        }
    }

    /**
     * Deletes a single procedure node and its phrase embeddings in one atomic transaction.
     * Child procedures linked via {@code CONTAINS} are preserved; only the node itself and its edges are removed.
     */
    public void deleteProcedure(UUID procedureId) {
        requireNonNull(procedureId, "procedureId");
        LOG.info("Deleting procedure with id={}", procedureId);
        repositorySupport.executeComplexWriteQuery(tx -> {
            phraseEmbeddingRepository.deleteForProcedure(procedureId, tx);
            procedureRepository.deleteProcedure(procedureId, tx);
        });
        decompositionService.invalidateCache();
        LOG.info("Procedure deleted successfully: id={}", procedureId);
    }

    /**
     * Ingests multiple procedure trees in sequence.
     */
    public void ingestAll(List<IngestionNode> nodes) {
        requireNonNull(nodes, "nodes");
        LOG.info("Starting batch ingestion of {} procedure(s)", nodes.size());
        for (IngestionNode node : nodes) {
            ingest(node);
        }
        LOG.info("Batch ingestion completed successfully");
    }

    private List<String> collectDescriptions(IngestionNode node) {
        List<String> descriptions = new ArrayList<>();
        collectDescriptionsRecursive(node, descriptions);
        return descriptions;
    }

    private void collectDescriptionsRecursive(IngestionNode node, List<String> descriptions) {
        switch (node) {
            case IngestionNode.ExistingReference ignored -> {} // referenced procedures don't need a new embedding
            case IngestionNode.NewProcedure np -> {
                descriptions.add(np.procedure().description());
                for (IngestionNode child : np.children()) {
                    collectDescriptionsRecursive(child, descriptions);
                }
            }
        }
    }

    /**
     * Phase 1 of ingestion: recursively collects all new Procedure nodes with their embeddings,
     * all pending CONTAINS/TARGETS relationships, and all pending phrase texts — without touching the database.
     * Phase 2 (in {@link #ingest}) saves nodes in a single batch, then creates relationships and phrase nodes.
     */
    private UUID ingestRecursive(IngestionNode node, UUID parentId, int sequence,
                                 Iterator<Embedding> embeddingIterator,
                                 List<PendingNode> pendingNodes,
                                 List<PendingContains> pendingContains,
                                 List<PendingTargets> pendingTargets,
                                 List<PendingPhraseTexts> pendingPhraseTexts) {
        return switch (node) {
            case IngestionNode.ExistingReference ref -> {
                if (parentId != null) {
                    pendingContains.add(new PendingContains(ref.existingProcedureId(), parentId, sequence));
                }
                yield ref.existingProcedureId();
            }
            case IngestionNode.NewProcedure np -> {
                Procedure procedure = np.procedure();
                Embedding embedding = embeddingIterator.next();
                pendingNodes.add(new PendingNode(procedure, embedding));
                pendingPhraseTexts.add(PendingPhraseTexts.of(procedure));
                LOG.debug("Collected Procedure '{}' (id={}, atomic={})", procedure.description(), procedure.id(), procedure.isAtomic());

                if (parentId != null) {
                    pendingContains.add(new PendingContains(procedure.id(), parentId, sequence));
                }
                if (np.procedure().isAtomic() && np.targetUiElementId() != null) {
                    pendingTargets.add(new PendingTargets(procedure.id(), np.targetUiElementId()));
                }

                int childSequence = 0;
                for (IngestionNode child : np.children()) {
                    ingestRecursive(child, procedure.id(), childSequence++, embeddingIterator, pendingNodes, pendingContains, pendingTargets, pendingPhraseTexts);
                }
                yield procedure.id();
            }
        };
    }

    /**
     * Batch-embeds all phrase texts across the whole procedure tree in one call and returns
     * ready-to-persist {@link PhraseEmbedding} nodes without writing to the database.
     * The caller is responsible for persisting them inside a transaction.
     */
    private List<PendingPhraseNodes> buildAllPhraseNodes(List<PendingPhraseTexts> pendingPhraseTexts) {
        var allPhrases = new ArrayList<String>();
        for (var pp : pendingPhraseTexts) {
            allPhrases.addAll(pp.prerequisites());
            allPhrases.addAll(pp.effects());
            allPhrases.addAll(pp.negatedEffects());
        }
        if (allPhrases.isEmpty()) {
            return List.of();
        }
        var phraseEmbeddings = embeddingService.embedBatch(allPhrases);

        var result = new ArrayList<PendingPhraseNodes>(pendingPhraseTexts.size());
        int offset = 0;
        for (var pp : pendingPhraseTexts) {
            var prereqNodes = buildPhraseNodes(pp.prerequisites(), phraseEmbeddings, offset, PhraseType.PREREQUISITE);
            offset += pp.prerequisites().size();
            var effectNodes = buildPhraseNodes(pp.effects(), phraseEmbeddings, offset, PhraseType.EFFECT);
            offset += pp.effects().size();
            var negatedEffectNodes = buildPhraseNodes(pp.negatedEffects(), phraseEmbeddings, offset, PhraseType.NEGATED_EFFECT);
            offset += pp.negatedEffects().size();
            var phraseNodes = new PendingPhraseNodes(pp.procedureId(), prereqNodes, effectNodes, negatedEffectNodes);
            if (!phraseNodes.isEmpty()) {
                result.add(phraseNodes);
            }
        }
        return result;
    }

    /**
     * Embeds the phrases of a single procedure and returns ready-to-persist {@link PhraseEmbedding} nodes without writing to the
     * database.
     */
    private PendingPhraseNodes buildPhraseNodesForProcedure(Procedure procedure) {
        var phraseNodes = buildAllPhraseNodes(List.of(PendingPhraseTexts.of(procedure)));
        return phraseNodes.isEmpty() ? new PendingPhraseNodes(procedure.id(), List.of(), List.of(), List.of()) : phraseNodes.getFirst();
    }

    private static List<PhraseEmbedding> buildPhraseNodes(List<String> phrases, List<Embedding> embeddings, int offset, PhraseType type) {
        var result = new ArrayList<PhraseEmbedding>(phrases.size());
        for (int i = 0; i < phrases.size(); i++) {
            result.add(new PhraseEmbedding(UUID.randomUUID(), phrases.get(i), embeddings.get(offset + i).vector(), type));
        }
        return result;
    }

    private record PendingNode(Procedure procedure, Embedding embedding) {}

    private record PendingContains(UUID childId, UUID parentId, int sequence) {}

    private record PendingTargets(UUID spId, UUID elId) {}

    private record PendingPhraseTexts(UUID procedureId, List<String> prerequisites, List<String> effects, List<String> negatedEffects) {
        static PendingPhraseTexts of(Procedure procedure) {
            return new PendingPhraseTexts(procedure.id(), procedure.prerequisites(), procedure.effects(), procedure.negatedEffects());
        }
    }

    private record PendingPhraseNodes(UUID procedureId, List<PhraseEmbedding> prerequisites, List<PhraseEmbedding> effects,
                                      List<PhraseEmbedding> negatedEffects) {
        boolean isEmpty() {
            return prerequisites.isEmpty() && effects.isEmpty() && negatedEffects.isEmpty();
        }
    }

    private void updateRecursive(UUID existingId, IngestionNode node, UUID parentId, int sequence,
                                 Iterator<Embedding> embeddingIterator) {
        switch (node) {
            case IngestionNode.ExistingReference ref -> {
                if (parentId != null) {
                    procedureRepository.linkToParent(ref.existingProcedureId(), parentId, sequence);
                }
            }
            case IngestionNode.NewProcedure np -> {
                UUID currentId = existingId;
                Procedure procedure;

                if (currentId != null) {
                    var existingOpt = procedureRepository.findById(currentId);
                    if (existingOpt.isPresent()) {
                        procedure = np.procedure().withId(currentId, existingOpt.get().createdAt());
                    } else {
                        procedure = np.procedure();
                        currentId = procedure.id();
                    }
                } else {
                    procedure = np.procedure();
                    currentId = procedure.id();
                }

                Embedding embedding = embeddingIterator.next();
                // Build phrase nodes outside the tx — embedding generation is an external API call
                var phraseNodes = buildPhraseNodesForProcedure(procedure);
                final UUID idForTx = currentId;
                final Procedure finalProcedure = procedure;
                final float[] embeddingVector = embedding.vector();

                if (existingId != null) {
                    repositorySupport.executeComplexWriteQuery(tx -> {
                        procedureRepository.deleteTargets(idForTx, tx);
                        procedureRepository.removeContainsRelationships(idForTx, tx);
                        satisfiesEdgeRepository.deleteSatisfiesEdges(idForTx, tx);
                        procedureRepository.update(finalProcedure, embeddingVector, tx);
                        phraseEmbeddingRepository.deleteForProcedure(idForTx, tx);
                        phraseEmbeddingRepository.saveBatchForProcedure(idForTx, phraseNodes.prerequisites(), phraseNodes.effects(),
                                phraseNodes.negatedEffects(), tx);
                    });
                } else {
                    repositorySupport.executeComplexWriteQuery(tx -> {
                        procedureRepository.save(finalProcedure, embeddingVector, tx);
                        if (parentId != null) {
                            procedureRepository.linkToParent(idForTx, parentId, sequence, tx);
                        }
                        phraseEmbeddingRepository.saveBatchForProcedure(idForTx, phraseNodes.prerequisites(), phraseNodes.effects(),
                                phraseNodes.negatedEffects(), tx);
                    });
                }

                if (np.procedure().isAtomic() && np.targetUiElementId() != null) {
                    procedureRepository.linkToUiElement(currentId, np.targetUiElementId());
                }

                int childSequence = 0;
                for (IngestionNode child : np.children()) {
                    updateRecursive(null, child, currentId, childSequence++, embeddingIterator);
                }
            }
        }
    }

    void createAndSavePhraseNodes(Procedure procedure) {
        var phraseNodes = buildPhraseNodesForProcedure(procedure);
        if (phraseNodes.isEmpty()) {
            return;
        }
        phraseEmbeddingRepository.saveBatchForProcedure(procedure.id(), phraseNodes.prerequisites(), phraseNodes.effects(),
                phraseNodes.negatedEffects());
    }

    private static String nodeDescription(IngestionNode node) {
        return switch (node) {
            case IngestionNode.NewProcedure np -> np.procedure().description();
            case IngestionNode.ExistingReference ref -> ref.existingProcedureId().toString();
        };
    }

    /**
     * Tree structure for ingesting procedure hierarchies into the knowledge graph.
     * Wraps {@link Procedure} directly — no field duplication.
     */
    public sealed interface IngestionNode {

        /**
         * A new procedure to persist. The Procedure has null phrase embeddings — the ingestion
         * service generates them. {@code targetUiElementId} is carried separately because it
         * represents a TARGETS relationship, not a property of Procedure.
         */
        record NewProcedure(
                Procedure procedure,
                @Nullable UUID targetUiElementId,
                List<IngestionNode> children
        ) implements IngestionNode {
            public NewProcedure {
                children = children != null ? List.copyOf(children) : List.of();
            }
        }

        /**
         * A reference to an already-persisted procedure. Ingestion creates only a
         * CONTAINS relationship — no new node.
         */
        record ExistingReference(UUID existingProcedureId) implements IngestionNode {}
    }
}
