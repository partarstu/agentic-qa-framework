// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import io.avaje.inject.BeanScope;

/** Runs the command-line runner of a scope's beans as the job's entry point does, for the tests of other packages. */
public final class TestCli {
    private TestCli() {
    }

    /** Runs the arguments and returns the runner's exit code. */
    public static int execute(BeanScope scope, String... arguments) {
        return RagSyncCli.commandLineOf(scope.get(RagSyncCli.class)).execute(arguments);
    }
}
