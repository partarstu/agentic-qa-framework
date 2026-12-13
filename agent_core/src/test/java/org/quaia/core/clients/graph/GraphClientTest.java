// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.graph;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.SharePointSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.graph.GraphClient.DeltaResyncRequiredException;
import org.quaia.core.clients.graph.GraphClient.DriveItem;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.status;
import static com.github.tomakehurst.wiremock.client.WireMock.temporaryRedirect;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GraphClientTest {
    private static final String DRIVE_ID = "b!drive-1";
    private static final String TOKEN_PATH = "/tenant/oauth2/v2.0/token";
    private static final String DELTA_PATH = "/v1.0/drives/b!drive-1/root/delta";
    private static final RetryPolicy QUICK_RETRIES = new RetryPolicy(4, 1, 0, 2, 32, 0);
    private static final String FLAKY = "flaky";

    private WireMockServer graph;
    private AgentConfig config;
    private final SharePointSettings sharePointSettings = mock(SharePointSettings.class);

    @BeforeEach
    void setUp() {
        graph = new WireMockServer(wireMockConfig().dynamicPort());
        graph.start();
        config = mock(AgentConfig.class);
        lenient().when(config.sharePoint()).thenReturn(sharePointSettings);
        when(sharePointSettings.tenantId()).thenReturn(Optional.of("tenant"));
        when(sharePointSettings.clientId()).thenReturn(Optional.of("client"));
        when(sharePointSettings.clientSecret()).thenReturn(Optional.of("s3cr+t/ ~*"));
        when(sharePointSettings.authorityUrl()).thenReturn(graph.baseUrl());
        when(sharePointSettings.graphBaseUrl()).thenReturn(graphBaseUrl());
        stubToken(okJson("{\"access_token\": \"token-1\", \"expires_in\": 3600}"));
    }

    @AfterEach
    void stopGraph() {
        graph.stop();
    }

    private GraphClient client() {
        return new GraphClient(sharePointSettings, QUICK_RETRIES);
    }

    private String graphBaseUrl() {
        return "%s/v1.0".formatted(graph.baseUrl());
    }

    private String deltaLink(String query) {
        return "%s/drives/b!drive-1/root/delta%s".formatted(graphBaseUrl(), query);
    }

    private void stubToken(ResponseDefinitionBuilder answer) {
        graph.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(answer));
    }

    private void stubEmptyDelta() {
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(okJson("{\"value\": []}")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            tenant        | SHAREPOINT_TENANT_ID
            client        | SHAREPOINT_CLIENT_ID
            secret        | SHAREPOINT_CLIENT_SECRET
            client,secret | SHAREPOINT_CLIENT_ID, SHAREPOINT_CLIENT_SECRET
            """)
    void constructor_shouldNameEveryMissingCredential(String missingSettings, String expectedNames) {
        for (var missing : missingSettings.split(",")) {
            switch (missing) {
                case "tenant" -> when(sharePointSettings.tenantId()).thenReturn(Optional.empty());
                case "client" -> when(sharePointSettings.clientId()).thenReturn(Optional.empty());
                default -> when(sharePointSettings.clientSecret()).thenReturn(Optional.empty());
            }
        }

        assertThatThrownBy(() -> new GraphClient(sharePointSettings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SharePoint access requires %s to be set.".formatted(expectedNames));
    }

    @Test
    void deltaPage_shouldRequestTheTokenByTheClientCredentialsGrant_andCacheIt() {
        stubEmptyDelta();
        var client = client();

        client.deltaPage(DRIVE_ID, null);
        client.deltaPage(DRIVE_ID, null);

        graph.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH))
                .withHeader("Content-Type", equalTo("application/x-www-form-urlencoded"))
                .withFormParam("grant_type", equalTo("client_credentials"))
                .withFormParam("client_id", equalTo("client"))
                .withFormParam("client_secret", equalTo("s3cr+t/ ~*"))
                .withFormParam("scope", equalTo("https://graph.microsoft.com/.default")));
        graph.verify(2, getRequestedFor(urlEqualTo(DELTA_PATH)).withHeader("Authorization", equalTo("Bearer token-1")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"300", "\" 299 \"", "-5", "-99999999999999999999999999999999"})
    void deltaPage_shouldRenewTheToken_whenItExpiresWithinFiveMinutes(String expiresIn) {
        stubToken(aResponse().withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\": \"token-1\", \"expires_in\": %s}".formatted(expiresIn)));
        stubEmptyDelta();
        var client = client();

        client.deltaPage(DRIVE_ID, null);
        client.deltaPage(DRIVE_ID, null);

        graph.verify(2, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"access_token\": \"token-1\"}", "{\"access_token\": \"token-1\", \"expires_in\": \"3599\"}",
            "{\"access_token\": \"token-1\", \"expires_in\": 3599.9}",
            "{\"access_token\": \"token-1\", \"expires_in\": 99999999999999999999999999999999}"})
    void deltaPage_shouldKeepTheToken_whenItsLifetimeIsLongerThanFiveMinutesOrUnstated(String answer) {
        stubToken(okJson(answer));
        stubEmptyDelta();
        var client = client();

        client.deltaPage(DRIVE_ID, null);
        client.deltaPage(DRIVE_ID, null);

        graph.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @Test
    @Timeout(20)
    void deltaPage_shouldRepeatTheTokenRequest_whenTheAuthorityCouldNotBeReachedAtFirst() throws Exception {
        int authorityPort;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            authorityPort = socket.getLocalPort();
        }
        when(sharePointSettings.authorityUrl()).thenReturn("http://localhost:%d".formatted(authorityPort));
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(okJson("{\"value\": []}")));
        var authority = new WireMockServer(wireMockConfig().port(authorityPort));
        authority.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(okJson("{\"access_token\": \"token-1\", \"expires_in\": 3600}")));
        var client = new GraphClient(sharePointSettings, new RetryPolicy(4, 2_000, 0, 1, 2_000, 0));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var page = executor.submit(() -> client.deltaPage(DRIVE_ID, null));
            Thread.sleep(500);
            authority.start();

            assertThat(page.get().items()).isEmpty();
        } finally {
            authority.stop();
        }
        authority.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            401 | application/json | {"error_description": "consent missing"}        | consent missing
            502 | text/plain       | Bad Gateway                                     | HTTP 502
            401 | text/plain       | {"error_description": "consent missing"}        | HTTP 401
            200 | application/json | {"token_type": "Bearer"}                        | HTTP 200
            200 | application/json | {"access_token": null}                          | HTTP 200
            400 | application/json | {"error": "invalid_client", "error_description": ""} | HTTP 400
            302 | text/plain       | moved                                           | HTTP 302
            """)
    void deltaPage_shouldFailWithTheReasonOfTheRefusedToken_withoutCallingGraph(int status, String mediaType, String body,
                                                                              String expectedReason) {
        stubToken(aResponse().withStatus(status).withHeader("Content-Type", mediaType).withHeader("Location", "/elsewhere")
                .withBody(body));

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SharePoint token acquisition failed: %s".formatted(expectedReason));
        graph.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH)));
        graph.verify(0, getRequestedFor(urlEqualTo(DELTA_PATH)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"abc\"", "\"1e3\"", "\"12.5\"", "\"123456789012345678901234567890123\"", "true", "null", "{}"})
    void deltaPage_shouldFailWithoutKeepingTheToken_whenTheTokenStatesNoValidLifetime(String expiresIn) {
        stubToken(okJson("{\"access_token\": \"token-1\", \"expires_in\": %s}".formatted(expiresIn)));
        stubEmptyDelta();
        var client = client();

        assertThatThrownBy(() -> client.deltaPage(DRIVE_ID, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("SharePoint token acquisition failed: the answer states no valid lifetime: ");
        stubToken(okJson("{\"access_token\": \"token-2\"}"));
        client.deltaPage(DRIVE_ID, null);

        graph.verify(2, postRequestedFor(urlEqualTo(TOKEN_PATH)));
        graph.verify(1, getRequestedFor(urlEqualTo(DELTA_PATH)).withHeader("Authorization", equalTo("Bearer token-2")));
    }

    @Test
    void deltaPage_shouldStartAFullEnumerationAtTheDriveRoot_andReadTheItemsAndLinks() {
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(okJson("""
                {"value": [
                   {"id": "root-id", "name": "root", "root": {}, "folder": {"childCount": 1}},
                   {"id": "item-1", "name": "guide.pdf", "size": 2048, "cTag": "c1", "eTag": "e1",
                    "file": {"mimeType": "application/pdf"}, "parentReference": {"id": "root-id", "driveId": "b!drive-1"}},
                   {"id": "item-2", "deleted": null, "file": null}
                 ],
                 "@odata.nextLink": "%s/drives/b!drive-1/root/delta?token=next"}""".formatted(graphBaseUrl()))));

        var page = client().deltaPage(DRIVE_ID, "");

        assertThat(page.items()).containsExactly(
                new DriveItem("root-id", "root", 0, null, null, null, false, true, false, true, null, null),
                new DriveItem("item-1", "guide.pdf", 2048, "c1", "e1", "application/pdf", true, false, false, false, "root-id",
                        DRIVE_ID),
                new DriveItem("item-2", "", 0, null, null, null, true, false, true, false, null, null));
        assertThat(page.nextLink()).isEqualTo(deltaLink("?token=next"));
        assertThat(page.deltaLink()).isNull();
    }

    @Test
    void deltaPage_shouldFollowALinkOnTheGraphOrigin_andReturnTheDeltaLinkOfTheLastPage() {
        graph.stubFor(get(urlEqualTo("%s?token=next".formatted(DELTA_PATH))).willReturn(okJson(
                "{\"value\": [], \"@odata.deltaLink\": \"%s/drives/b!drive-1/root/delta?token=delta\"}".formatted(graphBaseUrl()))));

        var page = client().deltaPage(DRIVE_ID, deltaLink("?token=next"));

        assertThat(page.items()).isEmpty();
        assertThat(page.nextLink()).isNull();
        assertThat(page.deltaLink()).isEqualTo(deltaLink("?token=delta"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://evil.test:%d/v1.0/drives/b!drive-1/root/delta", "https://localhost:%d/v1.0/drives/b!drive-1/root/delta",
            "http://127.0.0.1:%d/v1.0/drives/b!drive-1/root/delta", "http://graph_mock:%d/v1.0/delta", "not a link %d"})
    void deltaPage_shouldNeverRequestALinkOutsideTheGraphOrigin(String linkFormat) {
        var link = linkFormat.formatted(graph.port());

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, link))
                .isInstanceOf(DeltaResyncRequiredException.class)
                .hasMessage("The stored delta link for drive b!drive-1 does not target the configured Graph origin.");
        graph.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"?token=expired", ""})
    void deltaPage_shouldRequireAFullResync_whenGraphAnswersGone(String query) {
        var path = "%s%s".formatted(DELTA_PATH, query);
        graph.stubFor(get(urlEqualTo(path)).willReturn(status(410)));
        var link = query.isEmpty() ? null : deltaLink(query);

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, link))
                .isInstanceOf(DeltaResyncRequiredException.class)
                .hasMessage("The delta link for drive b!drive-1 expired (410 Gone).")
                .hasCauseInstanceOf(HttpCallException.class);
        graph.verify(1, getRequestedFor(urlEqualTo(path)));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503, 504})
    void deltaPage_shouldRepeatTheCall_whenGraphAnswersWithARetryableStatus(int retryableStatus) {
        stubDeltaFailuresThenPage(4, status(retryableStatus));

        assertThat(client().deltaPage(DRIVE_ID, null).items()).isEmpty();
        graph.verify(5, getRequestedFor(urlEqualTo(DELTA_PATH)));
    }

    @Test
    void deltaPage_shouldFailWithTheStatus_afterFiveAttempts() {
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(status(429)));

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, null))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(429))
                .hasMessage("Microsoft Graph answered with status 429");
        graph.verify(5, getRequestedFor(urlEqualTo(DELTA_PATH)));
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 404, 401})
    void deltaPage_shouldFailAtOnce_whenTheStatusIsNotRetryable(int failureStatus) {
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(status(failureStatus)));

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, null))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(failureStatus));
        graph.verify(1, getRequestedFor(urlEqualTo(DELTA_PATH)));
    }

    @Test
    @Timeout(5)
    void deltaPage_shouldWaitAsRetryAfterSays_insteadOfItsOwnBackoff() {
        stubDeltaFailuresThenPage(1, status(429).withHeader("Retry-After", "0"));

        assertThat(new GraphClient(sharePointSettings, new RetryPolicy(4, 30_000, 0, 2, 32_000, 0)).deltaPage(DRIVE_ID,
                null).items()).isEmpty();
    }

    @Test
    void deltaPage_shouldFail_whenAListedItemHasNoId() {
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).willReturn(okJson("{\"value\": [{\"name\": \"orphan\"}]}")));

        assertThatThrownBy(() -> client().deltaPage(DRIVE_ID, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Microsoft Graph listed a drive item without an id");
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", "b!drive/../other", "drive?x=1", "drive%2F1", ""})
    void deltaPage_shouldRefuseADriveIdThatIsNoSinglePathSegment_withoutACall(String driveId) {
        assertThatThrownBy(() -> client().deltaPage(driveId, null)).isInstanceOf(IllegalArgumentException.class);
        graph.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void retryPolicy_shouldMakeFiveAttemptsWithADoublingDelayCappedAtThirtyTwoSeconds() {
        assertThat(GraphClient.RETRY_POLICY.maxRetries()).isEqualTo(4);
        assertThat(List.of(0, 1, 2, 3, 5, 6).stream().map(GraphClient.RETRY_POLICY::delayBeforeRetry).toList())
                .containsExactly(1_000L, 2_000L, 4_000L, 8_000L, 32_000L, 32_000L);
    }

    @Test
    void downloadItem_shouldFollowTheRedirectToTheDownloadUrlWithoutTheToken() {
        var downloadUrl = "http://127.0.0.1:%d/download.aspx?tempauth=abc".formatted(graph.port());
        graph.stubFor(get(urlEqualTo("/v1.0/drives/b!drive-1/items/item-1/content")).willReturn(temporaryRedirect(downloadUrl)));
        graph.stubFor(get(urlEqualTo("/download.aspx?tempauth=abc")).willReturn(ok("file-bytes")));

        assertThat(client().downloadItem(DRIVE_ID, "item-1", 1_000)).asString().isEqualTo("file-bytes");
        graph.verify(getRequestedFor(urlEqualTo("/v1.0/drives/b!drive-1/items/item-1/content"))
                .withHeader("Authorization", equalTo("Bearer token-1")));
        graph.verify(1, getRequestedFor(urlEqualTo("/download.aspx?tempauth=abc")).withoutHeader("Authorization"));
    }

    @Test
    void downloadItem_shouldRepeatARetryableStatus_andReadAtMostTheGivenBytes() {
        var path = "/v1.0/drives/b!drive-1/items/item-1/content";
        graph.stubFor(get(urlEqualTo(path)).inScenario(FLAKY).whenScenarioStateIs(STARTED).willReturn(status(503))
                .willSetStateTo("failed"));
        graph.stubFor(get(urlEqualTo(path)).inScenario(FLAKY).whenScenarioStateIs("failed").willReturn(ok("0123456789")));

        assertThat(client().downloadItem(DRIVE_ID, "item-1", 4)).asString().isEqualTo("0123");
        graph.verify(2, getRequestedFor(urlEqualTo(path)));
    }

    @Test
    void downloadItem_shouldFailWithTheStatus_whenTheItemIsGone() {
        graph.stubFor(get(urlEqualTo("/v1.0/drives/b!drive-1/items/item-1/content")).willReturn(status(410).withBody("gone")));

        assertThatThrownBy(() -> client().downloadItem(DRIVE_ID, "item-1", 1_000))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(410));
    }

    @Test
    void downloadItem_shouldRefuseAnItemIdThatIsNoSinglePathSegment_withoutACall() {
        assertThatThrownBy(() -> client().downloadItem(DRIVE_ID, "../../sites/root", 1_000)).isInstanceOf(IllegalArgumentException.class);
        graph.verify(0, anyRequestedFor(anyUrl()));
    }

    private void stubDeltaFailuresThenPage(int failures, ResponseDefinitionBuilder failure) {
        for (int index = 0; index < failures; index++) {
            var state = index == 0 ? STARTED : "failed %d".formatted(index);
            graph.stubFor(get(urlEqualTo(DELTA_PATH)).inScenario(FLAKY).whenScenarioStateIs(state).willReturn(failure)
                    .willSetStateTo("failed %d".formatted(index + 1)));
        }
        graph.stubFor(get(urlEqualTo(DELTA_PATH)).inScenario(FLAKY).whenScenarioStateIs("failed %d".formatted(failures))
                .willReturn(okJson("{\"value\": []}")));
    }
}
