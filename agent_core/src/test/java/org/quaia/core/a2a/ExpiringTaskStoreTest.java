// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_COMPLETED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_FAILED;
import static org.a2aproject.sdk.spec.TaskState.TASK_STATE_WORKING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.a2a.ExpiringTaskStore.FINAL_TASK_RETENTION;

class ExpiringTaskStoreTest {
    private static final Instant START = Instant.parse("2026-11-26T12:00:00Z");

    private final MovableClock clock = new MovableClock();
    private final ExpiringTaskStore store = new ExpiringTaskStore(clock);

    @Test
    void save_shouldDeleteAFinalTask_whenItsRetentionHasPassed() {
        store.save(task("finished", TASK_STATE_COMPLETED), false);
        clock.advance(FINAL_TASK_RETENTION.plusSeconds(1));

        store.save(task("next", TASK_STATE_WORKING), false);

        assertThat(store.get("finished")).isNull();
        assertThat(store.get("next")).isNotNull();
    }

    @Test
    void save_shouldKeepAFinalTaskReportedAsFinalized_whileItsRetentionLasts() {
        store.save(task("failed", TASK_STATE_FAILED), false);
        clock.advance(FINAL_TASK_RETENTION.minusSeconds(1));

        store.save(task("next", TASK_STATE_WORKING), false);

        assertThat(store.isTaskFinalized("failed")).isTrue();
    }

    @Test
    void save_shouldKeepARunningTask_howeverLongItRuns() {
        store.save(task("running", TASK_STATE_WORKING), false);
        clock.advance(FINAL_TASK_RETENTION.multipliedBy(10));

        store.save(task("next", TASK_STATE_COMPLETED), false);

        assertThat(store.isTaskActive("running")).isTrue();
    }

    private static Task task(String id, TaskState state) {
        return Task.builder().id(id).contextId("context").status(new TaskStatus(state, null, null)).build();
    }

    private static final class MovableClock extends Clock {
        private Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
