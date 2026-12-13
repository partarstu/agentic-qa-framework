// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph;

import jakarta.annotation.PreDestroy;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.config.scopes.UiAgentRequestScope;
import org.quaia.dto.panel.PanelEvent.ProcedureNode;
import org.quaia.knowledge_graph.model.node.PhraseEmbedding;
import org.quaia.knowledge_graph.model.node.Procedure;
import org.quaia.knowledge_graph.service.KnowledgeService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static com.google.common.base.Suppliers.memoize;
import static org.quaia.core.utils.CommonUtils.shutDownGracefully;

/** Reads the decomposition of a procedure for its execution: its atomic steps, its outline and the effects of its composites. */
@UiAgentRequestScope
public final class ProcedureOutline {
    private static final Logger LOG = LoggerFactory.getLogger(ProcedureOutline.class);
    private static final Duration EFFECTS_PREFETCH_SHUTDOWN_GRACE_PERIOD = Duration.ofSeconds(5);

    private final KnowledgeService knowledgeService;
    private final ExecutorService effectsPrefetchExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public ProcedureOutline(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    List<Procedure> atomicStepsOf(@NotNull Procedure procedure) {
        if (procedure.isAtomic()) {
            LOG.info("Procedure is already atomic, no decomposition is needed");
            return List.of(procedure);
        }
        var atomicSteps = knowledgeService.resolveToAtomicSteps(procedure.id());
        LOG.info("Decomposed into {} atomic step(s)", atomicSteps.size());
        return atomicSteps;
    }

    /** The procedure and its descendants in execution order, read from the traversal the decomposition just cached. */
    List<ProcedureNode> outlineOf(@NotNull Procedure root) {
        var nodes = new ArrayList<ProcedureNode>();
        addToOutline(root, 0, nodes);
        return nodes;
    }

    List<Procedure> childrenOf(@NotNull Procedure composite) {
        return knowledgeService.getChildrenForExecution(composite.id());
    }

    /**
     * Starts loading a composite's effects while its children execute, so the remote graph round trip is done by the time the
     * scope closes; the supplier falls back to a synchronous read if the prefetch failed.
     */
    Supplier<List<PhraseEmbedding>> effectsOf(@NotNull Procedure composite) {
        var effectsPrefetch = CompletableFuture.supplyAsync(() -> knowledgeService.findEffectsForProcedure(composite.id()),
                effectsPrefetchExecutor);
        return memoize(() -> awaitEffects(effectsPrefetch, composite));
    }

    @PreDestroy
    public void close() {
        shutDownGracefully(effectsPrefetchExecutor, EFFECTS_PREFETCH_SHUTDOWN_GRACE_PERIOD);
    }

    private void addToOutline(Procedure procedure, int depth, List<ProcedureNode> nodes) {
        nodes.add(ProcedureNode.pending(procedure.id(), procedure.description(), procedure.expectedResults(), procedure.isAtomic(),
                procedure.optional(), depth));
        if (!procedure.isAtomic()) {
            childrenOf(procedure).forEach(child -> addToOutline(child, depth + 1, nodes));
        }
    }

    private List<PhraseEmbedding> awaitEffects(CompletableFuture<List<PhraseEmbedding>> effectsPrefetch, Procedure composite) {
        try {
            return effectsPrefetch.join();
        } catch (CompletionException e) {
            LOG.warn("Effects prefetch failed for composite '{}', reading synchronously", composite.description(), e.getCause());
            return knowledgeService.findEffectsForProcedure(composite.id());
        }
    }
}
