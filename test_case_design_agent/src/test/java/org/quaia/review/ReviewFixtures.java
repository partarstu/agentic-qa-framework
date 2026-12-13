// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.review;

import org.quaia.review.TestCaseReviewer.DuplicateCheckException;

public final class ReviewFixtures {
    private ReviewFixtures() {
    }

    /** A failed duplicate check as the reviewer reports it, for the tests of its callers outside the package. */
    public static DuplicateCheckException duplicateCheckException(String message) {
        return new DuplicateCheckException(message, new IllegalStateException("The vector store is down"));
    }
}
