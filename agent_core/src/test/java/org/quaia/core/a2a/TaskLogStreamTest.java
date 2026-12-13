// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.a2a;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.core.a2a.TaskLogStream.LogLineBuffer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskLogStreamTest {

    @Nested
    class LogLineBufferTests {
        @Test
        void drain_shouldReturnNothing_whenNoLineWasAdded() {
            assertThat(new LogLineBuffer(3).drain()).isEmpty();
        }

        @Test
        void drain_shouldReturnTheLinesInOrderOnce() {
            var buffer = new LogLineBuffer(3);
            buffer.add("first");
            buffer.add("second");

            assertThat(buffer.drain()).containsExactly("first", "second");
            assertThat(buffer.drain()).isEmpty();
        }

        @Test
        void drain_shouldReturnOnlyTheLinesAddedSinceTheLastDrain() {
            var buffer = new LogLineBuffer(3);
            buffer.add("first");
            buffer.drain();
            buffer.add("second");

            assertThat(buffer.drain()).containsExactly("second");
        }

        @Test
        void add_shouldDropTheOldestLines_whenTheBufferIsFull() {
            var buffer = new LogLineBuffer(TaskLogStream.MAX_BUFFERED_LOG_LINES);
            IntStream.range(0, TaskLogStream.MAX_BUFFERED_LOG_LINES + 5).forEach(index -> buffer.add("line " + index));

            var lines = buffer.drain();

            assertThat(lines).hasSize(TaskLogStream.MAX_BUFFERED_LOG_LINES);
            assertThat(lines.getFirst()).isEqualTo("line 5");
            assertThat(lines.getLast()).isEqualTo("line " + (TaskLogStream.MAX_BUFFERED_LOG_LINES + 4));
            buffer.add("after the overflow");
            assertThat(buffer.drain()).containsExactly("after the overflow");
        }

        @Test
        void addAndDrain_shouldLoseNoLine_whenCalledConcurrently() throws Exception {
            var buffer = new LogLineBuffer(100_000);
            var drained = new ArrayList<String>();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var writers = IntStream.range(0, 4)
                        .mapToObj(writer -> executor.submit(
                                () -> IntStream.range(0, 1_000).forEach(index -> buffer.add(writer + "-" + index))))
                        .toList();
                while (writers.stream().anyMatch(writerTask -> !writerTask.isDone())) {
                    drained.addAll(buffer.drain());
                }
                for (var writerTask : writers) {
                    writerTask.get();
                }
            }
            drained.addAll(buffer.drain());

            assertThat(drained).hasSize(4_000).doesNotHaveDuplicates();
        }

        @Test
        void constructor_shouldRejectANonPositiveCapacity() {
            assertThatThrownBy(() -> new LogLineBuffer(0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("0");
        }

        @Test
        void drain_shouldReturnAnUnmodifiableList() {
            var buffer = new LogLineBuffer(2);
            buffer.add("line");
            List<String> lines = buffer.drain();

            assertThatThrownBy(() -> lines.add("other")).isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
