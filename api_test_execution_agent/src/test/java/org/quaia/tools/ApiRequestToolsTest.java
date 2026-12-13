// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.tools;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.quaia.ApiTestAgentConfig;
import org.quaia.ApiTestAgentConfig.AuthType;
import org.quaia.context.ApiContext;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.security.SecretRegistry;
import org.quaia.tools.ApiRequestTools.HttpHeader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ApiRequestToolsTest {

    private static WireMockServer wireMockServer;
    private ApiContext apiContext;
    private ApiRequestTools apiRequestTools;
    private ApiTestAgentConfig config;
    private TestExecutionContext testExecutionContext;
    private Map<String, Object> sharedData;

    @BeforeAll
    static void setUpAll() {
        wireMockServer = new WireMockServer(wireMockConfig().dynamicPort());
        wireMockServer.start();
    }

    @AfterAll
    static void tearDownAll() {
        wireMockServer.stop();
    }

    @BeforeEach
    void setUp() {
        wireMockServer.resetAll();

        config = mock(ApiTestAgentConfig.class);
        when(config.getDefaultAuthType()).thenReturn(AuthType.NONE);
        when(config.getDefaultContentType()).thenReturn("application/json");
        // WireMock binds to loopback, so it must be on the allow-list to be reachable through the SSRF guard.
        when(config.getOutboundHostAllowlist()).thenReturn(Set.of("localhost", "127.0.0.1"));
        when(config.getUploadBaseDir()).thenReturn(Optional.of(testResourcesDir()));
        apiContext = Mockito.spy(new ApiContext(config));
        apiContext.setBaseUri(wireMockServer.baseUrl());

        sharedData = new HashMap<>();
        testExecutionContext = Mockito.mock(TestExecutionContext.class);
        when(testExecutionContext.getSharedData()).thenReturn(sharedData);

        apiRequestTools = new ApiRequestTools(apiContext, testExecutionContext, config);
    }

    @Test
    void testSendGetRequest() {
        wireMockServer.stubFor(get(urlEqualTo("/test"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("Success")));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/test", null, null,
                AuthType.NONE);

        assertThat(result).contains("Status: 200");
        assertThat(apiContext.getLastResponse()).isPresent();
        assertThat(apiContext.getLastResponse().get().getBody().asString()).isEqualTo("Success");
    }

    @Test
    void sendRequest_shouldKeepTheModelsContentType_whenItsHeaderNameUsesAnotherCase() {
        wireMockServer.stubFor(post(urlEqualTo("/echo")).willReturn(aResponse().withStatus(200)));

        apiRequestTools.sendRequest("POST", wireMockServer.baseUrl() + "/echo", List.of(new HttpHeader("CONTENT-TYPE", "text/plain")),
                "hello", AuthType.NONE);

        var contentTypes = wireMockServer.getAllServeEvents().getFirst().getRequest().getHeaders().getHeader("Content-Type").values();
        assertThat(contentTypes).singleElement().asString().startsWith("text/plain");
    }

    @Test
    void sendRequest_shouldFollowTheRedirect_whenItsTargetIsAllowed() {
        wireMockServer.stubFor(get(urlEqualTo("/old")).willReturn(aResponse().withStatus(302).withHeader("Location", "/new")));
        wireMockServer.stubFor(get(urlEqualTo("/new")).willReturn(aResponse().withStatus(200).withBody("Moved here")));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/old", null, null, AuthType.NONE);

        assertThat(result).contains("Status: 200").contains("Moved here");
    }

    @Test
    void sendRequest_shouldFailBeforeSending_whenTheCredentialsOfTheAuthTypeAreMissing() {
        when(config.getBasicAuthUsername()).thenReturn(Optional.of("user"));
        when(config.getApiKeyValue()).thenReturn(Optional.of("mykey"));
        var url = wireMockServer.baseUrl() + "/protected";

        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", url, null, null, AuthType.BASIC))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("Username or password environment variables not set or empty for BASIC auth");
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", url, null, null, AuthType.BEARER))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("Bearer token environment variable not set or empty");
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", url, null, null, AuthType.API_TOKEN))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessage("API Key name or value environment variables not set or empty");
        wireMockServer.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void sendRequest_shouldRejectTheRedirect_whenItsTargetIsNotAllowed() {
        wireMockServer.stubFor(get(urlEqualTo("/redirect"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", "http://169.254.169.254/computeMetadata/v1/")));

        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/redirect", null, null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Host '169.254.169.254' is not in the configured outbound allow-list");
        assertThat(apiContext.getLastResponse()).isEmpty();
    }

    @Test
    void uploadFile_shouldRejectTheRedirect_whenItsTargetIsNotAllowed() {
        wireMockServer.stubFor(post(urlEqualTo("/upload-redirect"))
                .willReturn(aResponse().withStatus(303).withHeader("Location", "http://internal.example/upload")));
        String filePath = resourceFilePath("pet-image.png");

        assertThatThrownBy(() -> apiRequestTools.uploadFile(wireMockServer.baseUrl() + "/upload-redirect", filePath, "file", null,
                AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Host 'internal.example' is not in the configured outbound allow-list");
    }

    @Test
    void testSendGetRequestWithVariableSubstitution() {
        wireMockServer.stubFor(get(urlEqualTo("/resource/123"))
                .willReturn(aResponse()
                        .withStatus(200)));

        sharedData.put("id", "123");

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/resource/${id}", null,
                null,
                AuthType.NONE);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testSendPostRequestWithAuth() {
        wireMockServer.stubFor(post(urlEqualTo("/login"))
                .withHeader("Authorization", containing("Basic"))
                .willReturn(aResponse()
                        .withStatus(201)));

        when(config.getBasicAuthUsername()).thenReturn(Optional.of("user"));
        when(config.getBasicAuthPassword()).thenReturn(Optional.of("pass"));

        String result = apiRequestTools.sendRequest("POST", wireMockServer.baseUrl() + "/login", null, "{}", AuthType.BASIC);

        assertThat(result).contains("Status: 201");
    }

    @Test
    void testSendPutRequest() {
        wireMockServer.stubFor(put(urlEqualTo("/update"))
                .withRequestBody(equalToJson("{\"key\":\"value\"}"))
                .willReturn(aResponse().withStatus(200)));

        String result = apiRequestTools.sendRequest("PUT", wireMockServer.baseUrl() + "/update", null,
                "{\"key\":\"value\"}", AuthType.NONE);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testSendDeleteRequest() {
        wireMockServer.stubFor(delete(urlEqualTo("/delete"))
                .willReturn(aResponse().withStatus(204)));

        String result = apiRequestTools.sendRequest("DELETE", wireMockServer.baseUrl() + "/delete", null,
                null, AuthType.NONE);

        assertThat(result).contains("Status: 204");
    }

    @Test
    void testSendRequestWithHeadersAndQueryParams() {
        wireMockServer.stubFor(get(urlPathEqualTo("/search"))
                .withHeader("X-Custom", equalTo("customVal"))
                .withQueryParam("q", equalTo("term"))
                .willReturn(aResponse().withStatus(200)));

        var headers = List.of(new HttpHeader("X-Custom", "customVal"));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/search?q=term", headers,
                null, AuthType.NONE);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testBearerAuth() {
        wireMockServer.stubFor(get(urlEqualTo("/protected"))
                .withHeader("Authorization", equalTo("Bearer mytoken"))
                .willReturn(aResponse().withStatus(200)));

        when(config.getBearerToken()).thenReturn(Optional.of("mytoken"));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/protected", null, null, AuthType.BEARER);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testApiKeyAuth() {
        wireMockServer.stubFor(get(urlEqualTo("/protected"))
                .withHeader("X-API-KEY", equalTo("mykey"))
                .willReturn(aResponse().withStatus(200)));

        when(config.getApiKeyName()).thenReturn(Optional.of("X-API-KEY"));
        when(config.getApiKeyValue()).thenReturn(Optional.of("mykey"));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/protected", null, null, AuthType.API_TOKEN);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testUploadFile() {
        wireMockServer.stubFor(post(urlEqualTo("/upload"))
                .withHeader("Content-Type", containing("multipart/form-data"))
                .willReturn(aResponse().withStatus(201)));

        // Use a resource file
        String filePath = getClass().getClassLoader().getResource("pet-image.png").getPath();
        // Fix for Windows path if needed (leading slash issue)
        if (System.getProperty("os.name").toLowerCase().contains("win") && filePath.startsWith("/")) {
            filePath = filePath.substring(1);
        }

        String result = apiRequestTools.uploadFile(wireMockServer.baseUrl() + "/upload", filePath, "file",
                null, AuthType.NONE);

        assertThat(result).contains("Status: 201");
    }

    @Test
    void testSendRequestWithNullAuthTypeUsesDefault() {
        // Default auth type is NONE (from config), so no auth headers should be added
        wireMockServer.stubFor(get(urlEqualTo("/default-auth"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("Success")));

        // Pass null for authType - should use default (NONE)
        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/default-auth", null, null,
                null);

        assertThat(result).contains("Status: 200");
        assertThat(apiContext.getLastResponse()).isPresent();
        assertThat(apiContext.getLastResponse().get().getBody().asString()).isEqualTo("Success");
    }

    @Test
    void testUploadFileWithNullAuthTypeUsesDefault() {
        wireMockServer.stubFor(post(urlEqualTo("/upload-default-auth"))
                .withHeader("Content-Type", containing("multipart/form-data"))
                .willReturn(aResponse().withStatus(201)));

        // Use a resource file
        String filePath = getClass().getClassLoader().getResource("pet-image.png").getPath();
        // Fix for Windows path if needed (leading slash issue)
        if (System.getProperty("os.name").toLowerCase().contains("win") && filePath.startsWith("/")) {
            filePath = filePath.substring(1);
        }

        // Pass null for authType - should use default (NONE)
        String result = apiRequestTools.uploadFile(wireMockServer.baseUrl() + "/upload-default-auth", filePath, "file",
                null, null);

        assertThat(result).contains("Status: 201");
    }

    @Test
    void testSendRequest_shouldThrowException_whenMethodIsEmpty() {
        assertThatThrownBy(() -> apiRequestTools.sendRequest("", "http://url", null, null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Method cannot be null or empty");
    }

    @Test
    void testSendRequest_shouldThrowException_whenUrlIsEmpty() {
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", "", null, null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("URL cannot be null or empty");
    }

    @Test
    void testSendRequest_shouldResolveHeaders_whenVariablesPresent() {
        wireMockServer.stubFor(get(urlEqualTo("/headers"))
                .withHeader("X-Var", equalTo("val"))
                .willReturn(aResponse().withStatus(200)));

        sharedData.put("myvar", "val");
        var headers = List.of(new HttpHeader("X-Var", "${myvar}"));

        String result = apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/headers", headers, null, AuthType.NONE);

        assertThat(result).contains("Status: 200");
    }

    @Test
    void testUploadFile_shouldThrowException_whenUrlIsEmpty() {
        assertThatThrownBy(() -> apiRequestTools.uploadFile("", "path", "name", null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("URL cannot be null or empty");
    }

    @Test
    void testUploadFile_shouldThrowException_whenFilePathIsEmpty() {
        assertThatThrownBy(() -> apiRequestTools.uploadFile("http://url", "", "name", null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("File path cannot be null or empty");
    }

    @Test
    void testUploadFile_shouldThrowException_whenMultipartNameIsEmpty() {
        assertThatThrownBy(() -> apiRequestTools.uploadFile("http://url", "path", "", null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Multipart name cannot be null or empty");
    }

    @Test
    void testUploadFile_shouldThrowException_whenFileNotFound() {
        assertThatThrownBy(() -> apiRequestTools.uploadFile("http://url", "non-existent-file", "name", null, AuthType.NONE))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("File not found at non-existent-file");
    }

    @Test
    void testAddBasicAuth_shouldThrowException_whenEnvVarsMissing() {
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", "http://url", null, null, AuthType.BASIC))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Username or password environment variables not set or empty");
    }

    @Test
    void testAddBearerToken_shouldThrowException_whenEnvVarMissing() {
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", "http://url", null, null, AuthType.BEARER))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("Bearer token environment variable not set or empty");
    }

    @Test
    void testAddApiTokenToHeader_shouldThrowException_whenEnvVarsMissing() {
        assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", "http://url", null, null, AuthType.API_TOKEN))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("API Key name or value environment variables not set or empty");
    }

    @Test
    void testGetLastApiResponse_shouldReturnMessage_whenNoResponseAvailable() {
        when(apiContext.getLastResponse()).thenReturn(Optional.empty());
        String result = apiRequestTools.getLastApiResponse();
        assertThat(result).isEqualTo("No API response available. No request has been made yet.");
    }

    @Test
    void testGetLastApiResponse_shouldReturnDetails_whenResponseAvailable() {
        Response mockResponse = mock(Response.class);
        when(mockResponse.getStatusCode()).thenReturn(200);
        when(mockResponse.getBody()).thenReturn(mock(io.restassured.response.ResponseBody.class));
        when(mockResponse.getBody().asString()).thenReturn("Body");
        when(mockResponse.getHeaders()).thenReturn(new io.restassured.http.Headers());

        when(apiContext.getLastResponse()).thenReturn(Optional.of(mockResponse));

        String result = apiRequestTools.getLastApiResponse();
        assertThat(result).contains("Last API Response:");
        assertThat(result).contains("Status Code: 200");
        assertThat(result).contains("Response Body: Body");
    }

    @Test
    void apiContext_shouldDisableRelaxedHttpsValidation_byDefault() {
        // config (mock) returns false for getRelaxedHttpsValidation(), matching the new secure default.
        assertThat(new ApiContext(config).isRelaxedHttpsValidation()).isFalse();
    }

    @Test
    void guard_shouldBlockCloudMetadataIp_whenNoAllowlist() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.empty());
        assertThatThrownBy(() -> guard.assertHostAllowed("http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("blocked address");
    }

    @Test
    void guard_shouldBlockLoopback_whenNoAllowlist() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.empty());
        assertThatThrownBy(() -> guard.assertHostAllowed("http://127.0.0.1:8080/internal"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("blocked address");
    }

    @Test
    void guard_shouldBlockPrivateRange_whenNoAllowlist() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.empty());
        assertThatThrownBy(() -> guard.assertHostAllowed("http://10.0.0.5/"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("blocked address");
    }

    @Test
    void guard_shouldBlockHostNotOnAllowlist() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of("api.example.com"), Optional.empty());
        assertThatThrownBy(() -> guard.assertHostAllowed("http://10.0.0.5/"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("not in the configured outbound allow-list");
    }

    @Test
    void guard_shouldAllowAllowlistedHost_evenWhenLoopback() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of("127.0.0.1"), Optional.empty());
        assertThatCode(() -> guard.assertHostAllowed("http://127.0.0.1:8080/")).doesNotThrowAnyException();
    }

    @Test
    void guard_shouldRefuseUpload_whenNoUploadDirConfigured() {
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.empty());
        assertThatThrownBy(() -> guard.assertPathAllowed("/etc/passwd"))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("upload base directory");
    }

    @Test
    void guard_shouldBlockPathOutsideUploadDir(@TempDir Path uploadDir) throws IOException {
        Path outsideFile = Files.createTempFile("outside", ".txt");
        try {
            OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.of(uploadDir.toString()));
            assertThatThrownBy(() -> guard.assertPathAllowed(outsideFile.toString()))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("outside the allowed upload directory");
        } finally {
            Files.deleteIfExists(outsideFile);
        }
    }

    @Test
    void guard_shouldAllowPathInsideUploadDir(@TempDir Path uploadDir) throws IOException {
        Path insideFile = Files.createFile(uploadDir.resolve("inside.txt"));
        OutboundRequestGuard guard = new OutboundRequestGuard(Set.of(), Optional.of(uploadDir.toString()));
        assertThatCode(() -> guard.assertPathAllowed(insideFile.toString())).doesNotThrowAnyException();
    }

    @Test
    void sendRequest_shouldSendTheRealSecretButKeepThePlaceholderInTheContext() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*token.*"));
        try {
            SecretRegistry.global().register("authToken", "s3cr3t-token");
            wireMockServer.stubFor(post(urlEqualTo("/login"))
                    .willReturn(aResponse().withStatus(200)));

            apiRequestTools.sendRequest("POST", wireMockServer.baseUrl() + "/login",
                    List.of(new HttpHeader("Authorization", "Bearer {{secret:authToken}}")), "{\"token\":\"{{secret:authToken}}\"}",
                    AuthType.NONE);

            wireMockServer.verify(postRequestedFor(urlEqualTo("/login"))
                    .withHeader("Authorization", equalTo("Bearer s3cr3t-token"))
                    .withRequestBody(equalToJson("{\"token\":\"s3cr3t-token\"}")));
            verify(testExecutionContext).addSharedData(ApiRequestTools.LAST_REQUEST_URL, wireMockServer.baseUrl() + "/login");
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    void sendRequest_shouldSendTheRealSecret_whenTheUrlCarriesASecretPlaceholder() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*token.*"));
        try {
            SecretRegistry.global().register("authToken", "s3cr3t-token");
            wireMockServer.stubFor(get(urlPathEqualTo("/orders")).willReturn(aResponse().withStatus(200)));
            var url = wireMockServer.baseUrl() + "/orders?token={{secret:authToken}}";

            String result = apiRequestTools.sendRequest("GET", url, null, null, AuthType.NONE);

            assertThat(result).contains("Status: 200");
            wireMockServer.verify(getRequestedFor(urlPathEqualTo("/orders")).withQueryParam("token", equalTo("s3cr3t-token")));
            verify(testExecutionContext).addSharedData(ApiRequestTools.LAST_REQUEST_URL, url);
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    void sendRequest_shouldReturnTheErrorWithThePlaceholder_whenTheGuardRejectsAUrlWithAResolvedSecret() {
        SecretRegistry.global().reset(Pattern.compile("(?i).*token.*"));
        try {
            SecretRegistry.global().register("authToken", "s3cr3t token");

            assertThatThrownBy(() -> apiRequestTools.sendRequest("GET", wireMockServer.baseUrl() + "/orders?token={{secret:authToken}}",
                    null, null, AuthType.NONE))
                    .isInstanceOf(ToolExecutionException.class)
                    .hasMessageContaining("{{secret:authToken}}")
                    .hasMessageNotContaining("s3cr3t token");
        } finally {
            SecretRegistry.global().reset(Pattern.compile("(?!)"));
        }
    }

    @Test
    void sendRequest_shouldPublishTheHeadersAsAListOfNameValueObjects() {
        var sendRequest = toolSpecificationsFrom(ApiRequestTools.class).stream()
                .filter(specification -> specification.name().equals("sendRequest"))
                .findFirst()
                .orElseThrow();

        var headers = sendRequest.parameters().properties().get("headers");

        assertThat(headers).isInstanceOfSatisfying(JsonArraySchema.class, array -> assertThat(array.items())
                .isInstanceOfSatisfying(JsonObjectSchema.class, item -> assertThat(item.properties()).containsOnlyKeys("name", "value")));
    }

    private static String testResourcesDir() {
        return Paths.get(resourceFilePath("pet-image.png")).getParent().toString();
    }

    private static String resourceFilePath(String resourceName) {
        String path = ApiRequestToolsTest.class.getClassLoader().getResource(resourceName).getPath();
        if (System.getProperty("os.name").toLowerCase().contains("win") && path.startsWith("/")) {
            path = path.substring(1);
        }
        return path;
    }
}
