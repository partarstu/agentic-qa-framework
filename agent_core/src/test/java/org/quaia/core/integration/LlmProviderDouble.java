// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.integration;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder.responseDefinition;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.Options.DYNAMIC_PORT;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.time.Duration.ofSeconds;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toUnmodifiableSet;

/**
 * An OpenAI-compatible chat completions endpoint that answers each request from the rules of its {@link Script} after the delay of a
 * {@link LatencyProfile}, so that agents run their real tool loops at the pace of a real model. A load stack sets the script with
 * {@code PUT /llm/script}, reads the requests no rule could answer at {@code GET /llm/unmatched}, the user text and tool results of the
 * requests the rules answered at {@code GET /llm/answered} and how many requests each rule answered and how large they were at
 * {@code GET /llm/stats}.
 */
public final class LlmProviderDouble extends WireMockDouble {
    public static final String SCRIPT_PATH = "/llm/script";
    public static final String UNMATCHED_PATH = "/llm/unmatched";
    public static final String STATS_PATH = "/llm/stats";
    public static final String ANSWERED_PATH = "/llm/answered";
    private static final String COMPLETIONS_PATH = "(/v1)?/chat/completions";
    private static final String API_PREFIX = "/v1";
    // A load run keeps one request open per agent for minutes; the delays are served asynchronously, so threads are not held by them.
    private static final int CONTAINER_THREADS = 200;
    private static final int RESPONSE_THREADS = 16;
    private static final int JOURNAL_ENTRIES = 500;

    private final ScriptedAnswers answers;

    public LlmProviderDouble() {
        this(DYNAMIC_PORT);
    }

    /** Starts the double on the port, for a stack whose agents reach the model at a fixed address. */
    public LlmProviderDouble(int port) {
        this(port, new ScriptedAnswers());
    }

    private LlmProviderDouble(int port, ScriptedAnswers answers) {
        super(wireMockConfig().port(port).containerThreads(CONTAINER_THREADS).asynchronousResponseEnabled(true)
                .asynchronousResponseThreads(RESPONSE_THREADS).maxRequestJournalEntries(JOURNAL_ENTRIES), answers);
        this.answers = answers;
        var answered = aResponse().withTransformers(ScriptedAnswers.NAME);
        server.stubFor(post(urlPathMatching(COMPLETIONS_PATH)).willReturn(answered));
        server.stubFor(put(urlPathEqualTo(SCRIPT_PATH)).willReturn(answered));
        server.stubFor(get(urlPathEqualTo(UNMATCHED_PATH)).willReturn(answered));
        server.stubFor(get(urlPathEqualTo(STATS_PATH)).willReturn(answered));
        server.stubFor(get(urlPathEqualTo(ANSWERED_PATH)).willReturn(answered));
    }

    /** The base URL an agent's OpenAI client is given ({@code OPENAI_ENDPOINT}). */
    public @NotNull String endpoint() {
        return "%s%s".formatted(baseUrl(), API_PREFIX);
    }

    /** Answers from now on from the script, with its delays drawn afresh and no unmatched request recorded. */
    public void useScript(@NotNull Script script) {
        answers.use(script);
    }

    /** The requests that no rule could answer since the script was set, in the order they arrived. */
    public @NotNull List<Unmatched> unmatched() {
        return List.copyOf(answers.unmatched);
    }

    /** The requests the rules answered since the script was set, the latest 200, oldest first. */
    public @NotNull List<Answered> answered() {
        return List.copyOf(answers.answered);
    }

    /** How many requests each rule answered since the script was set, and how large they were, by rule name. */
    public @NotNull List<RuleStats> stats() {
        return answers.stats();
    }

    /** The rules tried in their order, and the latency of every rule that names none; one seed makes the delays of a run repeat. */
    public record Script(@JsonProperty(required = true) @NotNull LatencyProfile latency, long seed,
                         @JsonProperty(required = true) @NotNull List<Rule> rules) {
        public Script {
            rules = List.copyOf(rules);
        }
    }

    /**
     * The answers of one sub-agent, recognised by the tools its requests offer and, when set, a text of its system prompt and a text of
     * its user messages; a request whose conversation already holds n model answers gets the n-th answer. A {@code {{user[n]:regex}}}
     * in a text of an answer is replaced by the first group of the regex's n-th match (the first without {@code [n]}) in the request's
     * user messages, and an array element that is only a {@code {{user[*]:regex}}} by one element per match; {@code tool} instead of
     * {@code user} reads the request's tool results.
     */
    public record Rule(@JsonProperty(required = true) @NotNull String name, @JsonProperty(required = true) @NotNull List<String> whenTools,
                       @Nullable String whenSystemContains, @Nullable String whenUserContains, @Nullable LatencyProfile latency,
                       @JsonProperty(required = true) @NotNull List<Answer> answers) {
        public Rule {
            if (name.isBlank() || answers.isEmpty()) {
                throw new IllegalArgumentException("A rule needs a name and at least one answer, but '%s' has %d answers"
                        .formatted(name, answers.size()));
            }
            whenTools = List.copyOf(whenTools);
            answers = List.copyOf(answers);
        }

        public Rule(@NotNull String name, @NotNull List<String> whenTools, @Nullable String whenSystemContains,
                    @Nullable LatencyProfile latency, @NotNull List<Answer> answers) {
            this(name, whenTools, whenSystemContains, null, latency, answers);
        }

        boolean matches(@NotNull Set<String> offeredTools, @NotNull String systemPrompt, @NotNull String userText) {
            return offeredTools.containsAll(whenTools) && (whenSystemContains == null || systemPrompt.contains(whenSystemContains))
                    && (whenUserContains == null || userText.contains(whenUserContains));
        }
    }

    /** One model answer: the tool calls it makes in one response or, without any, its text. */
    public record Answer(@JsonSetter(nulls = Nulls.AS_EMPTY) @NotNull List<ToolCall> calls, @Nullable String content) {
        public Answer {
            if (calls.isEmpty() == (content == null)) {
                throw new IllegalArgumentException("An answer has either tool calls or a content, but it has %d calls and %s content"
                        .formatted(calls.size(), content == null ? "no" : "a"));
            }
            calls = List.copyOf(calls);
        }

        public static @NotNull Answer calls(@NotNull ToolCall... calls) {
            return new Answer(List.of(calls), null);
        }

        public static @NotNull Answer text(@NotNull String content) {
            return new Answer(List.of(), content);
        }
    }

    public record ToolCall(@JsonProperty(required = true) @NotNull String tool,
                           @JsonProperty(required = true) @NotNull JsonNode arguments) {
    }

    /** A request no rule could answer, with what identifies the sub-agent that sent it. */
    public record Unmatched(@NotNull String reason, int round, @NotNull Set<String> offeredTools, @NotNull String systemPromptStart) {
    }

    /**
     * A request a rule answered: the rule, the request's user messages, each image in them written as {@code [image]}, and its tool
     * results.
     */
    public record Answered(@NotNull String rule, @NotNull String userText, @NotNull String toolText) {
    }

    /** The text that stands for an image of a user message in {@link Answered#userText()}. */
    public static final String IMAGE_MARKER = "[image]";

    /** The requests one rule answered and their size in characters, the request's whole JSON with its prompt and tool schemas. */
    public record RuleStats(@NotNull String rule, long requests, long maxRequestCharacters, double averageRequestCharacters) {
    }

    /** How long a model takes to answer: a delay drawn uniformly from the profile's range. */
    public enum LatencyProfile {
        NONE(Duration.ZERO, Duration.ZERO),
        FAST(ofSeconds(1), ofSeconds(8)),
        REASONING(ofSeconds(20), ofSeconds(30)),
        REASONING_SLOW(ofSeconds(30), ofSeconds(120)),
        ON_PREM(ofSeconds(180), ofSeconds(240));

        private final Duration shortest;
        private final Duration longest;

        LatencyProfile(Duration shortest, Duration longest) {
            this.shortest = shortest;
            this.longest = longest;
        }

        /** The name a script gives the profile, e.g. {@code reasoning-slow}. */
        @JsonValue
        public @NotNull String wireName() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        /** The delay of one answer, the same for the same draw seed. */
        long delayMillis(long drawSeed) {
            return new SplittableRandom(drawSeed).nextLong(shortest.toMillis(), longest.toMillis() + 1);
        }
    }

    /** Answers the completions, script and unmatched routes; the script is replaced as a whole, so concurrent answers see one script. */
    private static final class ScriptedAnswers implements ResponseDefinitionTransformerV2 {
        static final String NAME = "scripted-llm-answers";
        private static final Logger LOG = LoggerFactory.getLogger(ScriptedAnswers.class);
        private static final ObjectMapper JSON = new ObjectMapper();
        private static final Set<String> SYSTEM_ROLES = Set.of("system", "developer");
        private static final Pattern TEMPLATE = Pattern.compile("\\{\\{(user|tool)(?:\\[(\\d+)])?:(.+?)}}");
        private static final Pattern EVERY_MATCH_TEMPLATE = Pattern.compile("\\{\\{(user|tool)\\[\\*]:(.+)}}");
        private static final String JSON_CONTENT = "application/json";
        // A provider bills an image by its size, not by its base64 characters, which would count a screenshot as ~150,000 tokens.
        private static final Pattern INLINE_IMAGE = Pattern.compile("data:image/[^\"]+");
        private static final int CHARACTERS_PER_TOKEN = 4;
        private static final int SYSTEM_PROMPT_START = 200;
        static final int ANSWERED_KEPT = 200;
        private static final int OK = 200;
        private static final int BAD_REQUEST = 400;

        private volatile Script script = new Script(LatencyProfile.NONE, 0, List.of());
        private final Map<String, AtomicLong> drawsByRuleRound = new ConcurrentHashMap<>();
        private final List<Unmatched> unmatched = new CopyOnWriteArrayList<>();
        private final Deque<Answered> answered = new ConcurrentLinkedDeque<>();
        private final Map<String, RequestSizes> requestSizesByRule = new ConcurrentHashMap<>();
        private final AtomicLong completions = new AtomicLong();

        @Override
        public String getName() {
            return NAME;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            var request = serveEvent.getRequest();
            var path = request.getUrl().split("\\?", 2)[0];
            return switch (path) {
                case SCRIPT_PATH -> replaceScript(request.getBodyAsString());
                case UNMATCHED_PATH -> json(OK, JSON.valueToTree(unmatched));
                case STATS_PATH -> json(OK, JSON.valueToTree(stats()));
                case ANSWERED_PATH -> json(OK, JSON.valueToTree(answered));
                default -> complete(bodyOf(request));
            };
        }

        void use(Script newScript) {
            drawsByRuleRound.clear();
            unmatched.clear();
            answered.clear();
            requestSizesByRule.clear();
            script = newScript;
            LOG.info("The LLM double answers from {} rules, latency {} and seed {}", newScript.rules().size(),
                    newScript.latency().wireName(), newScript.seed());
        }

        private record RequestSizes(long count, long max, long total) {
            RequestSizes plus(RequestSizes other) {
                return new RequestSizes(count + other.count, Math.max(max, other.max), total + other.total);
            }
        }

        List<RuleStats> stats() {
            return requestSizesByRule.entrySet().stream()
                    .map(entry -> new RuleStats(entry.getKey(), entry.getValue().count(), entry.getValue().max(),
                            (double) entry.getValue().total() / entry.getValue().count()))
                    .sorted(Comparator.comparing(RuleStats::rule))
                    .toList();
        }

        private void recordRequestSize(String rule, JsonNode request) {
            long size = request.toString().length();
            requestSizesByRule.merge(rule, new RequestSizes(1, size, size), RequestSizes::plus);
        }

        // A load run answers thousands of requests, so only the latest are kept.
        private void recordAnswered(String rule, JsonNode request) {
            answered.addLast(new Answered(rule, userTextWithImages(request), textOfRole(request, "tool")));
            while (answered.size() > ANSWERED_KEPT) {
                answered.pollFirst();
            }
        }

        private static String userTextWithImages(JsonNode request) {
            return StreamSupport.stream(request.path("messages").spliterator(), false)
                    .filter(message -> message.path("role").asText().equals("user"))
                    .map(message -> message.path("content"))
                    .map(content -> !content.isArray() ? content.asText() : StreamSupport.stream(content.spliterator(), false)
                            .map(part -> part.has("image_url") ? IMAGE_MARKER : part.path("text").asText())
                            .collect(joining("\n")))
                    .collect(joining("\n"));
        }

        private ResponseDefinition replaceScript(String body) {
            try {
                use(JSON.readValue(body, Script.class));
                return responseDefinition().withStatus(OK).build();
            } catch (JsonProcessingException | IllegalArgumentException e) {
                var message = "The LLM double rejected the script: %s".formatted(e.getMessage());
                LOG.warn(message, e);
                return error(message);
            }
        }

        private ResponseDefinition complete(JsonNode request) {
            var offeredTools = offeredTools(request);
            var systemPrompt = systemPrompt(request);
            var round = modelAnswers(request);
            var conversation = new Conversation(textOfRole(request, "user"), textOfRole(request, "tool"));
            var current = script;
            var rule = current.rules().stream().filter(candidate -> candidate.matches(offeredTools, systemPrompt, conversation.userText()))
                    .findFirst();
            if (rule.isEmpty()) {
                return refuse(new Unmatched("No rule matches the request", round, offeredTools, start(systemPrompt)));
            }
            var matched = rule.get();
            recordRequestSize(matched.name(), request);
            recordAnswered(matched.name(), request);
            if (round >= matched.answers().size()) {
                var reason = "Rule '%s' has no answer for round %d".formatted(matched.name(), round);
                return refuse(new Unmatched(reason, round, offeredTools, start(systemPrompt)));
            }
            var missingMatches = new ArrayList<String>();
            var answer = rendered(matched.answers().get(round), conversation, missingMatches);
            if (!missingMatches.isEmpty()) {
                var reason = "Rule '%s' found no match in the conversation for %s".formatted(matched.name(), missingMatches);
                return refuse(new Unmatched(reason, round, offeredTools, start(systemPrompt)));
            }
            var completion = completion(request, answer, round);
            return responseDefinition().withStatus(OK).withHeader("Content-Type", JSON_CONTENT).withBody(completion.toString())
                    .withFixedDelay((int) delayMillis(current, matched, round)).build();
        }

        private long delayMillis(Script current, Rule rule, int round) {
            var draw = drawsByRuleRound.computeIfAbsent("%s#%d".formatted(rule.name(), round), _ -> new AtomicLong()).getAndIncrement();
            var latency = requireNonNullElse(rule.latency(), current.latency());
            return latency.delayMillis(Objects.hash(current.seed(), rule.name(), round, draw));
        }

        private ObjectNode completion(JsonNode request, Answer answer, int round) {
            var completion = JSON.createObjectNode()
                    .put("id", "chatcmpl-%d".formatted(completions.incrementAndGet()))
                    .put("object", "chat.completion")
                    .put("created", Instant.now().getEpochSecond())
                    .put("model", request.path("model").asText());
            var message = message(answer, round);
            var choice = completion.putArray("choices").addObject();
            choice.put("index", 0).set("message", message);
            choice.put("finish_reason", answer.calls().isEmpty() ? "stop" : "tool_calls");
            var promptTokens = INLINE_IMAGE.matcher(request.toString()).replaceAll("").length() / CHARACTERS_PER_TOKEN;
            var completionTokens = message.toString().length() / CHARACTERS_PER_TOKEN;
            completion.putObject("usage").put("prompt_tokens", promptTokens).put("completion_tokens", completionTokens)
                    .put("total_tokens", promptTokens + completionTokens);
            return completion;
        }

        /** The texts of a request that templates read: its user messages and its tool results, each joined by line breaks. */
        private record Conversation(@NotNull String userText, @NotNull String toolText) {
            String textOf(String source) {
                return source.equals("tool") ? toolText : userText;
            }
        }

        private static Answer rendered(Answer answer, Conversation conversation, List<String> missingMatches) {
            if (answer.calls().isEmpty()) {
                return Answer.text(renderedText(requireNonNull(answer.content()), conversation, missingMatches));
            }
            return new Answer(answer.calls().stream()
                    .map(call -> new ToolCall(call.tool(), rendered(call.arguments(), conversation, missingMatches)))
                    .toList(), null);
        }

        private static JsonNode rendered(JsonNode node, Conversation conversation, List<String> missingMatches) {
            if (node.isTextual()) {
                return TextNode.valueOf(renderedText(node.asText(), conversation, missingMatches));
            }
            if (node.isArray()) {
                var array = JSON.createArrayNode();
                node.forEach(element -> addRendered(array, element, conversation, missingMatches));
                return array;
            }
            if (node.isObject()) {
                var object = JSON.createObjectNode();
                node.properties().forEach(property ->
                        object.set(property.getKey(), rendered(property.getValue(), conversation, missingMatches)));
                return object;
            }
            return node;
        }

        // An element that is only a {{user[*]:regex}} or {{tool[*]:regex}} becomes one element per match.
        private static void addRendered(ArrayNode array, JsonNode element, Conversation conversation, List<String> missingMatches) {
            var everyMatch = element.isTextual() ? EVERY_MATCH_TEMPLATE.matcher(element.asText()) : null;
            if (everyMatch == null || !everyMatch.matches()) {
                array.add(rendered(element, conversation, missingMatches));
                return;
            }
            var matches = Pattern.compile(everyMatch.group(2)).matcher(conversation.textOf(everyMatch.group(1))).results().toList();
            if (matches.isEmpty()) {
                missingMatches.add(element.asText());
            }
            matches.forEach(match -> array.add(match.group(match.groupCount() > 0 ? 1 : 0)));
        }

        private static String renderedText(String text, Conversation conversation, List<String> missingMatches) {
            return TEMPLATE.matcher(text).replaceAll(template -> {
                var index = template.group(2) == null ? 0 : Integer.parseInt(template.group(2));
                var matches = Pattern.compile(template.group(3)).matcher(conversation.textOf(template.group(1))).results().toList();
                if (index >= matches.size()) {
                    missingMatches.add(template.group());
                    return "";
                }
                var match = matches.get(index);
                return Matcher.quoteReplacement(match.group(match.groupCount() > 0 ? 1 : 0));
            });
        }

        private static ObjectNode message(Answer answer, int round) {
            var message = JSON.createObjectNode().put("role", "assistant");
            if (answer.calls().isEmpty()) {
                return message.put("content", answer.content());
            }
            message.putNull("content");
            var toolCalls = message.putArray("tool_calls");
            for (var index = 0; index < answer.calls().size(); index++) {
                var call = answer.calls().get(index);
                var toolCall = toolCalls.addObject().put("id", "call_%d_%d".formatted(round, index)).put("type", "function");
                toolCall.putObject("function").put("name", call.tool()).put("arguments", call.arguments().toString());
            }
            return message;
        }

        private ResponseDefinition refuse(Unmatched request) {
            unmatched.add(request);
            LOG.warn("The LLM double could not answer: {} (tools {})", request.reason(), request.offeredTools());
            return error(request.reason());
        }

        private static ResponseDefinition error(String message) {
            var body = JSON.createObjectNode();
            body.putObject("error").put("message", message).put("type", "invalid_request_error");
            return json(BAD_REQUEST, body);
        }

        private static ResponseDefinition json(int status, JsonNode body) {
            return responseDefinition().withStatus(status).withHeader("Content-Type", JSON_CONTENT).withBody(body.toString()).build();
        }

        private static Set<String> offeredTools(JsonNode request) {
            return StreamSupport.stream(request.path("tools").spliterator(), false)
                    .map(tool -> tool.path("function").path("name").asText())
                    .collect(toUnmodifiableSet());
        }

        private static String systemPrompt(JsonNode request) {
            return StreamSupport.stream(request.path("messages").spliterator(), false)
                    .filter(message -> SYSTEM_ROLES.contains(message.path("role").asText()))
                    .map(message -> textOf(message.path("content")))
                    .collect(joining("\n"));
        }

        // A message's content is a string or an array of text parts.
        private static String textOf(JsonNode content) {
            if (!content.isArray()) {
                return content.asText();
            }
            return StreamSupport.stream(content.spliterator(), false).map(part -> part.path("text").asText()).collect(joining("\n"));
        }

        private static String textOfRole(JsonNode request, String role) {
            return StreamSupport.stream(request.path("messages").spliterator(), false)
                    .filter(message -> message.path("role").asText().equals(role))
                    .map(message -> textOf(message.path("content")))
                    .collect(joining("\n"));
        }

        private static int modelAnswers(JsonNode request) {
            return (int) StreamSupport.stream(request.path("messages").spliterator(), false)
                    .filter(message -> message.path("role").asText().equals("assistant"))
                    .count();
        }

        private static String start(String systemPrompt) {
            return systemPrompt.length() <= SYSTEM_PROMPT_START ? systemPrompt : systemPrompt.substring(0, SYSTEM_PROMPT_START);
        }
    }
}
