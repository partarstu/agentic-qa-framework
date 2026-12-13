// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import io.restassured.module.jsv.JsonSchemaValidator;
import io.restassured.response.Response;
import org.quaia.ApiAgentRequestScope;
import org.quaia.ApiTestAgentConfig;
import org.quaia.context.ApiContext;
import org.quaia.core.exceptions.ToolExecutionException;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.ValidationReport;
import io.swagger.v3.parser.core.models.ParseOptions;
import org.quaia.core.model.TestExecutionContext;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.quaia.core.exceptions.ToolExecutionException.ErrorCategory.TRANSIENT_TOOL_ERROR;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.isBlank;
import static org.quaia.tools.OutboundRequestGuard.isAbsoluteHttpUrl;

import org.quaia.core.tools.AbstractTools;

@ApiAgentRequestScope
public class ApiAssertionTools extends AbstractTools {
    private static final String SCHEMA_FOLDER_NAME = "schema folder";
    private static final String ANY_HOST = "*";

    private final ApiContext apiContext;
    private final TestExecutionContext testExecutionContext;
    private final Path schemaFolder;
    private final OutboundRequestGuard outboundRequestGuard;

    public ApiAssertionTools(ApiContext apiContext, TestExecutionContext testExecutionContext, ApiTestAgentConfig config) {
        this.apiContext = apiContext;
        this.testExecutionContext = testExecutionContext;
        this.schemaFolder = Path.of(config.getApiSchemaFolder()).toAbsolutePath().normalize();
        this.outboundRequestGuard = OutboundRequestGuard.from(config);
    }

    @Tool("Validates the last response body against a JSON Schema file.")
    public String validateSchema(@P("Path to the JSON schema file, relative to the configured schema folder") String schemaPath) {
        requireNonBlank(schemaPath, "Schema path cannot be null or empty");
        var schemaFile = resolveWithinFolder(schemaFolder, schemaPath, SCHEMA_FOLDER_NAME);

        Optional<Response> responseOpt = apiContext.getLastResponse();
        if (responseOpt.isEmpty()) {
            throw retryable("No response available.");
        }

        try {
            responseOpt.get().then().body(JsonSchemaValidator.matchesJsonSchema(schemaFile.toFile()));
            return "Schema validation passed.";
        } catch (AssertionError e) {
            return "Schema validation failed: " + e.getMessage();
        } catch (Exception e) {
            throw rethrowAsToolException(e, "validating schema against " + schemaPath);
        }
    }

    @Tool("Validates the last response against an OpenAPI specification file.")
    public String validateOpenApi(
            @P("URL of the OpenAPI spec, or path to the spec file relative to the configured schema folder") String specPath,
            @P("HTTP method of the request") String method,
            @P("Request path") String path) {
        requireNonBlank(specPath, "OpenAPI spec path cannot be null or empty");
        requireNonBlank(method, "Method cannot be null or empty");
        requireNonBlank(path, "Path cannot be null or empty");

        Optional<Response> responseOpt = apiContext.getLastResponse();
        if (responseOpt.isEmpty()) {
            throw retryable("No response available.");
        }

        var specLocation = resolveSpecLocation(specPath);
        Request.Method reqMethod = toRequestMethod(method);

        try {
            OpenApiInteractionValidator validator = OpenApiInteractionValidator.createFor(specLocation)
                    .withParseOptions(parseOptionsWithoutExternalRefs())
                    .build();
            Response raResponse = responseOpt.get();
            SimpleResponse.Builder builder = SimpleResponse.Builder.status(raResponse.statusCode());
            raResponse.headers().forEach(h -> builder.withHeader(h.getName(), h.getValue()));

            // Check if body is empty or not
            String body = raResponse.getBody().asString();
            if (body != null && !body.isEmpty()) {
                builder.withBody(body);
            }
            if (raResponse.getContentType() != null) {
                builder.withContentType(raResponse.getContentType());
            }

            com.atlassian.oai.validator.model.Response oaiResponse = builder.build();
            ValidationReport report = validator.validateResponse(path, reqMethod, oaiResponse);
            if (report.hasErrors()) {
                StringBuilder sb = new StringBuilder("OpenAPI Validation Failed:\n");
                report.getMessages().forEach(m -> sb.append("- ").append(m.getMessage()).append("\n"));
                return sb.toString();
            }

            return "OpenAPI validation passed.";
        } catch (Exception e) {
            throw rethrowAsToolException(e, "validating against OpenAPI spec " + specPath);
        }
    }

    private static Request.Method toRequestMethod(String method) {
        try {
            return Request.Method.valueOf(method.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ToolExecutionException("Invalid HTTP method: %s".formatted(method), TRANSIENT_TOOL_ERROR, e);
        }
    }

    // A $ref to another file or URL would be fetched by the parser outside the outbound guard, so every one is denied. The other
    // options mirror the validator's defaults, which a custom ParseOptions replaces entirely.
    private static ParseOptions parseOptionsWithoutExternalRefs() {
        var parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setResolveFully(true);
        parseOptions.setResolveCombinators(false);
        parseOptions.setExplicitObjectSchema(false);
        parseOptions.setSafelyResolveURL(true);
        parseOptions.setRemoteRefBlockList(List.of(ANY_HOST));
        return parseOptions;
    }

    // The validator fetches a URL itself, so a spec URL from the model passes the same outbound guard as any request.
    private String resolveSpecLocation(String specPath) {
        if (isAbsoluteHttpUrl(specPath)) {
            outboundRequestGuard.assertHostAllowed(specPath);
            return specPath;
        }
        return resolveWithinFolder(schemaFolder, specPath, SCHEMA_FOLDER_NAME).toString();
    }
}
