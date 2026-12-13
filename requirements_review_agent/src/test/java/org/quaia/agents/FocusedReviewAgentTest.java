// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.agents.FocusedReviewAgent.ReviewFinding;
import org.quaia.agents.FocusedReviewAgent.ReviewFindings;

import java.util.List;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.agents.FocusedReviewAgent.Severity.MAJOR;
import static org.quaia.agents.FocusedReviewAgent.Severity.MINOR;
import static org.quaia.core.utils.JsonMappers.fromJson;

class FocusedReviewAgentTest {

    @Nested
    class ReviewFindingsTests {
        @Test
        void resultTool_shouldRequireTheFindings_withSeverityPartProblemAndChange_andLeaveTheRestOptional() {
            var tool = toolSpecificationsFrom(ReviewFindings.class).getFirst();
            var result = (JsonObjectSchema) tool.parameters().properties().get("result");
            var finding = (JsonObjectSchema) ((JsonArraySchema) result.properties().get("findings")).items();

            assertThat(result.required()).containsExactly("findings");
            assertThat(finding.properties()).containsOnlyKeys("severity", "storyPart", "problem", "suggestedChange",
                    "referenceDocumentation", "focusAreas");
            assertThat(finding.required()).containsExactlyInAnyOrder("severity", "storyPart", "problem", "suggestedChange");
        }

        @Test
        void findings_shouldBeReadFromTheModelsJson_withTheOptionalPartsDefaulted() {
            var findings = fromJson("""
                    {"findings": [{"severity": "MINOR", "storyPart": "Summary", "problem": "Vague",
                                   "suggestedChange": "Name the page"}]}""", ReviewFindings.class);

            assertThat(findings.findings()).containsExactly(new ReviewFinding(MINOR, "Summary", "Vague", "Name the page", null, List.of()));
        }

        @Test
        void findings_shouldRejectAMissingList() {
            assertThatThrownBy(() -> new ReviewFindings(null, null)).isInstanceOf(NullPointerException.class)
                    .hasMessage("findings is required");
        }
    }

    @Nested
    class ReviewFindingTests {
        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = " \n")
        void finding_shouldRejectABlankProblem(String problem) {
            assertThatThrownBy(() -> new ReviewFinding(MAJOR, "Summary", problem, "Fix it", null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("problem of a finding must not be blank");
        }

        @Test
        void finding_shouldRejectAMissingSeverityPartOrChange() {
            assertThatThrownBy(() -> new ReviewFinding(null, "Summary", "Vague", "Fix it", null, null))
                    .isInstanceOf(NullPointerException.class).hasMessage("severity is required");
            assertThatThrownBy(() -> new ReviewFinding(MAJOR, " ", "Vague", "Fix it", null, null))
                    .hasMessage("storyPart of a finding must not be blank");
            assertThatThrownBy(() -> new ReviewFinding(MAJOR, "Summary", "Vague", null, null, null))
                    .hasMessage("suggestedChange of a finding must not be blank");
        }

        @Test
        void raisedBy_shouldKeepTheFinding_andReplaceItsFocusAreas() {
            var finding = new ReviewFinding(MAJOR, "Summary", "Vague", "Fix it", List.of("Login spec, passage 2"), List.of("a"));

            assertThat(finding.raisedBy(List.of("b", "c")))
                    .isEqualTo(new ReviewFinding(MAJOR, "Summary", "Vague", "Fix it", List.of("Login spec, passage 2"), List.of("b", "c")));
            assertThat(finding.citing(List.of("Login spec, passage 3")))
                    .isEqualTo(new ReviewFinding(MAJOR, "Summary", "Vague", "Fix it", List.of("Login spec, passage 3"), List.of("a")));
            assertThat(new ReviewFinding(MAJOR, "Summary", "Vague", "Fix it", null, null).referenceDocumentation()).isEmpty();
        }
    }
}
