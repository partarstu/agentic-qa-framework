// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.javalin.http.ContentType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.error.RetryPolicy.Outcome;
import org.quaia.core.error.RetryPolicy.Outcome.Done;
import org.quaia.core.error.RetryPolicy.Outcome.Retryable;
import org.quaia.core.utils.JsonMappers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse.BodySubscribers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static io.javalin.http.Header.AUTHORIZATION;
import static io.javalin.http.Header.CONTENT_TYPE;
import static io.javalin.http.Header.LOCATION;
import static io.javalin.http.Header.RETRY_AFTER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.util.stream.Collectors.joining;
import static org.quaia.core.model.OpenAiCompatibleHttpClients.httpVersionFor;
import static org.quaia.core.utils.CommonUtils.errorMessageOf;

/**
 * Sends the outbound HTTP calls of the agents to the external services through one shared, thread-safe client, repeating a call as
 * the {@link HttpCallPolicy} of its service says.
 */
public final class HttpCalls {
    private static final Logger LOG = LoggerFactory.getLogger(HttpCalls.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    /** The text before the token in an {@code Authorization} header of the bearer scheme. */
    public static final String BEARER_SCHEME = "Bearer ";
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final Set<Integer> MOVED_OR_FOUND = Set.of(301, 302);
    private static final int SEE_OTHER = 303;
    private static final String HEAD = "HEAD";
    private static final String POST = "POST";
    private static final int MILLIS_DIGITS = 3;
    private static final int MAX_RETRY_AFTER_LENGTH = 32;
    private static final int MAX_REDIRECTS = 20;
    private static final int READ_CHUNK_BYTES = 64 * 1024;
    private static final String PARTIAL_SUFFIX = ".part";
    private static final int HTTP_DEFAULT_PORT = 80;
    private static final int HTTPS_DEFAULT_PORT = 443;
    private static final String UNRESERVED_SYMBOLS = "-._~";
    private static final String SUB_DELIMITERS = "!$&'()*+,;=";
    private static final Pattern DOTS_ONLY = Pattern.compile("\\.+");

    private HttpCalls() {
    }

    /** Starts a request to the URL, sent over HTTP/1.1 to a cleartext endpoint, which some services cannot upgrade to HTTP/2. */
    public static @NotNull HttpRequest.Builder request(@NotNull String url, @NotNull Duration timeout) {
        return HttpRequest.newBuilder(URI.create(url)).version(httpVersionFor(url)).timeout(timeout);
    }

    /** Makes the request a POST of the body as JSON. */
    public static @NotNull HttpRequest.Builder postJson(@NotNull HttpRequest.Builder request, @NotNull Object body) {
        return request.header(CONTENT_TYPE, ContentType.JSON).POST(jsonBody(body));
    }

    /** Makes the request a PUT of the body as JSON. */
    public static @NotNull HttpRequest.Builder putJson(@NotNull HttpRequest.Builder request, @NotNull Object body) {
        return request.header(CONTENT_TYPE, ContentType.JSON).PUT(jsonBody(body));
    }

    private static HttpRequest.BodyPublisher jsonBody(Object body) {
        try {
            return BodyPublishers.ofString(JsonMappers.PLAIN.writeValueAsString(body), UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Could not write the request body of type %s as JSON".formatted(body.getClass()), e);
        }
    }

    /** The value of an {@code Authorization} header that sends the user name and secret with the basic scheme. */
    public static @NotNull String basicAuthorization(@NotNull String username, @NotNull String secret) {
        return "Basic %s".formatted(Base64.getEncoder().encodeToString("%s:%s".formatted(username, secret).getBytes(UTF_8)));
    }

    /** The value of an {@code Authorization} header that sends the token with the bearer scheme. */
    public static @NotNull String bearerAuthorization(@NotNull String token) {
        return "%s%s".formatted(BEARER_SCHEME, token);
    }

    /**
     * Reads the JSON text into the type.
     *
     * @throws UncheckedIOException if the text is no JSON of that type
     */
    public static <T> @NotNull T readJson(@NotNull String json, @NotNull Class<T> type) {
        try {
            return JsonMappers.PLAIN.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Checks that a value from outside the process, e.g. a key the model chose, is a single URL path segment, so that it cannot change
     * which resource a request reaches.
     *
     * @throws IllegalArgumentException if the value holds anything but letters, digits, {@code -}, {@code _}, {@code .} and {@code ~},
     *                                  or only dots
     */
    public static @NotNull String pathSegment(@NotNull String value) {
        return pathSegment(value, "");
    }

    /**
     * Checks the value as {@link #pathSegment(String)} does, also allowing the given sub-delimiters of a path segment, e.g. the
     * {@code !} that Microsoft Graph's drive ids contain.
     *
     * @throws IllegalArgumentException if the value holds anything but those characters, letters, digits, {@code -}, {@code _},
     *                                  {@code .} and {@code ~}, or only dots
     */
    public static @NotNull String pathSegment(@NotNull String value, @NotNull String allowedSubDelimiters) {
        boolean isSegment = !value.isEmpty()
                && value.chars().allMatch(character -> isUnreserved(character) || isAllowedSubDelimiter(character, allowedSubDelimiters));
        if (!isSegment || DOTS_ONLY.matcher(value).matches()) {
            throw new IllegalArgumentException("'%s' is not a valid URL path segment".formatted(value));
        }
        return value;
    }

    private static boolean isUnreserved(int character) {
        return (character >= 'A' && character <= 'Z') || (character >= 'a' && character <= 'z') || (character >= '0' && character <= '9')
                || UNRESERVED_SYMBOLS.indexOf(character) >= 0;
    }

    private static boolean isAllowedSubDelimiter(int character, String allowedSubDelimiters) {
        return SUB_DELIMITERS.indexOf(character) >= 0 && allowedSubDelimiters.indexOf(character) >= 0;
    }

    /** The fields as {@code application/x-www-form-urlencoded} text, which is also the form of a URL query, in their order. */
    public static @NotNull String formEncoded(@NotNull List<Map.Entry<String, String>> fields) {
        return fields.stream()
                .map(field -> "%s=%s".formatted(URLEncoder.encode(field.getKey(), UTF_8), URLEncoder.encode(field.getValue(), UTF_8)))
                .collect(joining("&"));
    }

    /**
     * Whether the URL has the scheme, host and port of the base URL, a scheme's default port counting as that port, so that credentials
     * meant for the base URL's service can be sent to it; a URL without a host never has.
     */
    public static boolean isSameOrigin(@NotNull URI url, @NotNull URI baseUrl) {
        return url.getHost() != null && baseUrl.getHost() != null
                && Objects.equals(lowerCase(url.getScheme()), lowerCase(baseUrl.getScheme()))
                && url.getHost().equalsIgnoreCase(baseUrl.getHost())
                && effectivePort(url) == effectivePort(baseUrl);
    }

    private static @Nullable String lowerCase(@Nullable String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static int effectivePort(URI url) {
        if (url.getPort() >= 0) {
            return url.getPort();
        }
        return switch (lowerCase(url.getScheme())) {
            case "http" -> HTTP_DEFAULT_PORT;
            case "https" -> HTTPS_DEFAULT_PORT;
            case null, default -> url.getPort();
        };
    }

    /**
     * Sends the request and returns the successful response, repeating it after a timeout, a failed connection or a retryable status
     * as long as the policy allows, and following the service's redirects as {@link #download} does when the policy says so.
     *
     * @throws HttpCallException if the last attempt failed, the service answered with another unsuccessful status (a redirect the
     *                           policy does not follow included), or the call was interrupted
     */
    public static @NotNull HttpResponse<String> send(@NotNull HttpRequest request, @NotNull HttpCallPolicy policy) {
        var bodyHandler = BodyHandlers.ofString(UTF_8);
        return policy.followsRedirects()
                ? followingRedirects(request, policy, bodyHandler, null)
                : exchange(request, policy, bodyHandler, null, false);
    }

    /**
     * Sends the request as {@link #send(HttpRequest, HttpCallPolicy)} does, but returns the last answer whatever its status, with its
     * body, so that the caller can read why the service refused the request; a redirect is returned, not followed.
     *
     * @throws HttpCallException if no answer arrived or the call was interrupted
     */
    public static @NotNull HttpResponse<String> sendReturningAnyStatus(@NotNull HttpRequest request, @NotNull HttpCallPolicy policy) {
        return exchange(request, policy, BodyHandlers.ofString(UTF_8), null, true);
    }

    /**
     * Sends the request as {@link #send(HttpRequest, HttpCallPolicy)} does, without following a redirect, and returns the successful
     * response with its body as bytes, for a service that answers with a file.
     *
     * @throws HttpCallException as {@link #send(HttpRequest, HttpCallPolicy)}
     */
    public static @NotNull HttpResponse<byte[]> sendForBytes(@NotNull HttpRequest request, @NotNull HttpCallPolicy policy) {
        return exchange(request, policy, BodyHandlers.ofByteArray(), null, false);
    }

    /**
     * Downloads at most the given number of bytes with a GET of the URL, following its redirects. The timeout bounds the wait for each
     * answer and for each part of the body, never the whole transfer, so a large but steady download is read whole and one that stops
     * fails. A redirect to another origin than the URL's is sent without the {@code Authorization} header, so that credentials never
     * leave the origin they were meant for.
     *
     * @throws HttpCallException as {@link #send(HttpRequest, HttpCallPolicy)}, and if the service redirects more than
     *                           {@value #MAX_REDIRECTS} times or to an invalid location, or the body stops arriving
     */
    public static byte @NotNull [] download(@NotNull String url, @NotNull Map<String, String> headers, @NotNull Duration timeout,
                                            int maxBytes, @NotNull HttpCallPolicy policy) {
        var content = new ByteArrayOutputStream();
        copyAtMost(downloadResponse(url, headers, timeout, policy), content, maxBytes, timeout, policy);
        return content.toByteArray();
    }

    /**
     * Downloads the body of a GET of the URL into the file as {@link #download} reads it, refusing a body of more than the given number
     * of bytes. The body goes to a temporary file beside the target, which replaces the target only once the whole body arrived, so that
     * a failed download leaves no partial file.
     *
     * @throws HttpCallException as {@link #download}, and if the body is larger than the limit or the file cannot be written
     */
    public static void downloadToFile(@NotNull String url, @NotNull Map<String, String> headers, @NotNull Duration timeout,
                                      long maxBytes, @NotNull Path target, @NotNull HttpCallPolicy policy) {
        Path partial = null;
        try {
            partial = Files.createTempFile(target.toAbsolutePath().getParent(), "%s.".formatted(target.getFileName()), PARTIAL_SUFFIX);
            var response = downloadResponse(url, headers, timeout, policy);
            try (var file = Files.newOutputStream(partial)) {
                if (copyAtMost(response, file, maxBytes + 1, timeout, policy) > maxBytes) {
                    throw new HttpCallException("%s sent more than %d bytes for %s".formatted(policy.serviceName(), maxBytes,
                            target.getFileName()), response.statusCode());
                }
            }
            Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } catch (IOException e) {
            throw new HttpCallException("The download from %s could not be written to %s: %s".formatted(policy.serviceName(), target,
                    errorMessageOf(e)), e);
        } finally {
            deletePartial(partial);
        }
    }

    private static HttpResponse<InputStream> downloadResponse(String url, Map<String, String> headers, Duration timeout,
                                                              HttpCallPolicy policy) {
        var request = HttpRequest.newBuilder(URI.create(url)).version(httpVersionFor(url));
        headers.forEach(request::header);
        return followingRedirects(request.GET().build(), policy, BodyHandlers.ofInputStream(), timeout);
    }

    private static void deletePartial(@Nullable Path partial) {
        if (partial == null) {
            return;
        }
        try {
            Files.deleteIfExists(partial);
        } catch (IOException e) {
            LOG.warn("Could not delete the partial download {}", partial, e);
        }
    }

    private static <T> HttpResponse<T> followingRedirects(HttpRequest request, HttpCallPolicy policy, BodyHandler<T> bodyHandler,
                                                          @Nullable Duration answerTimeout) {
        var current = request;
        for (int redirects = 0; ; redirects++) {
            var response = exchange(current, policy, bodyHandler, answerTimeout, false);
            if (!isRedirect(response)) {
                return response;
            }
            if (redirects == MAX_REDIRECTS) {
                throw new HttpCallException("%s redirected the request more than %d times".formatted(policy.serviceName(), MAX_REDIRECTS),
                        response.statusCode());
            }
            current = redirection(current, request.uri(), response, policy);
        }
    }

    private static HttpRequest redirection(HttpRequest current, URI origin, HttpResponse<?> redirect, HttpCallPolicy policy) {
        var invalidLocation = "%s redirected the request to an invalid location".formatted(policy.serviceName());
        try {
            var target = current.uri().resolve(redirect.headers().firstValue(LOCATION).orElseThrow());
            if (target.getHost() == null) {
                throw new HttpCallException(invalidLocation, redirect.statusCode());
            }
            boolean keepsCredentials = isSameOrigin(target, origin);
            boolean becomesGet = becomesGet(current.method(), redirect.statusCode());
            var next = HttpRequest.newBuilder(current, (name, _) -> (keepsCredentials || !name.equalsIgnoreCase(AUTHORIZATION))
                            && !(becomesGet && name.equalsIgnoreCase(CONTENT_TYPE)))
                    .uri(target)
                    .version(httpVersionFor(target.toString()));
            return (becomesGet ? next.GET() : next).build();
        } catch (IllegalArgumentException e) {
            throw new HttpCallException(invalidLocation, e);
        }
    }

    // As browsers and HTTP clients do: a 303 turns every method but HEAD into a GET, a 301 or 302 turns a POST into one, without its body.
    private static boolean becomesGet(String method, int status) {
        return (status == SEE_OTHER && !method.equals(HEAD)) || (MOVED_OR_FOUND.contains(status) && method.equals(POST));
    }

    private static boolean isRedirect(HttpResponse<?> response) {
        return REDIRECT_STATUSES.contains(response.statusCode()) && response.headers().firstValue(LOCATION).isPresent();
    }

    private static long copyAtMost(HttpResponse<InputStream> response, OutputStream target, long maxBytes, Duration readTimeout,
                                   HttpCallPolicy policy) {
        var buffer = new byte[READ_CHUNK_BYTES];
        long copied = 0;
        try (var reader = Executors.newVirtualThreadPerTaskExecutor(); var body = response.body()) {
            while (copied < maxBytes) {
                int wanted = (int) Math.min(buffer.length, maxBytes - copied);
                int count = await(reader.submit(() -> body.read(buffer, 0, wanted)), readTimeout, "sent no data", policy);
                if (count < 0) {
                    break;
                }
                target.write(buffer, 0, count);
                copied += count;
            }
        } catch (IOException e) {
            throw new HttpCallException("The body sent by %s could not be read: %s".formatted(policy.serviceName(), errorMessageOf(e)), e);
        } catch (InterruptedException e) {
            throw interrupted(policy, e);
        }
        return copied;
    }

    // Cancelling interrupts the waiting work (a body read, an exchange of the client), so that nothing outlives the wait.
    private static <T> T await(Future<T> work, Duration timeout, String stalledMessage, HttpCallPolicy policy)
            throws IOException, InterruptedException {
        try {
            return work.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            work.cancel(true);
            var stalled = new HttpTimeoutException("%s %s for %s".formatted(policy.serviceName(), stalledMessage, timeout));
            stalled.initCause(e);
            throw stalled;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw e.getCause() instanceof IOException failure ? failure : new IOException(e.getCause());
        } catch (InterruptedException e) {
            work.cancel(true);
            throw e;
        }
    }

    private static <T> HttpResponse<T> exchange(HttpRequest request, HttpCallPolicy policy, BodyHandler<T> bodyHandler,
                                                @Nullable Duration answerTimeout, boolean returnsAnyStatus) {
        var failedAnswer = new AtomicReference<String>();
        BodyHandler<T> answerBody = returnsAnyStatus ? bodyHandler : responseInfo -> isSuccessful(responseInfo.statusCode())
                ? bodyHandler.apply(responseInfo)
                : BodySubscribers.mapping(BodySubscribers.ofString(UTF_8), text -> {
                    failedAnswer.set(text);
                    return null;
                });
        var exchange = new Exchange<>(request, policy, answerBody, answerTimeout, answerTimeout != null || policy.followsRedirects(),
                returnsAnyStatus, failedAnswer);
        try {
            return policy.retryPolicy().run(LOG, exchange::attempt);
        } catch (InterruptedException e) {
            throw interrupted(policy, e);
        }
    }

    /** One call of the policy's service, repeated as its policy says. */
    // The text of an unsuccessful answer goes to failedAnswer instead of the response, whose body has the type of a successful one.
    private record Exchange<T>(HttpRequest request, HttpCallPolicy policy, BodyHandler<T> answerBody, @Nullable Duration answerTimeout,
                               boolean followsRedirects, boolean returnsAnyStatus, AtomicReference<String> failedAnswer) {

        Outcome<HttpResponse<T>> attempt() throws InterruptedException {
            HttpResponse<T> response;
            try {
                response = answerTimeout == null
                        ? HTTP_CLIENT.send(request, answerBody)
                        : await(HTTP_CLIENT.sendAsync(request, answerBody), answerTimeout, "did not answer", policy);
            } catch (IOException e) {
                if (!isRetryableTransportFailure(e, policy)) {
                    throw unreachable(policy, e);
                }
                return new Retryable<>("%s request failed: %s".formatted(policy.serviceName(), errorMessageOf(e)), () -> {
                    throw unreachable(policy, e);
                });
            }
            int status = response.statusCode();
            if (isSuccessful(status) || (followsRedirects && isRedirect(response))) {
                return new Done<>(response);
            }
            if (!policy.retryableStatusCodes().contains(status)) {
                return new Done<>(refused(response));
            }
            return new Retryable<>("%s answered with HTTP %d".formatted(policy.serviceName(), status),
                    retryAfterMillis(response, policy).orElse(null), () -> refused(response));
        }

        private HttpResponse<T> refused(HttpResponse<T> response) {
            if (returnsAnyStatus) {
                return response;
            }
            throw new HttpCallException("%s answered with status %d".formatted(policy.serviceName(), response.statusCode()),
                    response.statusCode(), failedAnswer.get());
        }
    }

    private static boolean isRetryableTransportFailure(IOException failure, HttpCallPolicy policy) {
        return policy.retriesUnansweredCalls()
                && (failure instanceof HttpTimeoutException || failure instanceof ConnectException || policy.retriesEveryTransportFailure());
    }

    private static boolean isSuccessful(int status) {
        return status / 100 == 2;
    }

    private static Optional<Long> retryAfterMillis(HttpResponse<?> response, HttpCallPolicy policy) {
        if (!policy.honoursRetryAfter()) {
            return Optional.empty();
        }
        return response.headers()
                .firstValue(RETRY_AFTER)
                .flatMap(HttpCalls::parseSeconds)
                .map(seconds -> cappedMillis(seconds, policy.retryPolicy().maxDelayMillis()));
    }

    // Bounded before it is scaled, because scaling a value with an extreme exponent overflows or takes very long.
    private static long cappedMillis(BigDecimal seconds, long maxMillis) {
        if (seconds.compareTo(BigDecimal.valueOf(maxMillis, MILLIS_DIGITS)) >= 0) {
            return maxMillis;
        }
        if (seconds.precision() - seconds.scale() <= -MILLIS_DIGITS) {
            return seconds.signum() == 0 ? 0 : 1;
        }
        return seconds.movePointRight(MILLIS_DIGITS).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    // The HTTP-date form of the header is not used by the services the agents call, so only delta seconds, also fractional, are read.
    private static Optional<BigDecimal> parseSeconds(String value) {
        var trimmed = value.trim();
        if (trimmed.length() > MAX_RETRY_AFTER_LENGTH) {
            return Optional.empty();
        }
        try {
            var seconds = new BigDecimal(trimmed);
            return seconds.signum() >= 0 ? Optional.of(seconds) : Optional.empty();
        } catch (NumberFormatException _) {
            return Optional.empty();
        }
    }

    private static HttpCallException unreachable(HttpCallPolicy policy, IOException cause) {
        return new HttpCallException("%s could not be reached: %s".formatted(policy.serviceName(), errorMessageOf(cause)), cause);
    }

    private static HttpCallException interrupted(HttpCallPolicy policy, InterruptedException cause) {
        Thread.currentThread().interrupt();
        return new HttpCallException("The call to %s was interrupted".formatted(policy.serviceName()), cause);
    }

    /** An outbound HTTP call that failed: the service answered with an unsuccessful status, could not be reached or was interrupted. */
    public static class HttpCallException extends RuntimeException {
        static final int MAX_ANSWER_LENGTH = 1_000;
        private final @Nullable Integer statusCode;
        private final @Nullable String answer;

        HttpCallException(@NotNull String message, int statusCode) {
            this(message, statusCode, null);
        }

        HttpCallException(@NotNull String message, int statusCode, @Nullable String answer) {
            super(message);
            this.statusCode = statusCode;
            this.answer = answer == null || answer.length() <= MAX_ANSWER_LENGTH ? answer : answer.substring(0, MAX_ANSWER_LENGTH);
        }

        HttpCallException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
            this.statusCode = null;
            this.answer = null;
        }

        /** The status the service answered with; empty when no answer arrived. */
        public @NotNull OptionalInt statusCode() {
            return statusCode == null ? OptionalInt.empty() : OptionalInt.of(statusCode);
        }

        /** The text the service answered the failed call with, cut to {@value #MAX_ANSWER_LENGTH} characters; empty without one. */
        public @NotNull Optional<String> answer() {
            return Optional.ofNullable(answer).filter(text -> !text.isBlank());
        }
    }

    /**
     * How {@link HttpCalls} treats the calls to one external service: its name in log lines and errors, how often and how long apart a
     * call is repeated after a timeout, a failed connection or one of the retryable statuses, and whether the service's
     * {@code Retry-After} header replaces the policy's delay.
     *
     * @param retriesEveryTransportFailure whether a call is also repeated after any other transport failure, e.g. a reset connection,
     *                                     which only an idempotent service may allow
     * @param followsRedirects             whether a call follows the service's redirects as a download does
     * @param retriesUnansweredCalls       whether a call is repeated after a transport failure at all; false for a service that may have
     *                                     taken a call it did not answer, which must not be sent twice
     */
    public record HttpCallPolicy(@NotNull String serviceName, @NotNull RetryPolicy retryPolicy, @NotNull Set<Integer> retryableStatusCodes,
                                 boolean honoursRetryAfter, boolean retriesEveryTransportFailure, boolean followsRedirects,
                                 boolean retriesUnansweredCalls) {
        private static final RetryPolicy NO_RETRIES = new RetryPolicy(0, 0, 0);

        public HttpCallPolicy {
            retryableStatusCodes = Set.copyOf(retryableStatusCodes);
        }

        /** A policy that repeats a call after a timeout or a failed connection, and after any transport failure when it says so. */
        public HttpCallPolicy(@NotNull String serviceName, @NotNull RetryPolicy retryPolicy, @NotNull Set<Integer> retryableStatusCodes,
                              boolean honoursRetryAfter, boolean retriesEveryTransportFailure, boolean followsRedirects) {
            this(serviceName, retryPolicy, retryableStatusCodes, honoursRetryAfter, retriesEveryTransportFailure, followsRedirects, true);
        }

        /** A policy that fails on a redirect instead of following it. */
        public HttpCallPolicy(@NotNull String serviceName, @NotNull RetryPolicy retryPolicy, @NotNull Set<Integer> retryableStatusCodes,
                              boolean honoursRetryAfter, boolean retriesEveryTransportFailure) {
            this(serviceName, retryPolicy, retryableStatusCodes, honoursRetryAfter, retriesEveryTransportFailure, false);
        }

        /** A policy that repeats a call after a transport failure only when it timed out or could not connect. */
        public HttpCallPolicy(@NotNull String serviceName, @NotNull RetryPolicy retryPolicy, @NotNull Set<Integer> retryableStatusCodes,
                              boolean honoursRetryAfter) {
            this(serviceName, retryPolicy, retryableStatusCodes, honoursRetryAfter, false);
        }

        /** This policy, following the service's redirects. */
        public @NotNull HttpCallPolicy followingRedirects() {
            return new HttpCallPolicy(serviceName, retryPolicy, retryableStatusCodes, honoursRetryAfter, retriesEveryTransportFailure,
                    true, retriesUnansweredCalls);
        }

        /**
         * A policy that repeats a call only after one of the statuses, after the service's {@code Retry-After}, and never after a call
         * that got no answer, which the service may have taken.
         */
        public static @NotNull HttpCallPolicy onlyAfterStatuses(@NotNull String serviceName, @NotNull RetryPolicy retryPolicy,
                                                                @NotNull Set<Integer> retryableStatusCodes) {
            return new HttpCallPolicy(serviceName, retryPolicy, retryableStatusCodes, true, false, false, false);
        }

        /** A policy that sends every call once. */
        public static @NotNull HttpCallPolicy noRetries(@NotNull String serviceName) {
            return new HttpCallPolicy(serviceName, NO_RETRIES, Set.of(), false);
        }
    }
}
