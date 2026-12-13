// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.logging;

import ch.qos.logback.core.boolex.ExpressionPropertyCondition;
import org.quaia.core.config.ConfigSource;

/**
 * Logback condition expression which adds {@code isEnabled("NAME")}: true when the property or environment variable is a flag
 * that is on, read the way {@link ConfigSource#isEnabledFlag} reads it, so that logback and the agents agree on every flag.
 */
public class EnabledFlagCondition extends ExpressionPropertyCondition {

    public EnabledFlagCondition() {
        functionMap.put("isEnabled", key -> ConfigSource.isEnabledFlag(property(key)));
    }
}
