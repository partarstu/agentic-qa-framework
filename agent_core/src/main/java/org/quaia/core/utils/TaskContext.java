// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.manager.BudgetManager.BudgetExceededException;
import org.quaia.core.tools.ActivityTools;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor;
import static java.util.concurrent.Future.State.FAILED;
import static java.util.concurrent.Future.State.SUCCESS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * The context of the task the calling thread works for (its log fields, its budget account and its activity sink), captured so that
 * work the task hands to another thread runs in it too. Immutable.
 */
public final class TaskContext {
    private final BudgetManager budgetManager;
    private final String taskId;
    private final Map<String, String> logContext;
    private final Consumer<String> activitySink;

    private TaskContext(BudgetManager budgetManager, String taskId, Map<String, String> logContext, Consumer<String> activitySink) {
        this.budgetManager = budgetManager;
        this.taskId = taskId;
        this.logContext = logContext;
        this.activitySink = activitySink;
    }

    /** Captures the context of the task the calling thread works for. */
    public static @NotNull TaskContext capture(@NotNull BudgetManager budgetManager) {
        var logContext = Map.copyOf(Objects.requireNonNullElse(MDC.getCopyOfContextMap(), Map.of()));
        return new TaskContext(budgetManager, budgetManager.activeTaskId(), logContext, ActivityTools.currentSink());
    }

    /** The work, run on whichever thread calls it with this task's log fields, budget account and activity sink. */
    public <T> @NotNull Callable<T> wrap(@NotNull Callable<T> work) {
        return () -> {
            var previousLogContext = MDC.getCopyOfContextMap();
            MDC.setContextMap(logContext);
            try {
                return budgetManager.callInTask(taskId, () -> ActivityTools.callReportingTo(activitySink, work::call));
            } finally {
                restore(previousLogContext);
            }
        };
    }

    /**
     * Runs the work on every element at the same time, each on a virtual thread in this context, and returns the finished runs in the
     * order of the elements.
     */
    public <E, T> @NotNull List<Future<T>> runForEach(@NotNull List<E> elements, @NotNull Function<? super E, ? extends T> work) {
        var runs = new ArrayList<Future<T>>(elements.size());
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            elements.forEach(element -> runs.add(executor.submit(wrap(() -> work.apply(element)))));
        }
        return List.copyOf(runs);
    }

    /**
     * Runs the work on every element at the same time, each on a virtual thread in this context, waits until every run has ended and
     * returns the results in the order of the elements.
     *
     * @throws RuntimeException      the exception of the first failed run in the order of the elements, an {@link Error} as it is
     * @throws CancellationException if the calling thread is interrupted while it waits; every run is interrupted and has ended
     */
    public <E, T> @NotNull List<T> runForEachToTheEnd(@NotNull List<E> elements, @NotNull Function<? super E, ? extends T> work) {
        var runs = runForEachUninterrupted(elements, work);
        for (var run : runs) {
            if (run.state() == FAILED) {
                throw unchecked(run.exceptionNow());
            }
        }
        return runs.stream().<T>map(Future::resultNow).toList();
    }

    /**
     * Runs the work on every element at the same time, each on a virtual thread in this context, waits until every run has ended, hands
     * the result of every run that succeeded to the consumer on the calling thread in the order of the elements and returns the
     * failures of the others, so that a failed run fails only its element.
     *
     * @throws BudgetExceededException the first exhausted budget a run ended with, or the one the budget check finds after a failed run;
     *                                 the consumer has taken every result
     * @throws Error                   the first error a run ended with; the consumer has taken every result
     * @throws CancellationException   if the calling thread is interrupted while it waits; every run is interrupted and has ended
     */
    public <E, T> @NotNull List<Failure<E>> runForEachSettled(@NotNull List<E> elements, @NotNull Function<? super E, ? extends T> work,
                                                             @NotNull BiConsumer<? super E, ? super T> onSuccess) {
        List<Future<T>> runs = runForEachUninterrupted(elements, work);
        var failures = new ArrayList<Failure<E>>();
        for (int index = 0; index < elements.size(); index++) {
            var run = runs.get(index);
            if (run.state() == SUCCESS) {
                onSuccess.accept(elements.get(index), run.resultNow());
            } else {
                failures.add(new Failure<>(elements.get(index), run.exceptionNow()));
            }
        }
        for (var failure : failures) {
            switch (failure.cause()) {
                case BudgetExceededException budgetExceeded -> throw budgetExceeded;
                case Error error -> throw error;
                default -> {
                }
            }
        }
        if (!failures.isEmpty()) {
            budgetManager.checkAllBudgets();
        }
        return List.copyOf(failures);
    }

    /**
     * Runs the work on a virtual thread in this context and returns its result, interrupting the work when it takes longer than the
     * timeout.
     *
     * @throws TimeoutException     when the work takes longer than the timeout; it has been interrupted and has ended
     * @throws InterruptedException if the calling thread is interrupted while it waits; the work has been interrupted and has ended
     * @throws RuntimeException     the exception the work failed with, an {@link Error} as it is
     */
    public <T> T callWithin(@NotNull Duration timeout, @NotNull Callable<T> work) throws TimeoutException, InterruptedException {
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var run = executor.submit(wrap(work));
            try {
                return run.get(timeout.toNanos(), NANOSECONDS);
            } catch (ExecutionException e) {
                throw unchecked(e.getCause());
            } catch (TimeoutException | InterruptedException e) {
                run.cancel(true);
                throw e;
            }
        }
    }

    /**
     * Runs the work on every element at the same time, each on a virtual thread in this context, and returns the results in the order
     * of the elements.
     *
     * @throws RuntimeException      the exception of the first run that fails; the other runs are cancelled
     * @throws IllegalStateException if the calling thread is interrupted while it waits; the runs are cancelled
     */
    public <E, T> @NotNull List<T> runForEachFailingFast(@NotNull List<E> elements, @NotNull Function<? super E, ? extends T> work) {
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            return runFailingFast(executor, elements, work);
        }
    }

    /**
     * Runs the work on the first element alone, then on the others at the same time, each on a virtual thread in this context, and
     * returns the results in the order of the elements.
     *
     * @throws RuntimeException      the exception of the first run that fails: no run starts after a failed first one, and the other
     *                               runs are cancelled
     * @throws IllegalStateException if the calling thread is interrupted while it waits; the runs are cancelled
     */
    public <E, T> @NotNull List<T> runFirstThenForEach(@NotNull List<E> elements, @NotNull Function<? super E, ? extends T> work) {
        if (elements.isEmpty()) {
            return List.of();
        }
        try (var executor = newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<T>(elements.size());
            results.addAll(runFailingFast(executor, elements.subList(0, 1), work));
            results.addAll(runFailingFast(executor, elements.subList(1, elements.size()), work));
            return Collections.unmodifiableList(results);
        }
    }

    private <E, T> List<T> runFailingFast(ExecutorService executor, List<E> elements, Function<? super E, ? extends T> work) {
        var completions = new ExecutorCompletionService<T>(executor);
        var runs = new ArrayList<Future<T>>(elements.size());
        for (var element : elements) {
            runs.add(completions.submit(wrap(() -> work.apply(element))));
        }
        try {
            for (int finished = 0; finished < runs.size(); finished++) {
                completions.take().get();
            }
        } catch (ExecutionException e) {
            runs.forEach(run -> run.cancel(true));
            throw unchecked(e.getCause());
        } catch (InterruptedException e) {
            runs.forEach(run -> run.cancel(true));
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for %d run(s) of the task".formatted(runs.size()), e);
        }
        return runs.stream().map(Future::resultNow).toList();
    }

    private <E, T> List<Future<T>> runForEachUninterrupted(List<E> elements, Function<? super E, ? extends T> work) {
        List<Future<T>> runs = this.<E, T>runForEach(elements, work);
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Interrupted while waiting for %d run(s) of the task".formatted(runs.size()));
        }
        return runs;
    }

    private static RuntimeException unchecked(Throwable failure) {
        return switch (failure) {
            case RuntimeException runtimeException -> runtimeException;
            case Error error -> throw error;
            default -> new IllegalStateException(failure.getMessage(), failure);
        };
    }

    private static void restore(@Nullable Map<String, String> logContext) {
        if (logContext == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(logContext);
        }
    }

    /** The failure of the run of one element of a fan-out. */
    public record Failure<E>(@NotNull E element, @NotNull Throwable cause) {
    }
}
