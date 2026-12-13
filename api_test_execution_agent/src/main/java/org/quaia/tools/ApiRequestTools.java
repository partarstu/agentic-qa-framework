// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.model.output.structured.Description;
import io.restassured.response.Response;
import io.restassured.response.ResponseBody;
import io.restassured.specification.RequestSpecification;
import org.quaia.ApiAgentRequestScope;
import org.quaia.ApiTestAgentConfig.AuthType;
import org.quaia.context.ApiContext;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.security.SecretRegistry;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.quaia.ApiTestAgentConfig;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static io.restassured.config.HttpClientConfig.httpClientConfig;
import static java.util.Objects.requireNonNullElse;
import static java.util.Optional.ofNullable;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.tools.OutboundRequestGuard.isAbsoluteHttpUrl;

import org.quaia.core.tools.AbstractTools;

@ApiAgentRequestScope
public class ApiRequestTools extends AbstractTools {
    private static final Logger LOG = LoggerFactory.getLogger(ApiRequestTools.class);
    public static final String LAST_REQUEST_METHOD = "_last_request_method";
    public static final String LAST_REQUEST_URL = "_last_request_path";
    private final ApiContext apiContext;
    private final TestExecutionContext testExecutionContext;
    private final ApiTestAgentConfig config;
    private final OutboundRequestGuard outboundRequestGuard;
    private static final Pattern VARIABLE_PATTERN = Pattern.compile("\\$\\{([^}]+)}");
    private static final String CONTENT_TYPE_HEADER = "Content-Type";
    private static final String TARGET_URL_DESCRIPTION = "The target URL: an absolute URL, or a path starting with '/' when the test " +
            "case names no host, which is resolved against the configured base URI";

    /**
     * One header of an outgoing request. A list of these records, rather than a map, is what the model is given as a tool
     * parameter, because a map is published to it as an object without properties, which it can only fill as {@code {}}.
     */
    @Description("A single HTTP request header.")
    public record HttpHeader(
            @Description("The header name, e.g. Authorization.") String name,
            @Description("The header value, exactly as it must be sent. Secret placeholders like {{secret:apiToken}} are passed unchanged.")
            String value) {

        public HttpHeader {
            if (isBlank(name)) {
                throw new IllegalArgumentException("Header name cannot be null or empty");
            }
            value = requireNonNullElse(value, "");
        }
    }

    public ApiRequestTools(ApiContext apiContext, TestExecutionContext testExecutionContext, ApiTestAgentConfig config) {
        this.apiContext = apiContext;
        this.testExecutionContext = testExecutionContext;
        this.config = config;
        this.outboundRequestGuard = OutboundRequestGuard.from(config);
    }

    @Tool("Sends an HTTP request.")
    public String sendRequest(
            @P("HTTP method (GET, POST, PUT, DELETE, etc.)") String method,
            @P(TARGET_URL_DESCRIPTION) String url,
            @P(value = "Optional request headers", required = false) List<HttpHeader> headers,
            @P(value = "Request body", required = false) String body,
            @P(value = "Authentication type. If not specified, the configured default will be used.", required = false) AuthType authType) {
        requireNonBlank(method, "Method cannot be null or empty");
        requireNonBlank(url, "URL cannot be null or empty");

        AuthType effectiveAuthType = authType != null ? authType : config.getDefaultAuthType();

        try {
            String resolvedUrl = resolveVariables(url);
            // The HTTP request is the boundary that consumes a secret, so the placeholders are resolved here and
            // nowhere else: the URL kept in the context and written to the log keeps carrying the placeholder.
            String targetUrl = resolveSecrets(resolvedUrl);
            String resolvedBody = resolveVariables(body);
            RequestSpecification request = newRequest();
            if (apiContext.isRelaxedHttpsValidation()) {
                request.relaxedHTTPSValidation();
            }

            apiContext.getBaseUri().ifPresent(request::baseUri);
            if (apiContext.getProxyHost().isPresent()) {
                request.proxy(apiContext.getProxyHost().get(), apiContext.getProxyPort().orElse(8080));
            }

            Map<String, String> requestHeaders = toHeaderMap(headers);

            if (requestHeaders.keySet().stream().noneMatch(CONTENT_TYPE_HEADER::equalsIgnoreCase)) {
                requestHeaders.put(CONTENT_TYPE_HEADER, config.getDefaultContentType());
            }

            addHeaders(request, requestHeaders);

            if (resolvedBody != null && !resolvedBody.isEmpty()) {
                request.body(resolveSecrets(resolvedBody));
            }

            applyAuth(request, effectiveAuthType);

            outboundRequestGuard.assertHostAllowed(toAbsoluteUrl(targetUrl));
            LOG.info("Sending {} request to {} with auth type {}", method, resolvedUrl, effectiveAuthType);
            Response response = request.request(method, targetUrl);
            apiContext.setLastResponse(response);
            testExecutionContext.addSharedData(LAST_REQUEST_METHOD, method);
            testExecutionContext.addSharedData(LAST_REQUEST_URL, resolvedUrl);
            return "Request sent. Status: %s. Response body: '%s'".formatted(response.getStatusCode(),
                    ofNullable(response.getBody()).map(ResponseBody::asPrettyString).orElse(""));
        } catch (Exception e) {
            throw rethrowAsToolException(e, "sending request to " + url);
        }
    }

    private RequestSpecification newRequest() {
        var httpClientConfig = httpClientConfig().httpClientFactory(outboundRequestGuard::newRedirectGuardedHttpClient);
        return given().config(config().httpClient(httpClientConfig)).filter(apiContext.getCookieFilter());
    }

    @Tool("Retrieves the last API response information including status code, body, and headers. Use this tool when the test step requires access to the previous API response data.")
    public String getLastApiResponse() {
        var responseOpt = apiContext.getLastResponse();
        if (responseOpt.isEmpty()) {
            return "No API response available. No request has been made yet.";
        }

        var response = responseOpt.get();
        var statusCode = String.valueOf(response.getStatusCode());
        var body = response.getBody() != null ? response.getBody().asString() : "";
        var headersBuilder = new StringBuilder();
        response.getHeaders().forEach(h -> headersBuilder.append(h.getName()).append(": ").append(h.getValue()).append("\n"));

        return """
                Last API Response:
                - Status Code: %s
                - Response Body: %s
                - Response Headers: %s"""
                .formatted(statusCode, body, headersBuilder.toString().trim());
    }

    @Tool("Uploads a file using multipart/form-data.")

    public String uploadFile(
            @P(TARGET_URL_DESCRIPTION) String url,
            @P("Absolute path to the file to upload") String filePath,
            @P("Multipart name for the file") String multipartName,
            @P(value = "Optional request headers", required = false) List<HttpHeader> headers,
            @P(value = "Authentication type. If not specified, the configured default will be used.", required = false) AuthType authType) {
        requireNonBlank(url, "URL cannot be null or empty");
        requireNonBlank(filePath, "File path cannot be null or empty");
        requireNonBlank(multipartName, "Multipart name cannot be null or empty");

        AuthType effectiveAuthType = authType != null ? authType : config.getDefaultAuthType();

        try {
            String resolvedUrl = resolveVariables(url);
            String targetUrl = resolveSecrets(resolvedUrl);
            String resolvedFilePath = resolveVariables(filePath);
            File file = new File(resolvedFilePath);

            if (!file.exists()) {
                throw retryable("File not found at " + resolvedFilePath);
            }

            outboundRequestGuard.assertHostAllowed(toAbsoluteUrl(targetUrl));
            outboundRequestGuard.assertPathAllowed(resolvedFilePath);

            RequestSpecification request = newRequest().multiPart(multipartName, file);

            if (apiContext.isRelaxedHttpsValidation()) {
                request.relaxedHTTPSValidation();
            }

            apiContext.getBaseUri().ifPresent(request::baseUri);

            addHeaders(request, toHeaderMap(headers));

            applyAuth(request, effectiveAuthType);

            LOG.info("Uploading file {} to {} with auth type {}", resolvedFilePath, resolvedUrl, effectiveAuthType);
            Response response = request.post(targetUrl);
            apiContext.setLastResponse(response);

            return "File uploaded. Status: " + response.getStatusCode();
        } catch (Exception e) {
            throw rethrowAsToolException(e, "uploading file to " + url);
        }
    }

    private void applyAuth(RequestSpecification request, AuthType authType) {
        switch (authType) {
            case BASIC -> addBasicAuth(request);
            case BEARER -> addBearerToken(request);
            case API_TOKEN -> addApiTokenToHeader(request);
            case NONE -> {
            }
            default -> throw new IllegalArgumentException("Unsupported authentication type: " + authType);
        }
    }

    private void addApiTokenToHeader(RequestSpecification request) {
        var key = config.getApiKeyName();
        var value = config.getApiKeyValue();
        if (key.isEmpty() || value.isEmpty()) {
            throw retryable("API Key name or value environment variables not set or empty");
        }
        request.header(key.get(), value.get());
    }

    private void addBearerToken(RequestSpecification request) {
        var token = config.getBearerToken().orElseThrow(() ->
                retryable("Bearer token environment variable not set or empty"));
        request.auth().oauth2(token);
    }

    private void addBasicAuth(RequestSpecification request) {
        var username = config.getBasicAuthUsername();
        var password = config.getBasicAuthPassword();
        if (username.isEmpty() || password.isEmpty()) {
            throw retryable("Username or password environment variables not set or empty for BASIC auth");
        }
        request.auth().preemptive().basic(username.get(), password.get());
    }

    /**
     * Resolves a relative URL against the configured base URI, mirroring how REST Assured builds the request target,
     * so that the outbound guard checks the host the request will actually reach; a relative URL has no host of its
     * own and would otherwise always be blocked.
     */
    private String toAbsoluteUrl(String url) {
        if (isAbsoluteHttpUrl(url)) {
            return url;
        }
        return apiContext.getBaseUri().map(base -> base + url).orElse(url);
    }

    // A header repeated by the model keeps its last value, as a header set twice on the request would.
    private static Map<String, String> toHeaderMap(@Nullable List<HttpHeader> headers) {
        var headerMap = new LinkedHashMap<String, String>();
        if (headers != null) {
            headers.forEach(header -> headerMap.put(header.name(), header.value()));
        }
        return headerMap;
    }

    private void addHeaders(RequestSpecification request, Map<String, String> headers) {
        headers.forEach((name, value) -> request.header(resolveSecrets(resolveVariables(name)), resolveSecrets(resolveVariables(value))));
    }

    /**
     * Resolves the {@code {{secret:<key>}}} placeholders of the test context, applied only to the strings of the outgoing request
     * and never to anything logged, stored or returned to the model.
     */
    private static String resolveSecrets(String input) {
        return SecretRegistry.global().resolve(input);
    }

    private String resolveVariables(String input) {
        if (input == null) {
            return null;
        }
        Matcher matcher = VARIABLE_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String varName = matcher.group(1);
            Object value = null;
            if (testExecutionContext != null) {
                value = testExecutionContext.getSharedData().get(varName);
            }
            if (value != null) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(value.toString()));
            } else {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}