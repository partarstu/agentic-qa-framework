// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.edge;

import java.util.UUID;

public record SatisfiesEdge(
        UUID producerId,
        UUID consumerId,
        double score,
        String effectPhrase,
        String prerequisitePhrase,
        UUID prerequisiteNodeId) {

    public static final String PROP_SCORE = "score";
    public static final String PROP_EFFECT_PHRASE = "effectPhrase";
    public static final String PROP_PREREQUISITE_PHRASE = "prerequisitePhrase";
    public static final String PROP_PREREQUISITE_NODE_ID = "prerequisiteNodeId";
    public static final String PROP_CREATED_AT = "createdAt";
    public static final String PROP_LAST_VERIFIED_AT = "lastVerifiedAt";
}