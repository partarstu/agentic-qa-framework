// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.vector.sync.InMemoryMetadataRecords;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.ErrorHistory;
import org.quaia.orchestrator.dashboard.ErrorHistory.ErrorRecord;
import org.quaia.orchestrator.dashboard.ErrorRecorder;
import org.quaia.orchestrator.workflows.RagSyncTrigger.AdminApi;
import org.quaia.orchestrator.workflows.RagSyncTrigger.JobStarted;
import org.quaia.orchestrator.workflows.RagSyncTrigger.ServiceAnswered;
import org.quaia.orchestrator.workflows.RagSyncTrigger.SyncStart;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.javalin.http.HttpStatus.BAD_GATEWAY;
import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus.RUNNING;

class RagSyncTriggerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JOB_NAME = "projects/p/locations/us-central1/jobs/rag-sync";
    private static final String JOB_PATH = "/v2/%s:run".formatted(JOB_NAME);
    private static final String OPERATION = "projects/p/locations/us-central1/operations/op-1";
    private static final String JIRA_PATH = "/sync/jira";
    private static final String LOCK_ID = "sync-lock-jira:PROJ";
    private static final String OUTCOME_ID = "sync-outcome-jira:PROJ";
    private static final JiraSyncRequest JIRA = new JiraSyncRequest("PROJ");
    private static final String NO_RUNTIME = """
            No RAG sync runtime is configured: set RAG_SYNC_JOB_NAME (job mode) or RAG_SYNC_SERVICE_URL (local mode).""";
    private static final String UNCONFIRMED_SUFFIX = " The start is unconfirmed; the lock expires automatically.";
    private static final String ADMIN_API_UNREACHABLE =
            "Failed to start the RAG sync for scope jira:PROJ: Cloud Run Admin API could not be reached:";
    private static final Duration TEST_ADMIN_API_TIMEOUT = Duration.ofSeconds(5);
    private static final String UNCONFIRMED_HOLDER = "unconfirmed-run";

    private WireMockServer server;
    private InMemoryMetadataRecords metadata;
    private final ErrorHistory history = mock(ErrorHistory.class);
    private final List<ErrorRecord> errors = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
        metadata = new InMemoryMetadataRecords();
        doAnswer(invocation -> errors.add(invocation.getArgument(0))).when(history).add(any());
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    private RagSyncTrigger jobTrigger() {
        return trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME), () -> "token-1", TEST_ADMIN_API_TIMEOUT);
    }

    private RagSyncTrigger localTrigger(Map<String, String> settings) {
        var environment = new HashMap<>(settings);
        environment.put("RAG_SYNC_SERVICE_URL", server.baseUrl());
        return trigger(environment, () -> "token-1", TEST_ADMIN_API_TIMEOUT);
    }

    private RagSyncTrigger trigger(Map<String, String> environment, Supplier<String> accessTokens, Duration adminApiTimeout) {
        return new RagSyncTrigger(new OrchestratorConfig(environment(environment)), metadata.mock, new ErrorRecorder(history),
                new AdminApi(server.baseUrl(), adminApiTimeout, accessTokens));
    }

    private void answerJobStart(ResponseDefinitionBuilder answer) {
        server.stubFor(post(urlEqualTo(JOB_PATH)).willReturn(answer));
    }

    private void answerLocally(String path, ResponseDefinitionBuilder answer) {
        server.stubFor(post(urlEqualTo(path)).willReturn(answer));
    }

    private HttpFailure failureOf(RagSyncTrigger trigger, SyncSource source, SyncRequest request) {
        try {
            trigger.trigger(source, request);
        } catch (HttpFailure failure) {
            return failure;
        }
        throw new AssertionError("The trigger did not fail");
    }

    private String lockToken(String lockId) {
        return metadata.records.get(lockId).path("holderToken").asText();
    }

    private void assertOutcome(String status, String message) {
        var outcome = metadata.records.get(OUTCOME_ID);
        assertThat(outcome.path("status").asText()).isEqualTo(status);
        assertThat(outcome.path("message").asText()).isEqualTo(message);
        assertThat(outcome.path("syncType").asText()).isEqualTo("jira");
    }

    private void failOutcomeWrites() {
        doThrow(new IllegalStateException("The metadata collection cannot be reached.")).when(metadata.mock).write(eq(OUTCOME_ID), any());
    }

    private List<String> recordedErrors() {
        return errors.stream().map(ErrorRecord::message).toList();
    }

    private static JsonNode json(String text) {
        try {
            return JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Nested
    class Acquisition {

        @Test
        void trigger_shouldRefuseWith503AndRecordIt_whenNoModeIsConfigured() {
            var failure = failureOf(trigger(Map.of(), () -> "token-1", TEST_ADMIN_API_TIMEOUT), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE);
            assertThat(failure).hasMessage(NO_RUNTIME);
            assertThat(recordedErrors()).containsExactly(NO_RUNTIME);
            assertThat(metadata.records).isEmpty();
        }

        @Test
        void trigger_shouldRefuseWith409AndRecordIt_whenALiveLockHoldsTheScope() {
            metadata.store(LOCK_ID, Map.of("kind", "sync-lock", "scope", "jira:PROJ", "holderToken", "other-run",
                    "acquiredAt", 1763300000.0, "expiresAt", 4102444800.25, "started", true));
            var expected = "A sync is already running for scope jira:PROJ (started at 1763300000.0, lock expires at 4102444800.25).";

            var failure = failureOf(jobTrigger(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(CONFLICT);
            assertThat(failure).hasMessage(expected);
            assertThat(recordedErrors()).containsExactly(expected);
            assertThat(lockToken(LOCK_ID)).isEqualTo("other-run");
            assertThat(metadata.records).doesNotContainKey(OUTCOME_ID);
            assertThat(server.getAllServeEvents()).isEmpty();
        }

        @Test
        void triggerUnlessRunning_shouldGiveNothingAndRecordNothing_whenALiveLockHoldsTheScope() {
            storeLiveLock();
            var trigger = jobTrigger();

            assertThat(trigger.triggerUnlessRunning(SyncSource.JIRA, JIRA)).isEmpty();
            assertThat(trigger.isLocked(new SyncScope("jira", "PROJ"))).isTrue();
            assertThat(recordedErrors()).isEmpty();
            assertThat(lockToken(LOCK_ID)).isEqualTo("other-run");
            assertThat(server.getAllServeEvents()).isEmpty();
        }

        @Test
        void triggerUnlessRunning_shouldStartTheSyncAndGiveItsOutcome_whenTheScopeIsFree() {
            answerLocally(JIRA_PATH, okJson("{}"));
            var trigger = localTrigger(Map.of());
            var scope = new SyncScope("jira", "PROJ");
            assertThat(trigger.isLocked(scope)).isFalse();

            assertThat(trigger.triggerUnlessRunning(SyncSource.JIRA, JIRA)).containsInstanceOf(ServiceAnswered.class);
            assertThat(trigger.isLocked(scope)).isTrue();
            assertThat(trigger.outcomeOf(scope)).hasValueSatisfying(outcome -> assertThat(outcome.status()).isEqualTo(RUNNING));
        }

        @Test
        void triggerUnlessRunning_shouldRefuseWith503AndRecordIt_whenNoModeIsConfigured() {
            var trigger = trigger(Map.of(), () -> "token-1", TEST_ADMIN_API_TIMEOUT);

            assertThatThrownBy(() -> trigger.triggerUnlessRunning(SyncSource.JIRA, JIRA)).isInstanceOfSatisfying(HttpFailure.class,
                    failure -> assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE));
            assertThat(recordedErrors()).containsExactly(NO_RUNTIME);
        }

        private void storeLiveLock() {
            metadata.store(LOCK_ID, Map.of("kind", "sync-lock", "scope", "jira:PROJ", "holderToken", "other-run",
                    "acquiredAt", 1763300000.0, "expiresAt", 4102444800.25, "started", true));
        }

        @Test
        void trigger_shouldTakeTheLockForTheConfiguredLifetime() {
            answerLocally(JIRA_PATH, okJson("{}"));
            var config = new OrchestratorConfig(environment(Map.of("RAG_SYNC_SERVICE_URL", server.baseUrl(), "RAG_SYNC_LOCK_TTL_SECONDS", "120")));

            new RagSyncTrigger(config, metadata.mock, new ErrorRecorder(history)).trigger(SyncSource.JIRA, JIRA);

            var lock = metadata.records.get(LOCK_ID);
            assertThat(lock.path("expiresAt").asDouble() - lock.path("acquiredAt").asDouble()).isEqualTo(120.0);
            assertThat(lock.path("started").asBoolean()).isFalse();
        }

        @Test
        void trigger_shouldTakeOverALockWhoseStartWasNeverConfirmed_onceTheConfiguredStartAllowanceHasPassed() {
            answerLocally(JIRA_PATH, okJson("{}"));
            storeUnconfirmedLockAcquiredSecondsAgo(120);

            triggerWithStartAllowanceOfAMinute().trigger(SyncSource.JIRA, JIRA);

            assertThat(lockToken(LOCK_ID)).isNotEqualTo(UNCONFIRMED_HOLDER);
            assertThat(server.findAll(postRequestedFor(urlEqualTo(JIRA_PATH)))).hasSize(1);
        }

        @Test
        void trigger_shouldRefuseWith409_whileTheConfiguredStartAllowanceOfALockWhoseStartWasNeverConfirmedLasts() {
            storeUnconfirmedLockAcquiredSecondsAgo(30);

            var failure = failureOf(triggerWithStartAllowanceOfAMinute(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(CONFLICT);
            assertThat(lockToken(LOCK_ID)).isEqualTo(UNCONFIRMED_HOLDER);
            assertThat(server.getAllServeEvents()).isEmpty();
        }

        private void storeUnconfirmedLockAcquiredSecondsAgo(int seconds) {
            double now = Instant.now().getEpochSecond();
            metadata.store(LOCK_ID, Map.of("kind", "sync-lock", "scope", "jira:PROJ", "holderToken", UNCONFIRMED_HOLDER,
                    "acquiredAt", now - seconds, "expiresAt", now + 3600, "started", false));
        }

        private RagSyncTrigger triggerWithStartAllowanceOfAMinute() {
            var config = new OrchestratorConfig(environment(Map.of("RAG_SYNC_SERVICE_URL", server.baseUrl(), "RAG_SYNC_START_ALLOWANCE_SECONDS", "60")));
            return new RagSyncTrigger(config, metadata.mock, new ErrorRecorder(history));
        }

        @Test
        @Timeout(10)
        void trigger_shouldSerializeTheAcquisitions_soThatOnlyOneOfTwoRequestsForAScopeTakesItsLock() throws Exception {
            answerLocally(JIRA_PATH, okJson("{}"));
            var trigger = localTrigger(Map.of());
            var readsInProgress = new AtomicInteger();
            var mostReadsAtOnce = new AtomicInteger();
            var secondReadStarted = new CountDownLatch(1);
            doAnswer(call -> {
                if (readsInProgress.incrementAndGet() > 1) {
                    secondReadStarted.countDown();
                }
                mostReadsAtOnce.accumulateAndGet(readsInProgress.get(), Math::max);
                // Without the serialization the other request reads the free scope meanwhile.
                secondReadStarted.await(300, TimeUnit.MILLISECONDS);
                readsInProgress.decrementAndGet();
                return Optional.ofNullable(metadata.records.get(LOCK_ID));
            }).when(metadata.mock).read(eq(LOCK_ID));
            var startGate = new CountDownLatch(1);

            List<Future<SyncStart>> starts;
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                Supplier<Future<SyncStart>> start = () -> executor.submit(() -> {
                    startGate.await();
                    return trigger.trigger(SyncSource.JIRA, JIRA);
                });
                starts = List.of(start.get(), start.get());
                startGate.countDown();
            }

            assertThat(mostReadsAtOnce).hasValue(1);
            assertThat(starts).filteredOn(start -> start.state() == Future.State.SUCCESS).hasSize(1);
            assertThat(starts).filteredOn(start -> start.state() == Future.State.FAILED)
                    .singleElement()
                    .satisfies(start -> assertThat(start.exceptionNow()).isInstanceOfSatisfying(HttpFailure.class,
                            failure -> assertThat(failure.status()).isEqualTo(CONFLICT)));
        }

        @Test
        @Timeout(10)
        void trigger_shouldLetAnotherScopeTakeItsLock_whileARunOfTheLocalServiceIsInProgress() throws Exception {
            answerLocally(JIRA_PATH, okJson("{}").withFixedDelay(3000));
            answerLocally("/sync/confluence", okJson("{}"));
            var trigger = localTrigger(Map.of());
            var jiraRunStarting = new CountDownLatch(1);
            doAnswer(call -> {
                metadata.records.put(OUTCOME_ID, JSON.valueToTree(call.getArgument(1)));
                jiraRunStarting.countDown();
                return null;
            }).when(metadata.mock).write(eq(OUTCOME_ID), any());

            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var jiraRun = executor.submit(() -> trigger.trigger(SyncSource.JIRA, JIRA));
                assertThat(jiraRunStarting.await(5, TimeUnit.SECONDS)).isTrue();

                var confluenceStart = trigger.trigger(SyncSource.CONFLUENCE, new ConfluenceSyncRequest("DEV", null, null, false));

                assertThat(confluenceStart).isEqualTo(new ServiceAnswered(200, json("{}")));
                assertThat(jiraRun.isDone()).isFalse();
            }
        }
    }

    @Nested
    class JobMode {

        @Test
        void trigger_shouldStartTheJobWithTheScopeArgumentsAndTheLockToken_andGiveItsExecution() {
            answerJobStart(okJson("{\"name\": \"%s\", \"metadata\": {}}".formatted(OPERATION)));
            var request = new ConfluenceSyncRequest("~dev", 12345L, "^report.*\\.pdf$", true);
            var trigger = jobTrigger();

            var messages = loggedMessagesOf(RagSyncTrigger.class, () ->
                    assertThat(trigger.trigger(SyncSource.CONFLUENCE, request)).isEqualTo(new JobStarted(OPERATION)));

            var sent = server.findAll(postRequestedFor(urlEqualTo(JOB_PATH))).getFirst();
            assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer token-1");
            assertThat(json(sent.getBodyAsString())).isEqualTo(json("""
                    {"overrides": {"containerOverrides": [{"args": ["confluence", "--space-key", "~dev", "--page-id", "12345",\
                     "--attachment-name-pattern", "^report.*\\\\.pdf$", "--skip-page-body", "--lock-token", "%s"]}]}}\
                    """.formatted(lockToken("sync-lock-confluence:~dev"))));
            assertThat(messages).containsExactly("Started RAG sync job execution %s for scope confluence.".formatted(OPERATION));
        }

        @Test
        void trigger_shouldWriteTheRunningOutcomeBeforeTheStart_andLeaveItToTheRun() {
            answerJobStart(okJson("{\"name\": \"%s\"}".formatted(OPERATION)));

            jobTrigger().trigger(SyncSource.JIRA, JIRA);

            assertOutcome("running", "Sync start requested.");
            assertThat(metadata.records.get(OUTCOME_ID).path("startedAt").asText()).isNotEmpty();
            assertThat(metadata.records).containsKey(LOCK_ID);
        }

        @Test
        void trigger_shouldStartTheJob_whenTheLocalServiceIsConfiguredToo() {
            answerJobStart(okJson("{\"name\": \"%s\"}".formatted(OPERATION)));
            var trigger = trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME, "RAG_SYNC_SERVICE_URL", server.baseUrl()), () -> "token-1",
                    TEST_ADMIN_API_TIMEOUT);

            assertThat(trigger.trigger(SyncSource.JIRA, JIRA)).isEqualTo(new JobStarted(OPERATION));
            assertThat(server.findAll(postRequestedFor(urlEqualTo(JIRA_PATH)))).isEmpty();
        }

        @Test
        void trigger_shouldGiveNoExecution_whenTheAnswerNamesNone() {
            answerJobStart(okJson("{}"));

            assertThat(jobTrigger().trigger(SyncSource.JIRA, JIRA)).isEqualTo(new JobStarted(null));
        }

        static Stream<Arguments> refusals() {
            return Stream.of(
                    arguments(400, "{\"error\": {\"code\": 400, \"message\": \"Invalid argument\"}}", "400 Invalid argument"),
                    arguments(403, "{\"error\": {\"code\": 403, \"message\": \"Permission 'run.jobs.runWithOverrides' denied\"}}",
                            "403 Permission 'run.jobs.runWithOverrides' denied"),
                    arguments(404, "{\"error\": {\"code\": 404, \"message\": \"Job not found\"}}", "404 Job not found"),
                    arguments(429, "Quota exceeded", "429 Quota exceeded"),
                    arguments(403, "", "403"));
        }

        @ParameterizedTest
        @MethodSource("refusals")
        void trigger_shouldReleaseTheLockAndFailDefinitely_whenTheAdminApiRejectsTheStart(int status, String body, String reason) {
            answerJobStart(aResponse().withStatus(status).withBody(body));
            var expected = "Failed to start the RAG sync for scope jira:PROJ: %s".formatted(reason);

            var failure = failureOf(jobTrigger(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE);
            assertThat(failure).hasMessage(expected);
            assertThat(recordedErrors()).containsExactly(expected);
            assertThat(metadata.records).doesNotContainKey(LOCK_ID);
            assertOutcome("failed", expected);
            assertThat(server.findAll(postRequestedFor(urlEqualTo(JOB_PATH)))).hasSize(1);
        }

        static Stream<Arguments> serverFailures() {
            return Stream.of(
                    arguments(500, "{\"error\": {\"code\": 500, \"message\": \"Internal error\"}}", "500 Internal error"),
                    arguments(503, "{\"error\": {\"code\": 503, \"message\": \"The service is currently unavailable\"}}",
                            "503 The service is currently unavailable"),
                    arguments(302, "", "302"));
        }

        @ParameterizedTest
        @MethodSource("serverFailures")
        void trigger_shouldKeepTheLockAndReportAnUnconfirmedStart_whenTheAdminApiFails(int status, String body, String reason) {
            answerJobStart(aResponse().withStatus(status).withBody(body));

            assertUnconfirmed(jobTrigger(), "Failed to start the RAG sync for scope jira:PROJ: %s".formatted(reason));
            assertThat(server.findAll(postRequestedFor(urlEqualTo(JOB_PATH)))).hasSize(1);
        }

        @Test
        void trigger_shouldKeepTheLockAndReportAnUnconfirmedStart_whenTheConnectionDrops() {
            answerJobStart(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

            var failure = failureOf(jobTrigger(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
            assertThat(failure.getMessage()).startsWith(ADMIN_API_UNREACHABLE).endsWith(UNCONFIRMED_SUFFIX);
            assertThat(metadata.records).containsKey(LOCK_ID);
            assertThat(metadata.records.get(OUTCOME_ID).path("message").asText()).startsWith("Sync start unconfirmed: Failed to start");
            assertThat(server.findAll(postRequestedFor(urlEqualTo(JOB_PATH)))).hasSize(1);
        }

        @Test
        @Timeout(10)
        void trigger_shouldGiveUpAndReportAnUnconfirmedStart_whenTheAdminApiDoesNotAnswerInTime() {
            answerJobStart(okJson("{\"name\": \"%s\"}".formatted(OPERATION)).withFixedDelay(3000));
            var trigger = trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME), () -> "token-1", Duration.ofMillis(200));

            var failure = failureOf(trigger, SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
            assertThat(failure.getMessage()).startsWith(ADMIN_API_UNREACHABLE);
            assertThat(metadata.records).containsKey(LOCK_ID);
        }

        @Test
        void adminApi_shouldBeCloudRunsAndWaitAMinuteForTheAnswer() {
            var adminApi = AdminApi.cloudRun();

            assertThat(adminApi.url()).isEqualTo("https://run.googleapis.com");
            assertThat(adminApi.timeout()).isEqualTo(Duration.ofSeconds(60));
        }

        @Test
        void trigger_shouldKeepTheLockAndReportAnUnconfirmedStart_whenNoAccessTokenCanBeHad() {
            Supplier<String> noCredentials = () -> {
                throw new IllegalStateException("No application default credentials found.");
            };

            assertUnconfirmed(trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME), noCredentials, TEST_ADMIN_API_TIMEOUT),
                    "Failed to start the RAG sync for scope jira:PROJ: No application default credentials found.");
            assertThat(server.getAllServeEvents()).isEmpty();
        }

        @Test
        void trigger_shouldReportTheUnconfirmedStartAndRethrowTheError_whenTheStartFailsWithAnError() {
            var error = new OutOfMemoryError("Java heap space");
            Supplier<String> exhausted = () -> {
                throw error;
            };
            var trigger = trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME), exhausted, TEST_ADMIN_API_TIMEOUT);

            assertThatThrownBy(() -> trigger.trigger(SyncSource.JIRA, JIRA)).isSameAs(error);

            var message = "Failed to start the RAG sync for scope jira:PROJ: Java heap space";
            assertThat(recordedErrors()).containsExactly("Unconfirmed RAG sync start for jira:PROJ: %s".formatted(message));
            assertOutcome("running", "Sync start unconfirmed: %s".formatted(message));
            assertThat(metadata.records).containsKey(LOCK_ID);
        }

        @Test
        void trigger_shouldAnswerAndRecordADefiniteFailure_whenItsOutcomeCannotBeStored() {
            answerJobStart(aResponse().withStatus(403).withBody(""));
            failOutcomeWrites();
            var expected = "Failed to start the RAG sync for scope jira:PROJ: 403";

            var failure = failureOf(jobTrigger(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE);
            assertThat(failure).hasMessage(expected);
            assertThat(recordedErrors()).containsExactly(expected);
            assertThat(metadata.records).doesNotContainKeys(LOCK_ID, OUTCOME_ID);
        }

        @Test
        void trigger_shouldAnswerAndRecordAnUnconfirmedStart_whenItsOutcomeCannotBeStored() {
            answerJobStart(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));
            failOutcomeWrites();

            var failure = failureOf(jobTrigger(), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
            assertThat(failure.getMessage()).startsWith(ADMIN_API_UNREACHABLE).endsWith(UNCONFIRMED_SUFFIX);
            assertThat(recordedErrors()).singleElement().asString().startsWith("Unconfirmed RAG sync start for jira:PROJ: ");
            assertThat(metadata.records).containsKey(LOCK_ID).doesNotContainKey(OUTCOME_ID);
        }

        @Test
        void trigger_shouldRecordTheUnconfirmedStartAndRethrowTheError_whenItsOutcomeCannotBeStored() {
            var error = new OutOfMemoryError("Java heap space");
            Supplier<String> exhausted = () -> {
                throw error;
            };
            failOutcomeWrites();

            assertThatThrownBy(() -> trigger(Map.of("RAG_SYNC_JOB_NAME", JOB_NAME), exhausted, TEST_ADMIN_API_TIMEOUT)
                    .trigger(SyncSource.JIRA, JIRA)).isSameAs(error);

            assertThat(recordedErrors()).containsExactly(
                    "Unconfirmed RAG sync start for jira:PROJ: Failed to start the RAG sync for scope jira:PROJ: Java heap space");
            assertThat(metadata.records).containsKey(LOCK_ID).doesNotContainKey(OUTCOME_ID);
        }
    }

    @Nested
    class LocalMode {

        @Test
        void trigger_shouldForwardTheRequestWithTheLockTokenAndTheServiceKey_andGiveTheServicesAnswer() {
            var answer = "{\"message\": \"Jira sync completed.\", \"details\": {\"status\": \"completed\", \"processedCount\": 2}}";
            answerLocally(JIRA_PATH, okJson(answer));

            var start = localTrigger(Map.of("INTERNAL_SERVICE_API_KEY", "internal-key")).trigger(SyncSource.JIRA, JIRA);

            assertThat(start).isEqualTo(new ServiceAnswered(200, json(answer)));
            var sent = server.findAll(postRequestedFor(urlEqualTo(JIRA_PATH))).getFirst();
            assertThat(sent.getHeader("X-API-Key")).isEqualTo("internal-key");
            var body = json(sent.getBodyAsString());
            assertThat(body.fieldNames()).toIterable().containsExactly("projectKey", "lockToken");
            assertThat(body.path("projectKey").asText()).isEqualTo("PROJ");
            assertThat(body.path("lockToken").asText()).isEqualTo(lockToken(LOCK_ID)).isNotEmpty();
            assertOutcome("running", "Sync start requested.");
        }

        @Test
        void trigger_shouldSendNoServiceKey_whenNoneIsConfigured() {
            answerLocally(JIRA_PATH, okJson("{}"));

            localTrigger(Map.of()).trigger(SyncSource.JIRA, JIRA);

            assertThat(server.findAll(postRequestedFor(urlEqualTo(JIRA_PATH))).getFirst().containsHeader("X-API-Key")).isFalse();
        }

        @Test
        void trigger_shouldSendEverySetFieldOfTheRequest_includingAFlagThatIsOff() {
            answerLocally("/sync/confluence", okJson("{}"));

            localTrigger(Map.of()).trigger(SyncSource.CONFLUENCE, new ConfluenceSyncRequest("DEV", null, null, false));

            var body = json(server.findAll(postRequestedFor(urlEqualTo("/sync/confluence"))).getFirst().getBodyAsString());
            assertThat(body.fieldNames()).toIterable().containsExactly("spaceKey", "skipPageBody", "lockToken");
            assertThat(body.path("skipPageBody").isBoolean()).isTrue();
            assertThat(body.path("skipPageBody").asBoolean()).isFalse();
        }

        static Stream<Arguments> serviceFailures() {
            return Stream.of(
                    arguments(500, "{\"detail\": \"ConfluenceApiError: No space found for key 'PROJ'.\"}",
                            "ConfluenceApiError: No space found for key 'PROJ'."),
                    arguments(502, "gateway down", "502 gateway down"),
                    arguments(500, "{\"detail\": \"\"}", "500 {\"detail\": \"\"}"),
                    arguments(503, "{\"error\": \"busy\"}", "503 {\"error\": \"busy\"}"),
                    arguments(500, "[\"detail\"]", "500 [\"detail\"]"));
        }

        @ParameterizedTest
        @MethodSource("serviceFailures")
        void trigger_shouldReleaseTheLockAndFailDefinitelyWithTheServicesReason_whenTheServiceFails(int status, String body,
                                                                                                    String detail) {
            answerLocally(JIRA_PATH, aResponse().withStatus(status).withBody(body));
            var expected = "The local sync service failed: %s".formatted(detail);

            var failure = failureOf(localTrigger(Map.of()), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(SERVICE_UNAVAILABLE);
            assertThat(failure).hasMessage(expected);
            assertThat(recordedErrors()).containsExactly(expected);
            assertThat(metadata.records).doesNotContainKey(LOCK_ID);
            assertOutcome("failed", expected);
        }

        @ParameterizedTest
        @CsvSource({"401, false", "422, false", "409, true"})
        void trigger_shouldGiveTheRefusalAndFreeTheScope_unlessTheServiceReportsAnotherRunsLock(int status, boolean keepsTheLock) {
            answerLocally(JIRA_PATH, aResponse().withStatus(status).withBody("{\"detail\": \"rejected\"}"));

            var start = localTrigger(Map.of()).trigger(SyncSource.JIRA, JIRA);

            assertThat(start).isEqualTo(new ServiceAnswered(status, json("{\"detail\": \"rejected\"}")));
            assertThat(metadata.records.containsKey(LOCK_ID)).isEqualTo(keepsTheLock);
            assertOutcome("failed", "The local sync service rejected the request: %d.".formatted(status));
            assertThat(recordedErrors()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(ints = {200, 403})
        void trigger_shouldGiveAnAnswerThatIsNoJsonAsItsDetail(int status) {
            answerLocally(JIRA_PATH, aResponse().withStatus(status).withBody("<html>Proxy</html>"));

            var start = localTrigger(Map.of()).trigger(SyncSource.JIRA, JIRA);

            assertThat(start).isEqualTo(new ServiceAnswered(status, json("{\"detail\": \"<html>Proxy</html>\"}")));
        }

        @Test
        void trigger_shouldKeepTheLockAndReportAnUnconfirmedStart_whenTheServiceCannotBeReached() {
            answerLocally(JIRA_PATH, aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

            var failure = failureOf(localTrigger(Map.of()), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
            assertThat(failure.getMessage())
                    .startsWith("Failed to start the RAG sync for scope jira:PROJ: The local sync service could not be reached: ")
                    .endsWith(UNCONFIRMED_SUFFIX);
            assertThat(recordedErrors()).singleElement().asString()
                    .startsWith("Unconfirmed RAG sync start for jira:PROJ: Failed to start the RAG sync for scope jira:PROJ: ");
            assertThat(metadata.records).containsKey(LOCK_ID);
            assertThat(metadata.records.get(OUTCOME_ID).path("status").asText()).isEqualTo("running");
            assertThat(server.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
        }

        @Test
        @Timeout(10)
        void trigger_shouldGiveUpAfterTheJobTaskTimeout_andReportAnUnconfirmedStart() {
            answerLocally(JIRA_PATH, okJson("{}").withFixedDelay(4000));

            var failure = failureOf(localTrigger(Map.of("RAG_SYNC_JOB_TASK_TIMEOUT_SECONDS", "1")), SyncSource.JIRA, JIRA);

            assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
            assertThat(failure.getMessage()).contains("The local sync service could not be reached");
            assertThat(metadata.records).containsKey(LOCK_ID);
        }

        @Test
        void trigger_shouldThrowTheCancellation_withoutReportingAFailure_whenTheThreadIsInterrupted() {
            answerLocally(JIRA_PATH, okJson("{}"));
            var trigger = localTrigger(Map.of());
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> trigger.trigger(SyncSource.JIRA, JIRA)).isInstanceOf(CancellationException.class)
                        .hasMessage("The start of the RAG sync for scope jira:PROJ was cancelled.");

                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
            assertThat(recordedErrors()).isEmpty();
            assertOutcome("running", "Sync start requested.");
            assertThat(metadata.records).containsKey(LOCK_ID);
        }
    }

    private void assertUnconfirmed(RagSyncTrigger trigger, String message) {
        var failure = failureOf(trigger, SyncSource.JIRA, JIRA);

        assertThat(failure.status()).isEqualTo(BAD_GATEWAY);
        assertThat(failure).hasMessage("%s%s".formatted(message, UNCONFIRMED_SUFFIX));
        assertThat(recordedErrors()).containsExactly("Unconfirmed RAG sync start for jira:PROJ: %s".formatted(message));
        assertThat(metadata.records).containsKey(LOCK_ID);
        assertOutcome("running", "Sync start unconfirmed: %s".formatted(message));
    }
}
