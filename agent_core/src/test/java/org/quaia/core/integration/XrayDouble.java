// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.jetbrains.annotations.NotNull;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

/**
 * The Xray Cloud API: it authenticates every client, answers every test query with the tests a test gives it, creates every test plan
 * under one key and records every execution import.
 */
public final class XrayDouble extends WireMockDouble {
    public static final String TEST_PLAN_KEY = "HARNESS-PLAN-1";
    private static final String AUTHENTICATE_PATH = "/api/v2/authenticate";
    private static final String GRAPHQL_PATH = "/api/v2/graphql";
    private static final String IMPORT_EXECUTION_PATH = "/api/v2/import/execution";

    public XrayDouble() {
        server.stubFor(post(urlPathEqualTo(AUTHENTICATE_PATH)).willReturn(json("\"xray-smoke-token\"")));
        server.stubFor(post(urlPathEqualTo(GRAPHQL_PATH)).withRequestBody(matchingJsonPath("$.query", containing("createTestPlan")))
                .willReturn(json("""
                        {"data": {"createTestPlan": {"testPlan": {"issueId": "20001", "jira": {"key": "%s"}}, "warnings": []}}}"""
                        .formatted(TEST_PLAN_KEY))));
        server.stubFor(post(urlPathEqualTo(IMPORT_EXECUTION_PATH)).willReturn(json("""
                {"id": "30001", "key": "HARNESS-EXEC-1", "self": "https://xray.example/HARNESS-EXEC-1"}""")));
        answerTests(List.of());
    }

    /** From now on every test query is answered with the tests, each as Xray's GraphQL API returns it. */
    public void answerTests(@NotNull List<JsonNode> tests) {
        server.stubFor(post(urlPathEqualTo(GRAPHQL_PATH)).withRequestBody(matchingJsonPath("$.query", containing("getTests")))
                .willReturn(json("""
                        {"data": {"getTests": {"total": %d, "results": %s}}}""".formatted(tests.size(), tests))));
    }

    /** The bodies of the execution imports, in the order they arrived. */
    public @NotNull List<JsonNode> executionImports() {
        return requests(postRequestedFor(urlPathEqualTo(IMPORT_EXECUTION_PATH))).stream().map(WireMockDouble::bodyOf).toList();
    }

    private static ResponseDefinitionBuilder json(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }
}
