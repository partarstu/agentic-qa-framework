// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Test;
import org.quaia.core.dto.TestCaseDesignResult.DesignStopReason;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChange;
import org.quaia.core.dto.TestCaseDesignResult.TestCaseChangeKind;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.quaia.core.utils.JsonMappers.fromJson;
import static org.quaia.core.utils.JsonMappers.toJson;

class TestCaseDesignRecordsTest {

    @Test
    void designStopReason_shouldBeWrittenInLowerCase_includingTheStopForLackOfProgress() {
        assertThat(DesignStopReason.NO_PROGRESS.value()).isEqualTo("no_progress");
        assertThat(toJson(List.of(DesignStopReason.CONVERGED, DesignStopReason.ITERATION_LIMIT, DesignStopReason.NO_PROGRESS)))
                .isEqualTo("[\"converged\",\"iteration_limit\",\"no_progress\"]");
    }

    @Test
    void designResult_shouldWriteEachChangeWithItsKindInLowerCase() {
        var result = new TestCaseDesignResult(null, List.of("QA-T1"), 2, DesignStopReason.CONVERGED,
                List.of(new TestCaseChange("Reset link expires", TestCaseChangeKind.MERGED, "Covered in part by QA-T1.")));

        assertThat(toJson(result)).contains("""
                "changes":[{"testCaseName":"Reset link expires","change":"merged","finding":"Covered in part by QA-T1."}]""");
        assertThat(fromJson(toJson(result), TestCaseDesignResult.class)).isEqualTo(result);
    }

    @Test
    void designResult_shouldHaveNoChanges_whenTheJsonHasNone() {
        var result = fromJson("""
                {"testCaseKeys":["QA-T1"],"iterations":1,"stopReason":"converged"}""", TestCaseDesignResult.class);

        assertThat(result.changes()).isEmpty();
    }

    @Test
    void testCaseType_shouldBeLabelledByItsLowerCaseName() {
        assertThat(Arrays.stream(TestCaseType.values()).map(TestCaseType::label))
                .containsExactly("ui", "api", "security", "performance", "load", "stress");
    }
}
