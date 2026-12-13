// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.dto.FinalResult;
import org.quaia.core.dto.VerificationExecutionResult;

import java.util.List;
import java.util.Objects;

import static dev.langchain4j.agent.tool.ReturnBehavior.IMMEDIATE_IF_LAST;
import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.utils.CommonUtils.isNotBlank;

/**
 * The verdict of a UI verification agent as one check per expected aspect, whose outcome is decided in code: the verification passes
 * only if it names at least one aspect and every aspect is met, so a model cannot pass a verification without stating its evidence.
 */
@Description("the result of the verification, with one check per aspect of the expected state")
public record AspectVerificationResult(
        @Description("one check per aspect of the expected state, in the order the aspects are stated; every aspect gets its own " +
                "check, and an aspect which names several items (e.g. options, columns, values) gets one check per item")
        List<AspectCheck> aspects,
        @Description("an optional summary of the verification, or the reason why the expected state could not be checked")
        String message) implements FinalResult {
    static final String NO_ASPECTS_MESSAGE = "The verification checked no aspect of the expected state.";

    public AspectVerificationResult {
        aspects = aspects == null ? List.of() : aspects.stream().filter(Objects::nonNull).toList();
    }

    @Tool(value = TOOL_DESCRIPTION, returnBehavior = IMMEDIATE_IF_LAST)
    public static AspectVerificationResult endExecutionAndGetFinalResult(
            @P(FINAL_RESULT_PARAM_DESCRIPTION) AspectVerificationResult result) {
        return result;
    }

    /** Whether the verification passed: at least one aspect was checked and every checked aspect is met. */
    public boolean success() {
        return !aspects.isEmpty() && aspects.stream().allMatch(AspectCheck::met);
    }

    /** The verdict with a message which lists the unmet aspects of a failure, or every checked aspect of a pass. */
    public @NotNull VerificationExecutionResult toVerificationResult() {
        if (aspects.isEmpty()) {
            return new VerificationExecutionResult(false, withSummary(NO_ASPECTS_MESSAGE));
        }
        var unmetAspects = aspects.stream().filter(not(AspectCheck::met)).toList();
        if (unmetAspects.isEmpty()) {
            return new VerificationExecutionResult(true, withSummary("All aspects are met:\n%s".formatted(render(aspects))));
        }
        return new VerificationExecutionResult(false, withSummary("Not met:\n%s".formatted(render(unmetAspects))));
    }

    private String withSummary(String verdict) {
        return isNotBlank(message) ? "%s\n%s".formatted(verdict, message.trim()) : verdict;
    }

    private static String render(List<AspectCheck> checks) {
        return checks.stream()
                .map(check -> "- %s: %s".formatted(check.expectedAspect(), check.actualState()))
                .collect(joining("\n"));
    }

    @Description("the check of one aspect of the expected state")
    public record AspectCheck(
            @Description("the aspect of the expected state, as the expected results state it") @Nullable String expectedAspect,
            @Description("what the current screenshot (the one after the action, when two are given) actually shows for this aspect, " +
                    "e.g. the options which are actually displayed; for an item which is not displayed, say so")
            @Nullable String actualState,
            @Description("true only if the current screenshot shows this aspect completely, false otherwise") boolean met) {
    }
}
