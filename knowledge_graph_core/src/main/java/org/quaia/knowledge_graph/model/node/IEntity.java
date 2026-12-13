// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.model.node;

import java.util.UUID;

public interface IEntity {
    String PROP_ID = "id";

    UUID id();

    interface Embeddable extends IEntity {
        String PROP_EMBEDDING = "embedding";

        float[] embedding();
    }
}
