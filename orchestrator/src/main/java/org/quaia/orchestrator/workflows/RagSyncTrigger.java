// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.orchestrator.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.JavalinAppFactory.ErrorBody;
import org.quaia.core.JavalinAppFactory.HttpFailure;
import org.quaia.core.dto.SyncRequest;
import org.quaia.core.dto.SyncSource;
import org.quaia.core.clients.HttpCalls;
import org.quaia.core.clients.HttpCalls.HttpCallPolicy;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Acquired;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Held;
import org.quaia.core.clients.vector.sync.SyncLockStore;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockRecord;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncOutcome;
import org.quaia.core.clients.vector.sync.SyncOutcomeStore.SyncStatus;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.model.CloudRunCredentials;
import org.quaia.core.utils.JsonMappers;
import org.quaia.orchestrator.OrchestratorConfig;
import org.quaia.orchestrator.dashboard.ErrorRecorder;

import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.HttpStatus.BAD_GATEWAY;
import static io.javalin.http.HttpStatus.CONFLICT;
import static io.javalin.http.HttpStatus.SERVICE_UNAVAILABLE;
import static java.util.Objects.requireNonNull;
import static org.quaia.core.InboundCredentialCheck.API_KEY_HEADER;
import static org.quaia.core.clients.HttpCalls.bearerAuthorization;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;
import static org.quaia.core.utils.CommonUtils.rethrowIfCancelled;
import static org.quaia.core.utils.CommonUtils.shortestDecimalText;
import static org.quaia.core.utils.JsonMappers.toData;

/**
 * Takes a sync scope's lock and starts its RAG sync as a Cloud Run job execution or through the local sync service, recording the
 * scope's outcome. A failed start either definitely started nothing, which frees the lock, or may have started a run, which keeps it.
 */
@Singleton
final class RagSyncTrigger {
    private static final Logger LOG = LoggerFactory.getLogger(RagSyncTrigger.class);
    private static final HttpCallPolicy ADMIN_API_CALLS = HttpCallPolicy.noRetries("Cloud Run Admin API");
    private static final HttpCallPolicy LOCAL_SERVICE = HttpCallPolicy.noRetries("The local sync service");
    private static final String LOCK_TOKEN_ARGUMENT = "--lock-token";
    private static final String LOCK_TOKEN_FIELD = "lockToken";
    private static final int CONFLICT_STATUS = 409;
    private static final String NO_RUNTIME = """
            No RAG sync runtime is configured: set RAG_SYNC_JOB_NAME (job mode) or RAG_SYNC_SERVICE_URL (local mode).""";
    private static final String START_REQUESTED = "Sync start requested.";
    private static final String UNCONFIRMED_START = "%s The start is unconfirmed; the lock expires automatically.";

    private final OrchestratorConfig config;
    private final SyncLockStore locks;
    private final SyncOutcomeStore outcomes;
    private final ErrorRecorder errors;
    private final AdminApi adminApi;
    // The orchestrator runs as one instance, and the lock store needs its acquisitions of one scope serialized.
    private final Object acquisition = new Object();

    /**
     * Where and how the Cloud Run Admin API is called to start the job.
     *
     * @param timeout      how long the answer may take, which the Admin API sends at once with the started operation
     * @param accessTokens the bearer tokens of the orchestrator's identity, which needs {@code run.jobs.runWithOverrides}
     */
    record AdminApi(@NotNull String url, @NotNull Duration timeout, @NotNull Supplier<String> accessTokens) {
        private static final String CLOUD_RUN_URL = "https://run.googleapis.com";
        static final Duration TIMEOUT = Duration.ofSeconds(60);

        static @NotNull AdminApi cloudRun() {
            return new AdminApi(CLOUD_RUN_URL, TIMEOUT, CloudRunCredentials.cloudPlatformAccessTokens());
        }
    }

    /** How a sync started: as a job execution, or by the local sync service's answer. */
    sealed interface SyncStart {
    }

    /** A job execution the Admin API started, named by its operation when the answer names one. */
    record JobStarted(@Nullable String execution) implements SyncStart {
    }

    /** The local sync service's answer: its JSON, or {@code {"detail": <its text>}} when it is no JSON. */
    record ServiceAnswered(int statusCode, @NotNull JsonNode body) implements SyncStart {
    }

    private record ContainerOverride(@NotNull List<String> args) {
    }

    private record Overrides(@NotNull List<ContainerOverride> containerOverrides) {
    }

    private record RunJobRequest(@NotNull Overrides overrides) {
    }

    private static final class StartFailure extends RuntimeException {
        private final boolean isDefinite;

        private StartFailure(@NotNull String message, boolean isDefinite) {
            super(message);
            this.isDefinite = isDefinite;
        }
    }

    @Inject
    RagSyncTrigger(@NotNull OrchestratorConfig config, @NotNull MetadataRecords records, @NotNull ErrorRecorder errors) {
        this(config, records, errors, AdminApi.cloudRun());
    }

    RagSyncTrigger(@NotNull OrchestratorConfig config, @NotNull MetadataRecords records, @NotNull ErrorRecorder errors,
                   @NotNull AdminApi adminApi) {
        this.config = config;
        this.locks = new SyncLockStore(records, config.ragSync().lockTtl(), config.ragSync().startAllowance());
        this.outcomes = new SyncOutcomeStore(records);
        this.errors = errors;
        this.adminApi = adminApi;
    }

    /**
     * Takes the scope's lock and starts the sync in the configured mode under the lock's token.
     *
     * @throws HttpFailure recorded in the error history: 503 when no mode is configured or the start definitely failed, 409
     *                             when another sync holds the scope's lock, 502 when the start is unconfirmed
     */
    @NotNull SyncStart trigger(@NotNull SyncSource source, @NotNull SyncRequest request) {
        var scope = new SyncScope(source.value(), request.scopeId());
        return switch (acquire(scope)) {
            case Acquired(var lock) -> start(scope, request, requireNonNull(lock.holderToken()));
            case Held(var lock) -> throw errors.fail(CONFLICT, "A sync is already running for scope %s (started at %s, lock expires at %s)."
                    .formatted(scope, shortestDecimalText(lock.acquiredAt()), shortestDecimalText(lock.expiresAt())), null, null, null);
        };
    }

    /**
     * Starts the sync as {@link #trigger} does unless another sync holds the scope's lock, which is then left to the caller.
     *
     * @return the start, or nothing when another sync holds the lock
     * @throws HttpFailure as {@link #trigger} does, except for the 409
     */
    @NotNull Optional<SyncStart> triggerUnlessRunning(@NotNull SyncSource source, @NotNull SyncRequest request) {
        var scope = new SyncScope(source.value(), request.scopeId());
        return switch (acquire(scope)) {
            case Acquired(var lock) -> Optional.of(start(scope, request, requireNonNull(lock.holderToken())));
            case Held _ -> Optional.empty();
        };
    }

    /** The scope's most recent sync outcome, if one is stored. */
    @NotNull Optional<SyncOutcome> outcomeOf(@NotNull SyncScope scope) {
        return outcomes.of(scope);
    }

    /** Whether a live lock holds the scope, i.e. a sync of it may still run. */
    boolean isLocked(@NotNull SyncScope scope) {
        return locks.isLocked(scope);
    }

    private SyncStart start(SyncScope scope, SyncRequest request, String token) {
        outcomes.write(scope, SyncStatus.RUNNING, START_REQUESTED, 0, scope.source());
        try {
            var jobName = config.getRagSyncJobName();
            return jobName.isPresent()
                    ? startJob(jobName.get(), scope, request, token)
                    : runLocally(config.getRagSyncServiceUrl().orElseThrow(), scope, request, token);
        } catch (StartFailure failure) {
            throw failed(scope, failure.getMessage(), failure.isDefinite, failure);
        } catch (RuntimeException e) {
            rethrowIfCancelled("The start of the RAG sync for scope %s".formatted(scope), e);
            throw failed(scope, unconfirmedStartMessage(scope, e), false, e);
        } catch (Error e) {
            failed(scope, unconfirmedStartMessage(scope, e), false, e);
            throw e;
        }
    }

    private static String unconfirmedStartMessage(SyncScope scope, Throwable failure) {
        return "Failed to start the RAG sync for scope %s: %s".formatted(scope, errorMessageOf(failure));
    }

    private LockState acquire(SyncScope scope) {
        if (config.getRagSyncJobName().isEmpty() && config.getRagSyncServiceUrl().isEmpty()) {
            throw errors.fail(SERVICE_UNAVAILABLE, NO_RUNTIME, null, null, null);
        }
        synchronized (acquisition) {
            return locks.acquire(scope);
        }
    }

    private SyncStart startJob(String jobName, SyncScope scope, SyncRequest request, String token) {
        var arguments = new ArrayList<String>();
        arguments.add(scope.source());
        arguments.addAll(request.cliArguments());
        arguments.addAll(List.of(LOCK_TOKEN_ARGUMENT, token));
        var body = new RunJobRequest(new Overrides(List.of(new ContainerOverride(arguments))));
        var httpRequest = HttpCalls.postJson(HttpCalls.request("%s/v2/%s:run".formatted(adminApi.url(), jobName), adminApi.timeout()), body)
                .header(AUTHORIZATION, bearerAuthorization(adminApi.accessTokens().get()))
                .build();
        var response = HttpCalls.sendReturningAnyStatus(httpRequest, ADMIN_API_CALLS);
        int status = response.statusCode();
        if (status / 100 != 2) {
            boolean isRejected = status >= 400 && status < 500;
            if (isRejected) {
                releaseCurrentHolder(scope);
            }
            var message = "Failed to start the RAG sync for scope %s: %s".formatted(scope, "%d %s".formatted(status,
                    adminApiReason(response)).strip());
            throw new StartFailure(message, isRejected);
        }
        var execution = HttpCalls.readJson(response.body(), JsonNode.class).path("name");
        var executionName = execution.isTextual() ? execution.asText() : null;
        LOG.info("Started RAG sync job execution {} for scope {}.", executionName, scope.source());
        return new JobStarted(executionName);
    }

    // The Admin API names the reason of a refusal in the message of its error object.
    private static String adminApiReason(HttpResponse<String> response) {
        var message = parsedOrNull(response.body()) instanceof JsonNode answer ? answer.path("error").path("message") : null;
        return message != null && message.isTextual() ? message.asText() : response.body();
    }

    private SyncStart runLocally(String serviceUrl, SyncScope scope, SyncRequest request, String token) {
        var payload = new LinkedHashMap<>(toData(request));
        payload.put(LOCK_TOKEN_FIELD, token);
        var httpRequest = HttpCalls.postJson(HttpCalls.request("%s/sync/%s".formatted(serviceUrl, scope.source()),
                config.ragSync().jobTaskTimeout()), payload);
        var apiKey = config.getInternalServiceApiKey();
        if (apiKey.isPresent()) {
            httpRequest.header(API_KEY_HEADER, apiKey.get());
        }
        var response = HttpCalls.sendReturningAnyStatus(httpRequest.build(), LOCAL_SERVICE);
        int status = response.statusCode();
        if (status >= 500) {
            // The service runs the sync inline, so its failure ends the run, whose lock this request still holds.
            locks.release(scope, token);
            throw new StartFailure("The local sync service failed: %s".formatted(errorDetail(response)), true);
        }
        var answer = parsedOrNull(response.body());
        var body = answer != null ? answer : JsonMappers.PLAIN.valueToTree(new ErrorBody(response.body()));
        if (status >= 400) {
            // A 409 reports the lock of another run, which must survive; any other refusal started nothing.
            if (status != CONFLICT_STATUS) {
                releaseCurrentHolder(scope);
            }
            outcomes.write(scope, SyncStatus.FAILED, "The local sync service rejected the request: %d.".formatted(status), 0,
                    scope.source());
        }
        return new ServiceAnswered(status, body);
    }

    // The service names the reason of its failure in the detail; an answer without one, e.g. a proxy's page, is shown whole.
    private static String errorDetail(HttpResponse<String> response) {
        var detail = parsedOrNull(response.body()) instanceof JsonNode answer ? answer.path(ErrorBody.DETAIL_FIELD) : null;
        if (detail != null && detail.isTextual() && !detail.asText().isEmpty()) {
            return detail.asText();
        }
        return "%d %s".formatted(response.statusCode(), response.body());
    }

    private static @Nullable JsonNode parsedOrNull(String body) {
        try {
            return HttpCalls.readJson(body, JsonNode.class);
        } catch (UncheckedIOException _) {
            return null;
        }
    }

    // The scope's lock belongs to this request, so whoever holds it now is this request.
    private void releaseCurrentHolder(SyncScope scope) {
        var holder = locks.read(scope).map(LockRecord::holderToken).filter(token -> !token.isEmpty());
        if (holder.isPresent()) {
            locks.release(scope, holder.get());
        }
    }

    private HttpFailure failed(SyncScope scope, String message, boolean isDefinite, Throwable cause) {
        if (isDefinite) {
            outcomes.write(scope, SyncStatus.FAILED, message, 0, scope.source());
            return errors.fail(SERVICE_UNAVAILABLE, message, null, null, cause);
        }
        outcomes.write(scope, SyncStatus.RUNNING, "Sync start unconfirmed: %s".formatted(message), 0, scope.source());
        errors.record("Unconfirmed RAG sync start for %s: %s".formatted(scope, message), null, null, cause);
        return new HttpFailure(BAD_GATEWAY, UNCONFIRMED_START.formatted(message), cause);
    }
}
