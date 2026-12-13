// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.dto;

import org.junit.jupiter.api.Test;
import org.quaia.core.dto.VerificationExecutionResult;
import org.quaia.dto.AspectVerificationResult.AspectCheck;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AspectVerificationResultTest {
    private static final AspectCheck MET = new AspectCheck("the dialog is closed", "no dialog is shown", true);
    private static final AspectCheck UNMET = new AspectCheck("the row is removed", "the row is still shown", false);

    @Test
    void toVerificationResult_shouldPassAndListEveryAspect_whenEveryAspectIsMet() {
        var result = new AspectVerificationResult(List.of(MET), null).toVerificationResult();

        assertThat(result)
                .isEqualTo(new VerificationExecutionResult(true, "All aspects are met:\n- the dialog is closed: no dialog is shown"));
    }

    @Test
    void toVerificationResult_shouldFailAndListOnlyTheUnmetAspects_whenOneAspectIsNotMet() {
        var result = new AspectVerificationResult(List.of(MET, UNMET), " The row stayed. ").toVerificationResult();

        assertThat(result).isEqualTo(new VerificationExecutionResult(false,
                "Not met:\n- the row is removed: the row is still shown\nThe row stayed."));
    }

    @Test
    void toVerificationResult_shouldFail_whenNoAspectWasChecked() {
        var result = new AspectVerificationResult(List.of(), "").toVerificationResult();

        assertThat(result).isEqualTo(new VerificationExecutionResult(false, "The verification checked no aspect of the expected state."));
    }

    @Test
    void constructor_shouldDropMissingChecks_whenTheModelSendsNullEntries() {
        var result = new AspectVerificationResult(Arrays.asList(null, MET, null), null);

        assertThat(result.aspects()).containsExactly(MET);
        assertThat(result.success()).isTrue();
    }

    @Test
    void success_shouldBeFalse_whenTheModelSendsNoAspectList() {
        assertThat(new AspectVerificationResult(null, "All good").success()).isFalse();
    }
}
