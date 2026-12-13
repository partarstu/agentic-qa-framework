// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.design;

import org.quaia.design.DesignSession.Completion;
import org.quaia.design.DesignSession.DuplicateCheck;

import java.util.List;

import static org.quaia.dto.DesignFixtures.testCase;

final class SessionFixtures {
    private SessionFixtures() {
    }

    /**
     * A design of PROJ-7 after two reviews in its first publishing attempt, whose test cases First and Second are saved as PROJ-T1 and
     * PROJ-T2 with their steps and story links, without duplicates.
     */
    static DesignSession savedSession() {
        var session = new DesignSession("PROJ-7");
        session.setStoryId(70);
        session.setIteration(2);
        session.countPublishingAttempt();
        for (var name : List.of("First", "Second")) {
            var draftId = session.addDraft(testCase(name));
            var key = "PROJ-T%d".formatted(session.testCases().size());
            session.markCreated(draftId, key);
            session.markDone(key, Completion.STEPS);
            session.markDone(key, Completion.STORY_LINK);
            session.setDuplicateCheck(key, new DuplicateCheck(List.of()));
        }
        return session;
    }
}
