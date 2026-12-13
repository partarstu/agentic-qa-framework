// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.quaia.core.integration.LlmProviderDouble.Answer;
import org.quaia.core.integration.LlmProviderDouble.LatencyProfile;
import org.quaia.core.integration.LlmProviderDouble.Rule;
import org.quaia.core.integration.LlmProviderDouble.Script;
import org.quaia.core.integration.LlmProviderDouble.ToolCall;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static java.time.Duration.ofSeconds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpClientBuilderFor;

class LlmProviderDoubleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration CLIENT_TIMEOUT = ofSeconds(5);
    private static final String REVIEW_PROMPT = "You review requirements.";
    private static final String MERGE_PROMPT = "You merge reviews.";

    private final LlmProviderDouble llm = new LlmProviderDouble();
    private final OpenAiChatModel model = OpenAiChatModel.builder()
            .baseUrl(llm.endpoint())
            .httpClientBuilder(httpClientBuilderFor(llm.endpoint()))
            .apiKey("load-key")
            .modelName("load-model")
            .timeout(CLIENT_TIMEOUT)
            .maxRetries(0)
            .build();

    @AfterEach
    void stopDouble() {
        llm.close();
    }

    @Test
    void chat_shouldAnswerWithToolCallOfFirstRound_whenRuleMatchesOfferedTools() {
        llm.useScript(script(LatencyProfile.NONE, reviewRule(null)));

        var answer = model.chat(request(List.of(SystemMessage.from(REVIEW_PROMPT), UserMessage.from("Review HARNESS-1")))).aiMessage();

        assertThat(answer.toolExecutionRequests()).singleElement().satisfies(call -> {
            assertThat(call.name()).isEqualTo("jira_get_issue");
            assertThat(call.arguments()).isEqualTo("{\"issue_key\":\"HARNESS-1\"}");
        });
        assertThat(llm.unmatched()).isEmpty();
    }

    @Test
    void chat_shouldAnswerWithAnswerOfNextRound_whenConversationHoldsModelAnswer() {
        llm.useScript(script(LatencyProfile.NONE, reviewRule(null)));
        var firstCall = ToolExecutionRequest.builder().id("call_0_0").name("jira_get_issue").arguments("{}").build();

        var answer = model.chat(request(List.of(SystemMessage.from(REVIEW_PROMPT), UserMessage.from("Review HARNESS-1"),
                AiMessage.from(firstCall), ToolExecutionResultMessage.from(firstCall, "{\"key\": \"HARNESS-1\"}")))).aiMessage();

        assertThat(answer.toolExecutionRequests()).extracting(ToolExecutionRequest::name).containsExactly("addJiraComment", "result");
    }

    @Test
    void chat_shouldAnswerWithText_whenAnswerHasNoToolCalls() {
        var rule = new Rule("text", List.of(), null, null, List.of(Answer.text("{\"x\": 10}")));
        llm.useScript(script(LatencyProfile.NONE, rule));

        var answer = model.chat(ChatRequest.builder().messages(UserMessage.from("Locate the button")).build()).aiMessage();

        assertThat(answer.text()).isEqualTo("{\"x\": 10}");
        assertThat(answer.hasToolExecutionRequests()).isFalse();
    }

    @Test
    void chat_shouldPickRuleBySystemPrompt_whenTwoRulesOfferTheSameTools() {
        var mergeRule = new Rule("merge", List.of("jira_get_issue"), MERGE_PROMPT, null,
                List.of(Answer.calls(call("result", Map.of("merged", true)))));
        llm.useScript(script(LatencyProfile.NONE, reviewRule(REVIEW_PROMPT), mergeRule));

        var answer = model.chat(request(List.of(SystemMessage.from(MERGE_PROMPT), UserMessage.from("Merge")))).aiMessage();

        assertThat(answer.toolExecutionRequests()).extracting(ToolExecutionRequest::name).containsExactly("result");
    }

    @Test
    void chat_shouldCountNoTokensForTheImageData_whenTheRequestCarriesAScreenshot() {
        llm.useScript(script(LatencyProfile.NONE, new Rule("text", List.of(), null, null, List.of(Answer.text("done")))));
        var screenshot = ImageContent.from("A".repeat(400_000), "image/png");

        var usage = model.chat(ChatRequest.builder().messages(UserMessage.from(TextContent.from("Locate the button"), screenshot)).build())
                .tokenUsage();

        assertThat(usage.inputTokenCount()).isPositive().isLessThan(1_000);
    }

    @Test
    void chat_shouldPickRuleByUserMessage_whenTwoRulesOfferTheSameToolsAndSystemPrompt() {
        var searchField = new Rule("search field", List.of(), null, "the search field", null, List.of(Answer.text("{\"x\": 10}")));
        var menu = new Rule("menu", List.of(), null, "the menu button", null, List.of(Answer.text("{\"x\": 20}")));
        llm.useScript(script(LatencyProfile.NONE, searchField, menu));

        var answer = model.chat(ChatRequest.builder().messages(UserMessage.from("Locate the menu button")).build()).aiMessage();

        assertThat(answer.text()).isEqualTo("{\"x\": 20}");
    }

    @Test
    void chat_shouldRefuseAndRecordRequest_whenNoRuleMatches() {
        llm.useScript(script(LatencyProfile.NONE, reviewRule(MERGE_PROMPT)));

        assertThatThrownBy(() -> model.chat(request(List.of(SystemMessage.from(REVIEW_PROMPT), UserMessage.from("Review")))))
                .hasRootCauseInstanceOf(HttpException.class);

        assertThat(llm.unmatched()).singleElement().satisfies(unmatched -> {
            assertThat(unmatched.reason()).isEqualTo("No rule matches the request");
            assertThat(unmatched.round()).isZero();
            assertThat(unmatched.offeredTools()).containsExactlyInAnyOrder("jira_get_issue", "addJiraComment", "result");
            assertThat(unmatched.systemPromptStart()).isEqualTo(REVIEW_PROMPT);
        });
    }

    @Test
    void chat_shouldRefuseAndRecordRequest_whenRuleHasNoAnswerForRound() {
        var rule = new Rule("short", List.of("jira_get_issue"), null, null, List.of(Answer.calls(call("result", Map.of()))));
        llm.useScript(script(LatencyProfile.NONE, rule));
        var firstCall = ToolExecutionRequest.builder().id("call_0_0").name("result").arguments("{}").build();

        assertThatThrownBy(() -> model.chat(request(List.of(UserMessage.from("Review"), AiMessage.from(firstCall),
                ToolExecutionResultMessage.from(firstCall, "done")))))
                .hasRootCauseInstanceOf(HttpException.class);

        assertThat(llm.unmatched()).singleElement().satisfies(unmatched -> {
            assertThat(unmatched.reason()).isEqualTo("Rule 'short' has no answer for round 1");
            assertThat(unmatched.round()).isOne();
        });
    }

    @Test
    void chat_shouldFillTemplatesFromUserMessages_whenAnswerNamesMatches() throws Exception {
        var rule = new Rule("classify", List.of(), null, null, List.of(Answer.calls(
                call("addLabels", Map.of("testCaseKey", "{{user:\"key\": \"(HARNESS-T\\d+)\"}}")),
                call("addLabels", Map.of("testCaseKey", "{{user[1]:\"key\": \"(HARNESS-T\\d+)\"}}", "note", "keys {{user:(T\\d+)}}")))));
        llm.useScript(script(LatencyProfile.NONE, rule));

        var answer = model.chat(ChatRequest.builder()
                .messages(UserMessage.from("## Test cases\n[{\"key\": \"HARNESS-T102\"}, {\"key\": \"HARNESS-T103\"}]")).build()).aiMessage();

        assertThat(answer.toolExecutionRequests()).extracting(request -> A2aTaskEvents.readJson(request.arguments())).containsExactly(
                JSON.readTree("{\"testCaseKey\": \"HARNESS-T102\"}"),
                JSON.readTree("{\"testCaseKey\": \"HARNESS-T103\", \"note\": \"keys T102\"}"));
    }

    @Test
    void chat_shouldExpandAnArrayElementIntoEveryMatch_whenItIsAnEveryMatchTemplate() {
        var rule = new Rule("multi-routing", List.of(), null, null, List.of(Answer.calls(
                call("selectAgents", Map.of("ids", List.of("{{user[*]:- ID: ([^,]+),}}"))))));
        llm.useScript(script(LatencyProfile.NONE, rule));

        var answer = model.chat(ChatRequest.builder().messages(UserMessage.from("""
                - ID: api-1, API agent, Availability: AVAILABLE
                - ID: api-2, API agent, Availability: BUSY""")).build()).aiMessage();

        assertThat(answer.toolExecutionRequests()).singleElement().extracting(ToolExecutionRequest::arguments)
                .isEqualTo("{\"ids\":[\"api-1\",\"api-2\"]}");
    }

    @Test
    void chat_shouldFillTemplatesFromToolResults_whenTheyReadTheToolSource() {
        var rule = new Rule("selection", List.of(), null, null, List.of(Answer.text("unused"), Answer.calls(
                call("returnItemSelection", Map.of("procedureIds", List.of("{{tool:\"id\": \"([^\"]+)\"}}"))))));
        llm.useScript(script(LatencyProfile.NONE, rule));
        var search = ToolExecutionRequest.builder().id("call_0_0").name("searchProcedures").arguments("{}").build();

        var answer = model.chat(ChatRequest.builder().messages(UserMessage.from("Item S1"), AiMessage.from(search),
                ToolExecutionResultMessage.from(search, "[{\"id\": \"procedure-7\", \"score\": 0.91}]")).build()).aiMessage();

        assertThat(answer.toolExecutionRequests()).singleElement().extracting(ToolExecutionRequest::arguments)
                .isEqualTo("{\"procedureIds\":[\"procedure-7\"]}");
    }

    @Test
    void chat_shouldRefuseAndRecordRequest_whenTemplateFindsNoMatch() {
        var rule = new Rule("classify", List.of(), null, null, List.of(Answer.text("{{user[2]:(HARNESS-T\\d+)}}")));
        llm.useScript(script(LatencyProfile.NONE, rule));

        assertThatThrownBy(() -> model.chat(ChatRequest.builder().messages(UserMessage.from("HARNESS-T102")).build()))
                .hasRootCauseInstanceOf(HttpException.class);

        assertThat(llm.unmatched()).singleElement().extracting(LlmProviderDouble.Unmatched::reason)
                .isEqualTo("Rule 'classify' found no match in the conversation for [{{user[2]:(HARNESS-T\\d+)}}]");
    }

    @Test
    void stats_shouldCountTheRequestsOfEachRuleWithTheirSizes_whenRulesAnswered() {
        var rule = new Rule("text", List.of(), null, null, List.of(Answer.text("done")));
        llm.useScript(script(LatencyProfile.NONE, rule));
        model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build());
        model.chat(ChatRequest.builder().messages(UserMessage.from("Go on with a much longer request")).build());

        assertThat(llm.stats()).singleElement().satisfies(stats -> {
            assertThat(stats.rule()).isEqualTo("text");
            assertThat(stats.requests()).isEqualTo(2);
            assertThat((double) stats.maxRequestCharacters()).isGreaterThan(stats.averageRequestCharacters());
        });
    }

    @Test
    void chat_shouldAnswerWithoutScriptDelay_whenRuleNamesLatencyOfItsOwn() {
        var rule = new Rule("instant", List.of(), null, LatencyProfile.NONE, List.of(Answer.text("done")));
        llm.useScript(script(LatencyProfile.ON_PREM, rule));

        var answer = model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build()).aiMessage();

        assertThat(answer.text()).isEqualTo("done");
    }

    @Nested
    class ScriptRoute {
        private final HttpClient http = HttpClient.newHttpClient();

        @AfterEach
        void closeClient() {
            http.close();
        }

        @Test
        void put_shouldReplaceScriptAndClearUnmatched_whenScriptIsValid() throws Exception {
            llm.useScript(script(LatencyProfile.NONE));
            assertThatThrownBy(() -> model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build()));
            var script = """
                    {"latency": "reasoning-slow", "seed": 7, "rules": [
                      {"name": "text", "whenTools": [], "latency": "none", "answers": [{"content": "scripted"}]}]}""";

            var status = send(HttpRequest.newBuilder(URI.create(llm.baseUrl() + LlmProviderDouble.SCRIPT_PATH))
                    .PUT(BodyPublishers.ofString(script)).build());

            assertThat(status.statusCode()).isEqualTo(200);
            assertThat(llm.unmatched()).isEmpty();
            assertThat(model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build()).aiMessage().text())
                    .isEqualTo("scripted");
        }

        @Test
        void put_shouldRejectScript_whenAnswerHasBothCallsAndContent() throws Exception {
            var script = """
                    {"latency": "none", "rules": [{"name": "both", "whenTools": [],
                      "answers": [{"calls": [{"tool": "result", "arguments": {}}], "content": "text"}]}]}""";

            var response = send(HttpRequest.newBuilder(URI.create(llm.baseUrl() + LlmProviderDouble.SCRIPT_PATH))
                    .PUT(BodyPublishers.ofString(script)).build());

            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.body()).contains("either tool calls or a content");
        }

        @Test
        void get_shouldListUnmatchedRequests_whenRequestWasRefused() throws Exception {
            llm.useScript(script(LatencyProfile.NONE));
            assertThatThrownBy(() -> model.chat(request(List.of(UserMessage.from("Go")))));

            var response = send(HttpRequest.newBuilder(URI.create(llm.baseUrl() + LlmProviderDouble.UNMATCHED_PATH)).GET().build());

            var unmatched = JSON.readTree(response.body());
            assertThat(unmatched).hasSize(1);
            assertThat(unmatched.get(0).path("reason").asText()).isEqualTo("No rule matches the request");
        }

        @Test
        void get_shouldListTheStatsOfEachRule_whenItAnswered() throws Exception {
            llm.useScript(script(LatencyProfile.NONE, new Rule("text", List.of(), null, null, List.of(Answer.text("done")))));
            model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build());

            var response = send(HttpRequest.newBuilder(URI.create(llm.baseUrl() + LlmProviderDouble.STATS_PATH)).GET().build());

            var stats = JSON.readTree(response.body());
            assertThat(stats).hasSize(1);
            assertThat(stats.get(0).path("rule").asText()).isEqualTo("text");
            assertThat(stats.get(0).path("requests").asLong()).isOne();
        }

        @Test
        void get_shouldListTheUserTextOfEachAnsweredRequest_withItsImagesMarked() throws Exception {
            llm.useScript(script(LatencyProfile.NONE, new Rule("text", List.of(), null, null, List.of(Answer.text("done")))));
            model.chat(ChatRequest.builder().messages(UserMessage.from(TextContent.from("Page 1 of the file"),
                    ImageContent.from("iVBORw0KGgo=", "image/png"))).build());

            var response = send(HttpRequest.newBuilder(URI.create(llm.baseUrl() + LlmProviderDouble.ANSWERED_PATH)).GET().build());

            var answered = JSON.readTree(response.body());
            assertThat(answered).hasSize(1);
            assertThat(answered.get(0).path("rule").asText()).isEqualTo("text");
            assertThat(answered.get(0).path("userText").asText()).isEqualTo("Page 1 of the file\n[image]");
        }

        @Test
        void answered_shouldHoldTheToolResultsOfEachRequest_apartFromItsUserText() {
            llm.useScript(script(LatencyProfile.NONE, reviewRule(null)));
            var firstCall = ToolExecutionRequest.builder().id("call_0_0").name("jira_get_issue").arguments("{}").build();

            model.chat(request(List.of(SystemMessage.from(REVIEW_PROMPT), UserMessage.from("Review HARNESS-1"), AiMessage.from(firstCall),
                    ToolExecutionResultMessage.from(firstCall, "{\"key\": \"HARNESS-1\"}"))));

            assertThat(llm.answered()).singleElement().satisfies(answered -> {
                assertThat(answered.userText()).isEqualTo("Review HARNESS-1");
                assertThat(answered.toolText()).isEqualTo("{\"key\": \"HARNESS-1\"}");
            });
        }

        @Test
        void answered_shouldForgetTheRequests_whenANewScriptIsSet() {
            llm.useScript(script(LatencyProfile.NONE, new Rule("text", List.of(), null, null, List.of(Answer.text("done")))));
            model.chat(ChatRequest.builder().messages(UserMessage.from("Go")).build());

            llm.useScript(script(LatencyProfile.NONE));

            assertThat(llm.answered()).isEmpty();
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception {
            return http.send(request, BodyHandlers.ofString());
        }
    }

    @Nested
    class Latency {

        @ParameterizedTest
        @EnumSource(LatencyProfile.class)
        void delayMillis_shouldStayWithinRangeAndRepeat_whenDrawnWithSameSeed(LatencyProfile profile) {
            var range = switch (profile) {
                case NONE -> new long[]{0, 0};
                case FAST -> new long[]{1_000, 8_000};
                case REASONING -> new long[]{20_000, 30_000};
                case REASONING_SLOW -> new long[]{30_000, 120_000};
                case ON_PREM -> new long[]{180_000, 240_000};
            };

            var delays = LongStream.range(0, 1_000).map(profile::delayMillis).boxed().toList();

            assertThat(delays).allSatisfy(delay -> assertThat(delay).isBetween(range[0], range[1]));
            assertThat(LongStream.range(0, 1_000).map(profile::delayMillis).boxed().toList()).isEqualTo(delays);
        }

        @Test
        void wireName_shouldBeLowerCaseWithHyphens() throws Exception {
            assertThat(LatencyProfile.REASONING_SLOW.wireName()).isEqualTo("reasoning-slow");
            assertThat(JSON.readValue("\"on-prem\"", LatencyProfile.class)).isEqualTo(LatencyProfile.ON_PREM);
        }
    }

    private static Script script(LatencyProfile latency, Rule... rules) {
        return new Script(latency, 1, List.of(rules));
    }

    private static Rule reviewRule(String systemPrompt) {
        return new Rule("review", List.of("jira_get_issue", "result"), systemPrompt, null, List.of(
                Answer.calls(call("jira_get_issue", Map.of("issue_key", "HARNESS-1"))),
                Answer.calls(call("addJiraComment", Map.of("comment", "Looks fine")), call("result", Map.of("done", true)))));
    }

    private static ToolCall call(String tool, Map<String, ?> arguments) {
        return new ToolCall(tool, JSON.valueToTree(arguments));
    }

    private static ChatRequest request(List<ChatMessage> messages) {
        var parameters = JsonObjectSchema.builder().addStringProperty("value").build();
        var tools = Stream.of("jira_get_issue", "addJiraComment", "result")
                .map(name -> ToolSpecification.builder().name(name).parameters(parameters).build())
                .toList();
        return ChatRequest.builder().messages(messages).toolSpecifications(tools).build();
    }
}
