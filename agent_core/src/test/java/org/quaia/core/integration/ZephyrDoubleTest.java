// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ZephyrDoubleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ZephyrDouble zephyr = new ZephyrDouble();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() {
        http.close();
        zephyr.close();
    }

    @Test
    void storeTestCase_shouldListTheTestCaseOnOneLastPage_andServeItsStepsInTheRealWireShape() throws Exception {
        zephyr.storeTestCase(JSON.readTree("""
                {"key": "HARNESS-T7", "name": "Login", "steps": [{"description": "Open", "expectedResult": "Shown", "testData": ""}]}"""));

        var listing = getJson("/testcases?projectKey=HARNESS");
        var steps = getJson("/testcases/HARNESS-T7/teststeps");

        assertThat(listing.path("isLast").asBoolean()).isTrue();
        assertThat(listing.path("total").asInt()).isEqualTo(1);
        assertThat(listing.path("values")).extracting(testCase -> testCase.path("key").asText()).containsExactly("HARNESS-T7");
        assertThat(steps.path("values")).hasSize(1);
        assertThat(steps.path("values").get(0).path("id").asInt()).isEqualTo(1);
        assertThat(steps.path("values").get(0).path("inline").path("description").asText()).isEqualTo("Open");
        assertThat(steps.path("values").get(0).get("testCase").isNull()).isTrue();
        assertThat(zephyr.testCases()).extracting(ZephyrDouble.TestCase::key).containsExactly("HARNESS-T7");
    }

    @Test
    void stepsRead_shouldAnswer404_forAnUnknownTestCase() throws Exception {
        assertThat(get("/testcases/HARNESS-T404/teststeps").statusCode()).isEqualTo(404);
    }

    @Test
    void creation_shouldStillStoreTheTestCase_andListItNextToAStoredOne() throws Exception {
        zephyr.storeTestCase(JSON.readTree("""
                {"key": "OTHER-T1", "name": "Stored", "steps": []}"""));
        var request = HttpRequest.newBuilder(URI.create("%s/testcases".formatted(zephyr.baseUrl())))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString("{\"projectKey\": \"HARNESS\", \"name\": \"Created\"}"))
                .build();

        var created = http.send(request, BodyHandlers.ofString());
        var listing = getJson("/testcases");

        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(listing.path("values")).extracting(testCase -> testCase.path("name").asText()).containsExactly("Stored", "Created");
        assertThat(zephyr.creationCount()).isEqualTo(1);
    }

    @Test
    void creation_shouldGiveEveryTestCaseANewKey_whenAStoredOneHoldsTheNextNumber() throws Exception {
        zephyr.storeTestCase(JSON.readTree("""
                {"key": "HARNESS-T2", "name": "Stored", "steps": []}"""));

        var first = JSON.readTree(post("/testcases", "{\"projectKey\": \"HARNESS\", \"name\": \"First\"}").body()).path("key").asText();
        var second = JSON.readTree(post("/testcases", "{\"projectKey\": \"HARNESS\", \"name\": \"Second\"}").body()).path("key").asText();

        assertThat(List.of(first, second)).containsExactly("HARNESS-T3", "HARNESS-T4");
        assertThat(getJson("/testcases").path("values")).extracting(testCase -> testCase.path("name").asText())
                .containsExactly("Stored", "First", "Second");
    }

    @Test
    void executionRoutes_shouldGiveTheCycleAKeyOfItsProjectAndTheExecutionAnId_andRecordThemWithTheExecutionsLinks() throws Exception {
        var cycle = post("/testcycles", "{\"projectKey\": \"HARNESS\", \"name\": \"Run\"}");
        var execution = post("/testexecutions", "{\"projectKey\": \"HARNESS\", \"testCaseKey\": \"HARNESS-T100\", \"statusName\": \"Fail\"}");
        var executionId = JSON.readTree(execution.body()).path("id").asText();
        var link = post("/testexecutions/%s/links/issues".formatted(executionId), "{\"issueId\": 10042}");

        assertThat(List.of(cycle.statusCode(), execution.statusCode(), link.statusCode())).containsOnly(201);
        assertThat(JSON.readTree(cycle.body()).path("key").asText()).isEqualTo("HARNESS-C1");
        assertThat(executionId).isEqualTo("6001");
        assertThat(zephyr.testCycles()).singleElement().satisfies(created -> {
            assertThat(created.key()).isEqualTo("HARNESS-C1");
            assertThat(created.body().path("name").asText()).isEqualTo("Run");
        });
        assertThat(zephyr.testExecutions()).singleElement().satisfies(created -> {
            assertThat(created.id()).isEqualTo("6001");
            assertThat(created.body().path("statusName").asText()).isEqualTo("Fail");
        });
        assertThat(zephyr.executionIssueLinks()).singleElement().satisfies(created -> {
            assertThat(created.executionId()).isEqualTo("6001");
            assertThat(created.body().path("issueId").asInt()).isEqualTo(10042);
        });
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("%s%s".formatted(zephyr.baseUrl(), path)))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body))
                .build();
        return http.send(request, BodyHandlers.ofString());
    }

    private JsonNode getJson(String path) throws Exception {
        var response = get(path);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        var url = URI.create("%s%s".formatted(zephyr.baseUrl(), path));
        return http.send(HttpRequest.newBuilder(url).GET().build(), BodyHandlers.ofString());
    }
}
