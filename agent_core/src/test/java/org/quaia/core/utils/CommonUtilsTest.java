// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.quaia.core.utils.CommonUtils.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.quaia.core.exceptions.PromptGuardException;

@SuppressWarnings({"ALL", "unchecked"})
@ExtendWith(MockitoExtension.class)
@DisplayName("CoreUtils Tests")
class CommonUtilsTest {

    @Test
    @DisplayName("parseStringAsInteger: Should parse valid integer string")
    void parseStringAsIntegerValid() {
        // Given
        String intStr = " 123 ";

        // When
        Optional<Integer> result = parseStringAsInteger(intStr);

        // Then
        assertTrue(result.isPresent());
        assertEquals(123, result.get());
    }

    @Test
    @DisplayName("parseStringAsInteger: Should return empty for invalid string")
    void parseStringAsIntegerInvalid() {
        // Given
        String invalidStr = "abc";

        // When
        Optional<Integer> result = parseStringAsInteger(invalidStr);

        // Then
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("parseStringAsInteger: Should return empty for null")
    void parseStringAsIntegerNull() {
        // When
        Optional<Integer> result = parseStringAsInteger(null);

        // Then
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("parseStringAsInteger: Should return empty for blank string")
    void parseStringAsIntegerBlank() {
        // Given
        String blankStr = "   ";

        // When
        Optional<Integer> result = parseStringAsInteger(blankStr);

        // Then
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("parseStringAsDouble: Should parse valid double string")
    void parseStringAsDoubleValid() {
        // Given
        String doubleStr = " 123.45 ";

        // When
        Optional<Double> result = parseStringAsDouble(doubleStr);

        // Then
        assertTrue(result.isPresent());
        assertEquals(123.45, result.get());
    }

    @Test
    @DisplayName("parseStringAsDouble: Should return empty for invalid string")
    void parseStringAsDoubleInvalid() {
        // Given
        String invalidStr = "abc.def";

        // When
        Optional<Double> result = parseStringAsDouble(invalidStr);

        // Then
        assertTrue(result.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"500.0, 500.0", "1000.5, 1000.5", "0.0, 0.0", "-0.0, -0.0", "0.1, 0.1", "1763300000.0, 1763300000.0",
            "287.36412596702576, 287.36412596702576", "1e15, 1000000000000000.0", "123456789.125, 123456789.125", "0.0001, 0.0001",
            "0.001, 0.001", "-2.5, -2.5", "9999999999999998.0, 9999999999999998.0"})
    @DisplayName("shortestDecimalText: Should write the shortest decimal with at least one decimal place")
    void shortestDecimalText_shouldWriteTheShortestDecimalWithAtLeastOneDecimalPlace(double value, String expectedText) {
        assertEquals(expectedText, shortestDecimalText(value));
    }

    @ParameterizedTest
    @CsvSource({"1e16, 1e+16", "1.5e16, 1.5e+16", "1e22, 1e+22", "12345678901234567890.0, 1.2345678901234567e+19", "0.00001, 1e-05",
            "-1.5e-7, -1.5e-07", "1e-100, 1e-100"})
    @DisplayName("shortestDecimalText: Should write the exponent form outside 1e-4 to below 1e16")
    void shortestDecimalText_shouldWriteTheExponentForm_outsideThePlainRange(double value, String expectedText) {
        assertEquals(expectedText, shortestDecimalText(value));
    }

    @Test
    @DisplayName("parseStringAsDouble: Should return empty for null")
    void parseStringAsDoubleNull() {
        // When
        Optional<Double> result = parseStringAsDouble(null);

        // Then
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("parseStringAsDouble: Should return empty for blank string")
    void parseStringAsDoubleBlank() {
        // Given
        String blankStr = "   ";

        // When
        Optional<Double> result = parseStringAsDouble(blankStr);

        // Then
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("isBlank: Should return true for null")
    void isBlankNull() {
        assertTrue(isBlank(null));
    }

    @Test
    @DisplayName("isBlank: Should return true for empty string")
    void isBlankEmpty() {
        assertTrue(isBlank(""));
    }

    @Test
    @DisplayName("isBlank: Should return true for blank string")
    void isBlankBlank() {
        assertTrue(isBlank("   "));
    }

    @Test
    @DisplayName("isBlank: Should return false for non-blank string")
    void isBlankNotBlank() {
        assertFalse(isBlank("abc"));
    }

    @Test
    @DisplayName("isNotBlank: Should return false for null")
    void isNotBlankNull() {
        assertFalse(isNotBlank(null));
    }

    @Test
    @DisplayName("isNotBlank: Should return false for empty string")
    void isNotBlankEmpty() {
        assertFalse(isNotBlank(""));
    }

    @Test
    @DisplayName("isNotBlank: Should return false for blank string")
    void isNotBlankBlank() {
        assertFalse(isNotBlank("   "));
    }

    @Test
    @DisplayName("isNotBlank: Should return true for non-blank string")
    void isNotBlankNotBlank() {
        assertTrue(isNotBlank("abc"));
    }

    @Test
    void getObjectPrettyPrinted_ShouldReturnPrettyJson() {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, String> map = Map.of("key", "value");
        Optional<String> result = CommonUtils.getObjectPrettyPrinted(mapper, map);
        assertTrue(result.isPresent());
        assertTrue(result.get().contains("\"key\" : \"value\""));
    }

    @Test
    void getObjectPrettyPrinted_ShouldReturnEmptyOnException() throws JsonProcessingException {
        ObjectMapper mapper = Mockito.mock(ObjectMapper.class);
        ObjectWriter writer = Mockito.mock(ObjectWriter.class);
        
        Mockito.when(mapper.writerWithDefaultPrettyPrinter()).thenReturn(writer);
        Mockito.when(writer.writeValueAsString(ArgumentMatchers.any())).thenThrow(new JsonProcessingException("Error") {});
        
        Optional<String> result = CommonUtils.getObjectPrettyPrinted(mapper, Map.of());
        assertTrue(result.isEmpty());
    }

    @Test
    void deleteFile_ShouldDeleteFile(@TempDir Path tempDir) throws IOException {
        File file = tempDir.resolve("test.txt").toFile();
        assertTrue(file.createNewFile());
        CommonUtils.deleteFile(file);
        assertFalse(file.exists());
    }
    
    @Test
    void deleteFile_ShouldHandleNonExistentFile() {
        File file = new File("non_existent_file.txt");
        assertDoesNotThrow(() -> CommonUtils.deleteFile(file));
    }

    @Test
    void deleteFolderContents_ShouldDeleteContents(@TempDir Path tempDir) throws IOException {
        Path subDir = tempDir.resolve("subdir");
        Files.createDirectory(subDir);
        Files.createFile(subDir.resolve("file.txt"));
        
        CommonUtils.deleteFolderContents(tempDir);
        
        assertTrue(Files.exists(tempDir));
        try (Stream<Path> entries = Files.list(tempDir)) {
             assertEquals(0, entries.count());
        }
    }
    
    @Test
    void deleteFolderContents_ShouldThrowIfFile(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("file.txt");
        Files.createFile(file);
        
        assertThrows(IllegalArgumentException.class, () -> CommonUtils.deleteFolderContents(file));
    }

    @Test
    void getFutureResult_ShouldReturnResult() throws ExecutionException, InterruptedException {
        Future<String> future = Mockito.mock(Future.class);
        Mockito.when(future.get()).thenReturn("result");
        
        Optional<String> result = CommonUtils.getFutureResult(future, "task");
        assertTrue(result.isPresent());
        assertEquals("result", result.get());
    }

    @Test
    void getFutureResult_ShouldReturnEmptyOnException() throws ExecutionException, InterruptedException {
        Future<String> future = Mockito.mock(Future.class);
        Mockito.when(future.get()).thenThrow(new ExecutionException(new RuntimeException("Error")));
        
        Optional<String> result = CommonUtils.getFutureResult(future, "task");
        assertTrue(result.isEmpty());
    }
    
    @Test
    void getFutureResult_ShouldRethrowAPromptGuardRejection_insteadOfReturningEmpty() throws ExecutionException, InterruptedException {
        Future<String> future = Mockito.mock(Future.class);
        var rejection = new PromptGuardException("Prompt injection attack detected in the user prompt.");
        Mockito.when(future.get()).thenThrow(new ExecutionException(rejection));

        assertThatThrownBy(() -> CommonUtils.getFutureResult(future, "task")).isSameAs(rejection);
    }

    @Test
    void getFutureResult_ShouldHandleInterruptedException() throws ExecutionException, InterruptedException {
        Future<String> future = Mockito.mock(Future.class);
        Mockito.when(future.get()).thenThrow(new InterruptedException("Interrupted"));
        
        Optional<String> result = CommonUtils.getFutureResult(future, "task");
        assertTrue(result.isEmpty());
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void sleepSeconds_ShouldSleep() {
        long start = System.currentTimeMillis();
        CommonUtils.sleepSeconds(1);
        long end = System.currentTimeMillis();
        assertTrue((end - start) >= 1000);
    }
    
    @Test
    void sleepMillis_ShouldSleep() {
        long start = System.currentTimeMillis();
        CommonUtils.sleepMillis(100);
        long end = System.currentTimeMillis();
        assertTrue((end - start) >= 100);
    }
    
    @Test
    void waitUntil_ShouldWait() {
        Instant deadline = Instant.now().plusMillis(200);
        CommonUtils.waitUntil(deadline);
        assertFalse(Instant.now().isBefore(deadline));
    }
    
    @Test
    void waitUntil_ShouldReturnImmediatelyIfDeadlinePassed() {
        Instant deadline = Instant.now().minusMillis(200);
        long start = System.currentTimeMillis();
        CommonUtils.waitUntil(deadline);
        long end = System.currentTimeMillis();
        assertTrue((end - start) < 100); // Should be very fast
    }

    @Test
    void getDurationInMillis_ShouldReturnCorrectDuration() {
        Instant start = Instant.now().minusMillis(500);
        long duration = CommonUtils.getDurationInMillis(start);
        assertTrue(duration >= 500);
    }

    @Test
    void shutDownGracefully_ShouldLetARunningTaskFinish_WhenItEndsWithinTheGracePeriod() throws Exception {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var release = new CountDownLatch(1);
        var task = executor.submit(() -> {
            release.await();
            return "done";
        });
        release.countDown();

        CommonUtils.shutDownGracefully(executor, Duration.ofSeconds(10));

        assertTrue(executor.isTerminated());
        assertEquals("done", task.get());
    }

    @Test
    void shutDownGracefully_ShouldInterruptARunningTask_WhenTheGracePeriodPasses() throws Exception {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException _) {
                interrupted.countDown();
            }
        });
        started.await();

        CommonUtils.shutDownGracefully(executor, Duration.ofMillis(50));

        assertTrue(interrupted.await(10, TimeUnit.SECONDS));
    }

    @Test
    void cancellationOf_shouldCarryTheMessageAndTheFailureTheCancelCaused() {
        var failure = new IllegalStateException("model call interrupted");

        var cancellation = cancellationOf("The rebuild was cancelled", failure);

        assertEquals("The rebuild was cancelled", cancellation.getMessage());
        assertSame(failure, cancellation.getCause());
    }

    @Test
    void rethrowIfCancelled_shouldThrowTheCancellationOfTheWork_whenTheThreadIsInterrupted() {
        var failure = new IllegalStateException("The call to Qdrant was interrupted");
        Thread.currentThread().interrupt();
        try {
            var cancellation = assertThrows(CancellationException.class, () -> rethrowIfCancelled("The start of jira:PROJ", failure));

            assertEquals("The start of jira:PROJ was cancelled.", cancellation.getMessage());
            assertSame(failure, cancellation.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void rethrowIfCancelled_shouldReturn_whenTheThreadIsNotInterrupted() {
        assertDoesNotThrow(() -> rethrowIfCancelled("The start of jira:PROJ", new IllegalStateException("refused")));
    }

    @Test
    void rethrowIfCancelled_shouldRethrowACancellationUnchanged_whenTheThreadIsNotInterrupted() {
        var cancellation = new CancellationException("The model run for executing a test step was cancelled.");

        assertSame(cancellation, assertThrows(CancellationException.class, () -> rethrowIfCancelled("The test step 'Open'", cancellation)));
    }

    @Test
    void isCancellation_shouldBeTrueForACancellation_andFalseForAnyOtherFailureOnARunningThread() {
        assertTrue(isCancellation(new CancellationException("The task was cancelled")));
        assertFalse(isCancellation(new IllegalStateException("refused")));
    }

    @Test
    void isCancellation_shouldBeTrueForAnyFailure_whenTheThreadIsInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertTrue(isCancellation(new IllegalStateException("The prompt was interrupted")));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void quotedList_shouldQuoteEveryTextInItsOrder_insideSquareBrackets() {
        assertEquals("['agent-2', 'agent-1', '']", quotedList(List.of("agent-2", "agent-1", "")));
    }

    @Test
    void quotedList_shouldReturnEmptyBrackets_forNoTexts() {
        assertEquals("[]", quotedList(List.of()));
    }
}
