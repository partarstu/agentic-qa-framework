// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.security;

import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.IThrowableProxy;
import org.jetbrains.annotations.NotNull;

/**
 * Writes a logged exception's stack trace with the registered secrets replaced by their placeholders, since an exception
 * message can carry a value the tools resolved (e.g. a URL with a secret query parameter).
 */
public class SecretRedactingThrowableConverter extends ThrowableProxyConverter {
    @Override
    protected String throwableProxyToString(@NotNull IThrowableProxy throwableProxy) {
        return SecretRegistry.global().redact(super.throwableProxyToString(throwableProxy));
    }
}
