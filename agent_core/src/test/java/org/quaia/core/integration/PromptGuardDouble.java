// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import org.jetbrains.annotations.NotNull;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

/** The prompt-guard service: it flags every text that contains the given injection and lets every other text pass. */
public final class PromptGuardDouble extends WireMockDouble {
    private static final String CHECK_PATH = "/check";
    private static final int FLAGGING_PRIORITY = 1;
    private static final int PASSING_PRIORITY = 2;

    public PromptGuardDouble(@NotNull String injection) {
        server.stubFor(post(CHECK_PATH).atPriority(PASSING_PRIORITY).willReturn(okJson("{\"isInjection\": false}")));
        server.stubFor(post(CHECK_PATH).atPriority(FLAGGING_PRIORITY)
                .withRequestBody(matchingJsonPath("$.prompt", containing(injection)))
                .willReturn(okJson("{\"isInjection\": true}")));
    }

    /** Every text sent for screening, in the order they arrived. */
    public @NotNull List<String> screenedTexts() {
        return requests(postRequestedFor(urlEqualTo(CHECK_PATH))).stream().map(request -> bodyOf(request).path("prompt").asText()).toList();
    }
}
