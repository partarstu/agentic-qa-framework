// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.confluence;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.config.ConfluenceSettings;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluenceAttachment;
import org.quaia.core.clients.confluence.ConfluenceClient.ConfluencePage;

import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.status;
import static com.github.tomakehurst.wiremock.client.WireMock.temporaryRedirect;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConfluenceClientTest {
    private static final String PAGE = "/wiki/api/v2/pages/111";
    private static final String MISSING_PAGE = "/wiki/api/v2/pages/404112";
    private static final String ATTACHMENTS = "/wiki/api/v2/pages/111/attachments";
    private static final String SPACES = "/wiki/api/v2/spaces";
    private static final String SPACE_PAGES = "/wiki/api/v2/spaces/9/pages";
    private static final String BASIC_USER_TOKEN = "Basic dXNlcjp0b2tlbg==";
    private static final Duration QUICK_RETRY = Duration.ofMillis(1);
    private static final String FLAKY = "flaky";

    private WireMockServer confluence;
    private AgentConfig config;
    private final ConfluenceSettings confluenceSettings = mock(ConfluenceSettings.class);

    @BeforeEach
    void setUp() {
        confluence = new WireMockServer(wireMockConfig().dynamicPort());
        confluence.start();
        config = mock(AgentConfig.class);
        lenient().when(config.confluence()).thenReturn(confluenceSettings);
        when(confluenceSettings.url()).thenReturn(Optional.of("%s//".formatted(confluence.baseUrl())));
        when(confluenceSettings.username()).thenReturn(Optional.of("user"));
        when(confluenceSettings.apiToken()).thenReturn(Optional.of("token"));
        when(confluenceSettings.timeout()).thenReturn(Duration.ofSeconds(5));
        when(confluenceSettings.listPageSize()).thenReturn(50);
        when(confluenceSettings.maxRetries()).thenReturn(3);
    }

    @AfterEach
    void stopConfluence() {
        confluence.stop();
    }

    private ConfluenceClient client() {
        return new ConfluenceClient(confluenceSettings, QUICK_RETRY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"url", "username", "token"})
    void constructor_shouldFailWithTheMissingSettingsMessage_whenASettingIsMissing(String missing) {
        switch (missing) {
            case "url" -> when(confluenceSettings.url()).thenReturn(Optional.empty());
            case "username" -> when(confluenceSettings.username()).thenReturn(Optional.empty());
            default -> when(confluenceSettings.apiToken()).thenReturn(Optional.empty());
        }

        assertThatThrownBy(() -> new ConfluenceClient(confluenceSettings))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence configuration is missing (CONFLUENCE_URL, CONFLUENCE_USERNAME or CONFLUENCE_API_TOKEN).");
    }

    @Test
    void webUrl_shouldPutTheListedLinkBelowTheSitesWikiPath_withoutTheSitesTrailingSlashes() {
        assertThat(client().webUrl("/spaces/DEV/pages/111/Guide"))
                .isEqualTo("%s/wiki/spaces/DEV/pages/111/Guide".formatted(confluence.baseUrl()));
    }

    @Test
    void page_shouldCallTheV2ApiBelowTheSiteWithBasicAuth_andReadTheStorageBody() {
        confluence.stubFor(get(urlPathEqualTo(PAGE)).withQueryParam("body-format", equalTo("storage")).willReturn(okJson("""
                {"id": "111", "title": "Guide", "spaceId": "9", "parentId": "100", "version": {"number": 4},
                 "_links": {"webui": "/spaces/DEV/pages/111/Guide"},
                 "body": {"storage": {"value": "<p>Hi</p>", "representation": "storage"}}}
                """)));

        var page = client().page("111");

        assertThat(page).contains(new ConfluencePage("111", "Guide", "9", 4, "/spaces/DEV/pages/111/Guide", "<p>Hi</p>"));
        confluence.verify(getRequestedFor(urlPathEqualTo(PAGE)).withHeader("Authorization", equalTo(BASIC_USER_TOKEN)));
    }

    @Test
    void page_shouldFollowARedirectOnTheSiteWithTheCredentials() {
        confluence.stubFor(get(urlPathEqualTo(PAGE)).willReturn(temporaryRedirect("/moved/pages/111")));
        confluence.stubFor(get(urlEqualTo("/moved/pages/111")).willReturn(okJson("{\"id\": \"111\"}")));

        assertThat(client().page("111")).map(ConfluencePage::id).contains("111");
        confluence.verify(getRequestedFor(urlEqualTo("/moved/pages/111")).withHeader("Authorization", equalTo(BASIC_USER_TOKEN)));
    }

    @Test
    void page_shouldBeEmpty_onlyWhenConfluenceAnswersNotFound() {
        confluence.stubFor(get(urlPathEqualTo(MISSING_PAGE)).willReturn(notFound().withBody("Not Found")));

        assertThat(client().page("404112")).isEmpty();
    }

    @Test
    void page_shouldFailWithTheStatus_whenAServerErrorBodyMentions404() {
        when(confluenceSettings.maxRetries()).thenReturn(1);
        confluence.stubFor(get(urlPathEqualTo(MISSING_PAGE))
                .willReturn(serverError().withBody("gateway error, correlation id 404112")));

        assertThatThrownBy(() -> client().page("404112"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(500))
                .hasMessage("Confluence answered with status 500");
        confluence.verify(1, getRequestedFor(urlPathEqualTo(MISSING_PAGE)));
    }

    @Test
    void page_shouldRefuseAnIdThatIsNoSinglePathSegment_withoutACall() {
        assertThatThrownBy(() -> client().page("../spaces")).isInstanceOf(IllegalArgumentException.class);
        confluence.verify(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 502, 503, 504})
    void page_shouldRepeatTheCall_whenConfluenceAnswersWithARetryableStatus(int retryableStatus) {
        stubFailuresThenPage(2, status(retryableStatus));

        assertThat(client().page("111")).map(ConfluencePage::id).contains("111");
        confluence.verify(3, getRequestedFor(urlPathEqualTo(PAGE)));
    }

    @Test
    void page_shouldFailWithTheStatus_afterTheConfiguredNumberOfAttempts() {
        confluence.stubFor(get(urlPathEqualTo(PAGE)).willReturn(status(503)));

        assertThatThrownBy(() -> client().page("111"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(503));
        confluence.verify(3, getRequestedFor(urlPathEqualTo(PAGE)));
    }

    @Test
    void page_shouldFailAtOnce_whenTheStatusIsNotRetryable() {
        confluence.stubFor(get(urlPathEqualTo(PAGE)).willReturn(status(400)));

        assertThatThrownBy(() -> client().page("111"))
                .isInstanceOfSatisfying(HttpCallException.class, e -> assertThat(e.statusCode()).hasValue(400));
        confluence.verify(1, getRequestedFor(urlPathEqualTo(PAGE)));
    }

    @Test
    @Timeout(5)
    void page_shouldWaitAsRetryAfterSays_insteadOfItsOwnBackoff() {
        stubFailuresThenPage(1, status(429).withHeader("Retry-After", "0"));

        assertThat(new ConfluenceClient(confluenceSettings, Duration.ofSeconds(30)).page("111")).isPresent();
    }

    @Test
    void page_shouldRepeatTheCall_whenConfluenceDoesNotAnswerInTime() {
        when(confluenceSettings.timeout()).thenReturn(Duration.ofMillis(300));
        stubFailuresThenPage(1, okJson("{\"id\": \"111\"}").withFixedDelay(2_000));

        assertThat(client().page("111")).isPresent();
        confluence.verify(2, getRequestedFor(urlPathEqualTo(PAGE)));
    }

    @Test
    void page_shouldFailWithoutACall_whenNoAttemptIsConfigured() {
        when(confluenceSettings.maxRetries()).thenReturn(0);

        assertThatThrownBy(() -> client().page("111"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence request to /pages/111 failed after 0 attempts.");
        confluence.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void retryPolicy_shouldDoubleTheDelayFromTheFirstOneUpToThirtySeconds_forTheConfiguredAttempts() {
        var policy = ConfluenceClient.retryPolicy(8, Duration.ofSeconds(1));

        assertThat(policy.maxRetries()).isEqualTo(7);
        assertThat(List.of(0, 1, 2, 3, 4, 5, 6).stream().map(policy::delayBeforeRetry).toList())
                .containsExactly(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L);
        assertThat(policy.maxDelayMillis()).isEqualTo(30_000L);
        assertThat(ConfluenceClient.retryPolicy(0, Duration.ofSeconds(1))).isEqualTo(new RetryPolicy(0, 1_000, 0, 2, 30_000, 0));
    }

    @Test
    void pagesInSpace_shouldListCurrentPagesWithThePageSize_andFollowTheCursorOfTheNextLink() {
        confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES)).withQueryParam("cursor", absent())
                .withQueryParam("limit", equalTo("50")).withQueryParam("status", equalTo("current"))
                .willReturn(okJson("""
                        {"results": [{"id": "1", "title": "One", "version": {"number": 2}}],
                         "_links": {"next": "/wiki/api/v2/spaces/9/pages?cursor=PAGE%2B2&limit=50"}}""")));
        confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES)).withQueryParam("cursor", equalTo("PAGE+2"))
                .withQueryParam("limit", equalTo("50")).withQueryParam("status", equalTo("current"))
                .willReturn(okJson("{\"results\": [{\"id\": \"2\", \"title\": \"Two\"}], \"_links\": {}}")));

        var pages = client().pagesInSpace("9");

        assertThat(pages).containsExactly(new ConfluencePage("1", "One", null, 2, null, null),
                new ConfluencePage("2", "Two", null, null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/wiki/api/v2/spaces/9/pages?cursor=&limit=50", "/wiki/api/v2/spaces/9/pages", "/x?limit=5#cursor=1"})
    void pagesInSpace_shouldStop_whenTheNextLinkCarriesNoCursor(String nextLink) {
        confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES))
                .willReturn(okJson("{\"results\": [{\"id\": \"1\"}], \"_links\": {\"next\": \"%s\"}}".formatted(nextLink))));

        assertThat(client().pagesInSpace("9")).extracting(ConfluencePage::id).containsExactly("1");
        confluence.verify(1, getRequestedFor(urlPathEqualTo(SPACE_PAGES)));
    }

    @Test
    void spaceId_shouldResolveAPersonalKeyToTheIdOfTheSpaceWithThatKey() {
        confluence.stubFor(get(urlPathEqualTo(SPACES)).withQueryParam("keys", equalTo("~abc")).willReturn(okJson("""
                {"results": [{"id": "7", "key": "~abcd"}, {"id": "8", "key": "~abc"}], "_links": {}}""")));

        assertThat(client().spaceId("~abc")).isEqualTo("8");
    }

    @Test
    void spaceId_shouldFailWithTheKey_whenNoListedSpaceHasIt() {
        confluence.stubFor(get(urlPathEqualTo(SPACES)).willReturn(okJson("{\"results\": [{\"id\": \"7\", \"key\": \"OTHER\"}]}")));

        assertThatThrownBy(() -> client().spaceId("DEV"))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessage("No Confluence space found for key 'DEV'.");
    }

    @Test
    void spaceId_shouldFail_whenTheSpaceWithTheKeyHasNoId() {
        confluence.stubFor(get(urlPathEqualTo(SPACES)).willReturn(okJson("{\"results\": [{\"key\": \"DEV\"}]}")));

        assertThatThrownBy(() -> client().spaceId("DEV"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence returned a space without an id");
    }

    @Test
    void pagesInSpace_shouldFail_whenAListedPageHasNoId() {
        confluence.stubFor(get(urlPathEqualTo(SPACE_PAGES)).willReturn(okJson("{\"results\": [{\"title\": \"One\"}]}")));

        assertThatThrownBy(() -> client().pagesInSpace("9"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence returned a page without an id");
    }

    @Test
    void page_shouldFail_whenTheReadPageHasNoId() {
        confluence.stubFor(get(urlPathEqualTo(PAGE)).willReturn(okJson("{\"title\": \"Guide\"}")));

        assertThatThrownBy(() -> client().page("111"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence returned a page without an id");
    }

    @Test
    void pageAttachments_shouldFail_whenAListedAttachmentHasNoId() {
        confluence.stubFor(get(urlPathEqualTo(ATTACHMENTS)).willReturn(okJson("{\"results\": [{\"title\": \"guide.pdf\"}]}")));

        assertThatThrownBy(() -> client().pageAttachments("111"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Confluence returned an attachment without an id");
    }

    @Test
    void pageAttachments_shouldListCurrentAttachmentsOldestFirst_withTheirListedFields() {
        confluence.stubFor(get(urlPathEqualTo(ATTACHMENTS)).withQueryParam("limit", equalTo("50"))
                .withQueryParam("status", equalTo("current")).withQueryParam("sort", equalTo("created-date"))
                .willReturn(okJson("""
                        {"results": [{"id": "att-1", "title": "guide.pdf", "mediaType": "application/pdf", "fileSize": 2048,
                                      "version": {"number": 3}, "downloadLink": "/download/attachments/111/guide.pdf?version=3"}],
                         "_links": {}}""")));

        assertThat(client().pageAttachments("111")).containsExactly(new ConfluenceAttachment("att-1", "guide.pdf", "application/pdf",
                2048L, 3, "/download/attachments/111/guide.pdf?version=3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/download/attachments/111/guide.pdf?version=2", "/wiki/download/attachments/111/guide.pdf?version=2"})
    void downloadAttachment_shouldResolveTheLinkAgainstTheWikiPath_withTheCredentials(String downloadLink) {
        confluence.stubFor(get(urlEqualTo("/wiki/download/attachments/111/guide.pdf?version=2")).willReturn(ok("file bytes")));

        assertThat(client().downloadAttachment(downloadLink, 1_000)).asString().isEqualTo("file bytes");
        confluence.verify(getRequestedFor(urlEqualTo("/wiki/download/attachments/111/guide.pdf?version=2"))
                .withHeader("Authorization", equalTo(BASIC_USER_TOKEN)));
    }

    @Test
    void downloadAttachment_shouldFollowARedirectToAnotherOriginWithoutTheCredentials() {
        var otherOrigin = "http://127.0.0.1:%d/media/guide.pdf".formatted(confluence.port());
        confluence.stubFor(get(urlEqualTo("/wiki/download/attachments/111/guide.pdf")).willReturn(temporaryRedirect(otherOrigin)));
        confluence.stubFor(get(urlEqualTo("/media/guide.pdf")).willReturn(ok("file bytes")));

        assertThat(client().downloadAttachment("/download/attachments/111/guide.pdf", 1_000)).asString().isEqualTo("file bytes");
        confluence.verify(getRequestedFor(urlEqualTo("/media/guide.pdf")).withoutHeader("Authorization"));
    }

    @Test
    void downloadAttachment_shouldRepeatARetryableStatus_andReadAtMostTheGivenBytes() {
        confluence.stubFor(get(urlEqualTo("/wiki/file")).inScenario(FLAKY).whenScenarioStateIs(STARTED).willReturn(status(502))
                .willSetStateTo("failed"));
        confluence.stubFor(get(urlEqualTo("/wiki/file")).inScenario(FLAKY).whenScenarioStateIs("failed").willReturn(ok("0123456789")));

        assertThat(client().downloadAttachment("/file", 4)).asString().isEqualTo("0123");
        confluence.verify(2, getRequestedFor(urlEqualTo("/wiki/file")));
    }

    @Test
    void downloadAttachment_shouldFailWithoutACall_whenNoAttemptIsConfigured() {
        when(confluenceSettings.maxRetries()).thenReturn(-1);

        assertThatThrownBy(() -> client().downloadAttachment("/file", 4))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Attachment download failed after -1 attempts.");
        confluence.verify(0, anyRequestedFor(anyUrl()));
    }

    private void stubFailuresThenPage(int failures, ResponseDefinitionBuilder failure) {
        for (int index = 0; index < failures; index++) {
            var state = index == 0 ? STARTED : "failed %d".formatted(index);
            confluence.stubFor(get(urlPathEqualTo(PAGE)).inScenario(FLAKY).whenScenarioStateIs(state).willReturn(failure)
                    .willSetStateTo("failed %d".formatted(index + 1)));
        }
        confluence.stubFor(get(urlPathEqualTo(PAGE)).inScenario(FLAKY).whenScenarioStateIs("failed %d".formatted(failures))
                .willReturn(okJson("{\"id\": \"111\"}")));
    }
}
