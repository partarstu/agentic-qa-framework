// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.agents.DuplicateDetectionAgent.DuplicateDetectionResult;

import java.util.List;

import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

class DuplicateDetectionAgentTest {
    @Nested
    class DuplicateDetectionResultTests {
            @Test
            void duplicateDetectionResult_shouldDefaultToNoDuplicatesAndAnEmptyMessage() {
                assertThat(fromJson("{}", DuplicateDetectionResult.class)).isEqualTo(new DuplicateDetectionResult(List.of(), ""));
                assertThat(toJson(new DuplicateDetectionResult(null, null))).isEqualTo("{\"duplicates\":[],\"message\":\"\"}");
            }

            @Test
            void duplicateDetectionResultTool_shouldLeaveBothFieldsOptional() {
                var result = (JsonObjectSchema) onlyTool(DuplicateDetectionResult.class).parameters().properties().get("result");

                assertThat(result.properties()).containsOnlyKeys("duplicates", "message");
                assertThat(result.required()).isNullOrEmpty();
            }

            private static ToolSpecification onlyTool(Class<?> toolClass) {
                var tools = toolSpecificationsFrom(toolClass);
                assertThat(tools).hasSize(1);
                return tools.getFirst();
            }
    }
}
