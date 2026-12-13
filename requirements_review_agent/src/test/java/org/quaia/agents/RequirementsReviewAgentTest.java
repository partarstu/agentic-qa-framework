// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.agents.RequirementsReviewAgent.RequirementsReviewFeedback;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

class RequirementsReviewAgentTest {
    @Nested
    class RequirementsReviewFeedbackTests {
        @Test
        void feedback_shouldBeWrittenWithTheFieldsTheCallerReads() {
            assertThat(toJson(new RequirementsReviewFeedback("no attachments", "1. Define the lockout")))
                    .isEqualTo("{\"llmComments\":\"no attachments\",\"suggestedImprovements\":\"1. Define the lockout\"}");
            assertThat(toJson(new RequirementsReviewFeedback(null, "1. Define the lockout")))
                    .isEqualTo("{\"llmComments\":null,\"suggestedImprovements\":\"1. Define the lockout\"}");
        }

        @Test
        void feedback_shouldReadBackWhatItWrote() {
            var feedback = new RequirementsReviewFeedback("no attachments", "1. Define the lockout");

            assertThat(fromJson(toJson(feedback), RequirementsReviewFeedback.class)).isEqualTo(feedback);
        }

        @Test
        void resultTool_shouldLeaveTheCommentsOptional_andRequireTheImprovements() {
            ToolSpecification tool = toolSpecificationsFrom(RequirementsReviewFeedback.class).getFirst();
            var result = (JsonObjectSchema) tool.parameters().properties().get("result");

            assertThat(result.properties()).containsOnlyKeys("llmComments", "suggestedImprovements");
            assertThat(result.required()).containsExactly("suggestedImprovements");
        }

        @Test
        void feedback_shouldRejectMissingImprovements() {
            assertThatThrownBy(() -> new RequirementsReviewFeedback("comment", null)).isInstanceOf(NullPointerException.class)
                    .hasMessage("suggestedImprovements is required");
        }
    }
}
