// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.knowledge_graph.model.node.UiElement;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Singleton
public class UiElementCache {
    private static final Logger LOG = LoggerFactory.getLogger(UiElementCache.class);

    private final ConcurrentHashMap<UUID, UiElement> cache = new ConcurrentHashMap<>();

    public Optional<UiElement> get(@NotNull UUID id) {
        var element = cache.get(id);
        if (element != null) {
            LOG.debug("Cache hit for UI element with id={}", id);
        }
        return Optional.ofNullable(element);
    }

    public void put(@NotNull UiElement element) {
        var id = element.id();
        if (cache.containsKey(id)) {
            LOG.warn("UiElement '{}' (id={}) is being added to cache but its ID already exists — overwriting", element.name(), id);
        }
        cache.put(id, element);
        LOG.debug("Cached UI element '{}' (id={})", element.name(), id);
    }

    public void update(@NotNull UiElement element) {
        cache.put(element.id(), element);
        LOG.debug("Updated cached element '{}' (id={})", element.name(), element.id());
    }

    public void remove(@NotNull UUID id) {
        var el = cache.remove(id);
        if(el==null){
            LOG.debug("No element with id {} present in cache, nothing to remove", id);
        }else {
            LOG.debug("Removed element id {} from cache", id);
        }
    }
}