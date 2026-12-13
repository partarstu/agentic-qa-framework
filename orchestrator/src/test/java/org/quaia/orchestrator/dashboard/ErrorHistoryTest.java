// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.quaia.orchestrator.dashboard.DashboardStateStore.RecordKind;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.JsonMappers.toFields;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ErrorHistoryTest {
    private final DashboardStateStore stateStore = mock(DashboardStateStore.class);
    private final ErrorHistory history = new ErrorHistory(stateStore);

    @Test
    void add_shouldPersistEachErrorUnderItsId() {
        var error = new ErrorRecord("id-1", Instant.EPOCH, "error 1", "task-1", "agent-1", null);

        history.add(error);

        verify(stateStore).enqueue(RecordKind.ERROR, "id-1", error);
    }

    @Test
    void restore_shouldMergeChronologicallyWithTheLiveErrors_keepingTheLiveRecordOfAKnownError() {
        var now = Instant.parse("2026-11-16T09:00:00Z");
        var live = new ErrorRecord("live", now, "live error", null, null, null);
        history.add(live);
        var staleCopyOfLive = new ErrorRecord("live", now.minusSeconds(7200), "stale", null, null, null);
        clearInvocations(stateStore);

        history.restore(List.of(new ErrorRecord("old", now.minusSeconds(3600), "old error", null, null, null), staleCopyOfLive));

        assertThat(history.all()).extracting(ErrorRecord::errorId, ErrorRecord::message)
                .containsExactly(tuple("live", "live error"), tuple("old", "old error"));
        verifyNoInteractions(stateStore);
    }

    @Test
    void restore_shouldKeepTheNewestFifty_whenTheMergeExceedsTheHistory() {
        addErrors(ErrorHistory.MAX_SIZE);
        var older = IntStream.rangeClosed(1, 3)
                .mapToObj(number -> new ErrorRecord("old-%d".formatted(number), Instant.EPOCH.minusSeconds(number),
                        "old %d".formatted(number), null, null, null))
                .toList();

        history.restore(older);

        assertThat(history.all()).hasSize(ErrorHistory.MAX_SIZE).allMatch(error -> error.errorId().startsWith("id-"));
    }

    @Test
    void all_shouldGiveTheRecordedErrorsNewestFirst() {
        addErrors(3);

        assertThat(messagesOf(history.all())).containsExactly("error 3", "error 2", "error 1");
    }

    @Test
    void add_shouldDropTheOldestError_whenTheHistoryHoldsFifty() {
        addErrors(ErrorHistory.MAX_SIZE + 2);

        var all = history.all();
        assertThat(all).hasSize(50);
        assertThat(all.getFirst().message()).isEqualTo("error 52");
        assertThat(all.getLast().message()).isEqualTo("error 3");
    }

    @Test
    void all_shouldBeEmpty_whenNothingWasRecorded() {
        assertThat(history.all()).isEmpty();
        assertThat(history.recent(10)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "3 | 7,6,5",
            "10 | 7,6,5,4,3,2,1",
            "0 | 7,6,5,4,3,2,1",
            "-2 | 7,6,5,4,3",
            "-10 | ''",
            "-2147483648 | ''"})
    void recent_shouldSliceTheNewestErrors_asTheDashboardCountsItsLimit(int limit, String expectedNumbers) {
        addErrors(7);

        var expected = expectedNumbers.isEmpty() ? List.<String>of()
                : Arrays.stream(expectedNumbers.split(",")).map("error %s"::formatted).toList();
        assertThat(messagesOf(history.recent(limit))).isEqualTo(expected);
    }

    private void addErrors(int count) {
        IntStream.rangeClosed(1, count).forEach(number -> history.add(new ErrorRecord("id-%d".formatted(number), Instant.EPOCH,
                "error %d".formatted(number), null, null, null)));
    }

    private static List<String> messagesOf(List<ErrorRecord> errors) {
        return errors.stream().map(ErrorRecord::message).toList();
    }

    @Nested
    class ErrorRecordTests {
        private static final ObjectMapper JSON = new ObjectMapper();

        @Test
        void toFields_shouldWriteEveryFieldInTheStoredForm_withTheTimeInIsoForm() throws Exception {
            var error = new ErrorRecord("e-1", Instant.parse("2026-11-16T09:15:02.5Z"), "Routing failed", "task-1", "agent-1",
                    "java.lang.IllegalStateException: boom");

            assertThat(JSON.<JsonNode>valueToTree(toFields(error))).isEqualTo(JSON.readTree("""
                    {"errorId": "e-1", "timestamp": "2026-11-16T09:15:02.500000+00:00", "message": "Routing failed",
                     "taskId": "task-1", "agentId": "agent-1", "tracebackSnippet": "java.lang.IllegalStateException: boom"}"""));
            assertThat(toFields(error).keySet())
                    .containsExactly("errorId", "timestamp", "message", "taskId", "agentId", "tracebackSnippet");
        }

        @Test
        void toFields_shouldWriteNullsForTheFieldsTheErrorDoesNotHave() throws Exception {
            var error = new ErrorRecord("e-1", Instant.parse("2026-11-16T09:15:02Z"), "failed", null, null, null);

            assertThat(JSON.<JsonNode>valueToTree(toFields(error))).isEqualTo(JSON.readTree("""
                    {"errorId": "e-1", "timestamp": "2026-11-16T09:15:02+00:00", "message": "failed", "taskId": null, "agentId": null,
                     "tracebackSnippet": null}"""));
        }
    }
}
