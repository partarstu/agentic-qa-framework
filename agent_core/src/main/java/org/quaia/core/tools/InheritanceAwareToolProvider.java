// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.agents.GenericAiAgent.ExecutionInterruption;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.manager.BudgetManager;

import java.lang.reflect.Method;
import java.util.*;
import java.util.stream.Stream;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationFrom;

/**
 * A custom ToolProvider that scans all methods (including inherited ones) for @Tool annotations.
 * <p>
 * LangChain4j's default tool scanning uses {@code getDeclaredMethods()} which only returns methods
 * declared directly in the class, not inherited methods. This provider uses {@code getMethods()}
 * to include inherited @Tool methods from parent classes. A provider also offers the {@link ExecutionInterruption} tool unless it is
 * built without it.
 */
public class InheritanceAwareToolProvider<T extends FinalResult> implements ToolProvider {
    private final BudgetManager budgetManager;
    private final List<Object> toolObjects;
    private final List<Object> resultToolObjects;
    private final Class<T> resultClass;
    private final boolean offersInterruption;

    /**
     * Creates an InheritanceAwareToolProvider that scans the provided tool objects and adds the final result tool.
     *
     * @param toolObjects Collection of objects containing @Tool annotated methods (including inherited ones)
     * @param resultClass The class of the final result, which may also contain static @Tool methods. Must not be null.
     */
    public InheritanceAwareToolProvider(@NotNull BudgetManager budgetManager, @NotNull Collection<?> toolObjects,
                                        @NotNull Class<T> resultClass) {
        this(budgetManager, toolObjects, List.of(), resultClass);
    }

    /**
     * Creates an InheritanceAwareToolProvider whose final result is returned by the @Tool methods of {@code resultToolObjects} (e.g. a
     * result tool that validates the result against the state of the run) instead of static methods of the result class.
     */
    public InheritanceAwareToolProvider(@NotNull BudgetManager budgetManager, @NotNull Collection<?> toolObjects,
                                        @NotNull Collection<?> resultToolObjects, @NotNull Class<T> resultClass) {
        this(budgetManager, toolObjects, resultToolObjects, resultClass, true);
    }

    /** Creates an InheritanceAwareToolProvider as the one above, which offers the interruption tool only when asked to. */
    public InheritanceAwareToolProvider(@NotNull BudgetManager budgetManager, @NotNull Collection<?> toolObjects,
                                        @NotNull Collection<?> resultToolObjects, @NotNull Class<T> resultClass,
                                        boolean offersInterruption) {
        this.budgetManager = budgetManager;
        this.toolObjects = new ArrayList<>(toolObjects);
        this.resultToolObjects = new ArrayList<>(resultToolObjects);
        this.resultClass = Objects.requireNonNull(resultClass, "resultClass must not be null");
        this.offersInterruption = offersInterruption;
    }

    /**
     * Creates an InheritanceAwareToolProvider that scans the provided tool objects.
     *
     * @param resultClass The class of the final result, which may also contain static @Tool methods. Must not be null.
     */
    public InheritanceAwareToolProvider(@NotNull BudgetManager budgetManager, @NotNull Class<T> resultClass) {
        this(budgetManager, List.of(), List.of(), resultClass);
    }

    /** The names of the tools that the {@code @Tool} methods of the objects offer, inherited ones included. */
    public static @NotNull List<String> toolNames(@NotNull Collection<?> toolObjects) {
        return toolObjects.stream()
                .flatMap(toolObject -> toolMethodsOf(toolObject.getClass()))
                .map(toolMethod -> toolSpecificationFrom(toolMethod).name())
                .toList();
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        var resultBuilder = ToolProviderResult.builder();
        toolObjects.forEach(toolObject -> toolMethodsOf(toolObject.getClass())
                .forEach(toolMethod -> addToolProvider(toolObject, toolMethod, resultBuilder, true)));
        resultToolObjects.forEach(toolObject -> toolMethodsOf(toolObject.getClass())
                .forEach(toolMethod -> addToolProvider(toolObject, toolMethod, resultBuilder, false)));
        addStaticResultTools(resultClass, resultBuilder);
        if (offersInterruption) {
            addStaticResultTools(ExecutionInterruption.class, resultBuilder);
        }
        return resultBuilder.build();
    }

    private static Stream<Method> toolMethodsOf(Class<?> toolClass) {
        return Arrays.stream(toolClass.getMethods()).filter(method -> method.isAnnotationPresent(Tool.class));
    }

    private void addStaticResultTools(Class<?> toolClass, ToolProviderResult.Builder resultBuilder) {
        toolMethodsOf(toolClass).forEach(toolMethod -> addToolProvider(toolClass, toolMethod, resultBuilder, false));
    }

    private void addToolProvider(Object toolObject, Method toolMethod, ToolProviderResult.Builder resultBuilder,
                                 boolean checksRunBudgets) {
        ToolSpecification specification = toolSpecificationFrom(toolMethod);
        ToolExecutor executor = DefaultToolExecutor.builder()
                .object(toolObject)
                .originalMethod(toolMethod)
                .methodToInvoke(toolMethod)
                .wrapToolArgumentsExceptions(true)
                .propagateToolExecutionExceptions(true)
                .build();
        resultBuilder.add(specification, withToolCallBudgetTracking(executor, checksRunBudgets, budgetManager),
                toolMethod.getAnnotation(Tool.class).returnBehavior());
    }

    /**
     * Checks the task's time and token budgets and its tool-call limit before the tool runs, so that a long agent invocation stops
     * when one is exhausted instead of only before the next request; a result tool is counted as one instead.
     */
    public static @NotNull ToolExecutor withToolCallBudgetTracking(@NotNull ToolExecutor delegate, boolean checksRunBudgets,
                                                                   @NotNull BudgetManager budgetManager) {
        // Both entry points are overridden: overriding only execute would lose the delegate's executeWithContext behavior (the
        // propagation of the tool result object, which the agents' result extraction relies on).
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                consumeToolCall(budgetManager, checksRunBudgets);
                return delegate.execute(request, memoryId);
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                consumeToolCall(budgetManager, checksRunBudgets);
                return delegate.executeWithContext(request, context);
            }
        };
    }

    // The final-result tools skip the run-wide checks, so that a result the model has already produced is kept instead of being
    // discarded by a budget exhausted on its last turn, and the task's tool-call limit does not count them.
    private static void consumeToolCall(BudgetManager budgetManager, boolean checksRunBudgets) {
        if (checksRunBudgets) {
            budgetManager.checkTimeBudget();
            budgetManager.checkTokenBudget();
            budgetManager.checkToolCallLimit();
        } else {
            budgetManager.consumeResultToolCall();
        }
    }
}