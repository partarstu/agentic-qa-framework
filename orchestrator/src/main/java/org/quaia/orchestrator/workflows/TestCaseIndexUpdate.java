// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.utils.CommonUtils;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.agents.AgentRouter.Sleeper;

import java.time.Duration;
import java.time.InstantSource;

import static org.quaia.core.dto.SyncSource.TEST_CASES;
import static org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus.COMPLETED;
import static org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus.RUNNING;

/**
 * Updates the index of a project's existing test cases before a test case design: waits while another sync of the project runs, then
 * runs its own sync and waits until it has an outcome.
 */
@Singleton
final class TestCaseIndexUpdate {
    private static final Logger LOG = LoggerFactory.getLogger(TestCaseIndexUpdate.class);
    static final Duration RUNNING_SYNC_WAIT = Duration.ofMinutes(5);
    static final Duration POLL_INTERVAL = Duration.ofSeconds(10);
    private static final String CANCELLED = "The update of the test case index of project %s was cancelled.";
    private static final String SYNC_ENDED = "The sync ended as %s: %s";
    private static final String NO_OUTCOME = "The sync ended without an outcome.";
    private static final String NOT_ENDED = "The sync did not end within %d seconds.";

    private final RagSyncTrigger trigger;
    private final Duration syncTimeout;
    private final InstantSource clock;
    private final Sleeper sleeper;

    /** How the update of a project's index ended. */
    sealed interface IndexUpdate {
        record Updated() implements IndexUpdate {
        }

        /** The own sync failed, ended without an outcome or did not end within the sync's time limit, for the reason given. */
        record NotUpdated(@NotNull String reason) implements IndexUpdate {
        }

        /** Another sync of the project still held its lock after the longest wait. */
        record SyncStillRunning() implements IndexUpdate {
        }
    }

    @Inject
    TestCaseIndexUpdate(@NotNull RagSyncTrigger trigger, @NotNull OrchestratorConfig config) {
        this(trigger, config.ragSync().jobTaskTimeout(), InstantSource.system(), CommonUtils::sleepOrCancel);
    }

    TestCaseIndexUpdate(RagSyncTrigger trigger, Duration syncTimeout, InstantSource clock, Sleeper sleeper) {
        this.trigger = trigger;
        this.syncTimeout = syncTimeout;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * Syncs the project's test cases into the index, after waiting at most {@link #RUNNING_SYNC_WAIT} for a sync of the project that
     * another request started.
     *
     * @throws java.util.concurrent.CancellationException when the calling thread is interrupted
     */
    @NotNull IndexUpdate update(@NotNull String projectKey) {
        var scope = new SyncScope(TEST_CASES.value(), projectKey);
        var request = new JiraSyncRequest(projectKey);
        var waitEnd = clock.instant().plus(RUNNING_SYNC_WAIT);
        try {
            var start = trigger.triggerUnlessRunning(TEST_CASES, request);
            while (start.isEmpty() && clock.instant().isBefore(waitEnd)) {
                LOG.info("A sync of {} is running; checking again in {} s.", scope, POLL_INTERVAL.toSeconds());
                sleeper.sleep(POLL_INTERVAL, CANCELLED.formatted(projectKey));
                start = trigger.triggerUnlessRunning(TEST_CASES, request);
            }
            return start.isPresent() ? outcomeOf(scope, projectKey) : new IndexUpdate.SyncStillRunning();
        } catch (HttpFailure failure) {
            return new IndexUpdate.NotUpdated(failure.getMessage());
        }
    }

    // The runner releases its lock before it writes the outcome, so only a lock gone at two checks in a row means a run without one.
    private IndexUpdate outcomeOf(SyncScope scope, String projectKey) {
        var deadline = clock.instant().plus(syncTimeout);
        var wasUnlocked = false;
        while (true) {
            var ended = trigger.outcomeOf(scope).filter(outcome -> outcome.status() != RUNNING);
            if (ended.isPresent()) {
                var outcome = ended.get();
                return outcome.status() == COMPLETED
                        ? new IndexUpdate.Updated()
                        : new IndexUpdate.NotUpdated(SYNC_ENDED.formatted(outcome.status(), outcome.message()));
            }
            var isUnlocked = !trigger.isLocked(scope);
            if (isUnlocked && wasUnlocked) {
                return new IndexUpdate.NotUpdated(NO_OUTCOME);
            }
            if (!clock.instant().isBefore(deadline)) {
                return new IndexUpdate.NotUpdated(NOT_ENDED.formatted(syncTimeout.toSeconds()));
            }
            wasUnlocked = isUnlocked;
            sleeper.sleep(POLL_INTERVAL, CANCELLED.formatted(projectKey));
        }
    }
}
