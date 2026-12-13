// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.agents;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.quaia.agents.UiElementResolutionAgent.UiElementLocationResult;
import org.quaia.utils.NormalizedCoordinates.ScreenRegion;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class UiElementResolutionAgentTest {
    @Nested
    class UiElementLocationResultTests {

        @Test
        void empty_returnsNonNullRecordWithSuccessFalse() {
            var result = UiElementLocationResult.empty();

            assertThat(result).isNotNull();
            assertThat(result.success()).isFalse();
            assertThat(result.elementId()).isNull();
            assertThat(result.elementName()).isNull();
            assertThat(result.elementScreenRegion()).isNull();
            assertThat(result.message()).isNull();
        }

        @Test
        void endExecutionAndGetFinalResult_storesExactFieldValues() {
            var uuid = UUID.randomUUID();
            var region = new ScreenRegion(20, 10, 180, 90);

            var result = UiElementLocationResult
                    .endExecutionAndGetFinalResult(new UiElementLocationResult(true, uuid.toString(), "Submit Button",
                            region, "Success"));

            assertThat(result.success()).isTrue();
            assertThat(result.elementId()).isEqualTo(uuid.toString());
            assertThat(result.elementName()).isEqualTo("Submit Button");
            assertThat(result.elementScreenRegion()).isEqualTo(region);
            assertThat(result.message()).isEqualTo("Success");
        }

        @Test
        void endExecutionAndGetFinalResult_withNullFieldsOnFailure() {
            var result = UiElementLocationResult.endExecutionAndGetFinalResult(
                    new UiElementLocationResult(false, null, null, null, "Failed to locate"));

            assertThat(result.success()).isFalse();
            assertThat(result.elementId()).isNull();
            assertThat(result.elementName()).isNull();
            assertThat(result.elementScreenRegion()).isNull();
            assertThat(result.message()).isEqualTo("Failed to locate");
        }

        @Test
        void endExecutionAndGetFinalResult_withNullScreenRegionForManuallyCreatedElement() {
            var uuid = UUID.randomUUID();

            var result = UiElementLocationResult
                    .endExecutionAndGetFinalResult(new UiElementLocationResult(true, uuid.toString(), "Username Input",
                            null, null));

            assertThat(result.success()).isTrue();
            assertThat(result.elementId()).isEqualTo(uuid.toString());
            assertThat(result.elementName()).isEqualTo("Username Input");
            assertThat(result.elementScreenRegion()).isNull();
            assertThat(result.message()).isNull();
        }
    }
}
