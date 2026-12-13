// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.quaia.core.a2a.AgentExecutionResource;

import org.quaia.core.a2a.client.PinnedTlsClients;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AbstractServerTest {

    private static final String AGENT_CARD_PATH = "/.well-known/agent-card.json";
    private static final String TOKEN = "s3cr3t-token";
    private static final String SOURCE_PATH = "/source";
    private static final String SOURCE_URL = "https://github.com/partarstu/agentic-qa-framework";
    private static final String AGENT_NAME = "Test Agent";
    private static final int TEXT_LIMIT_BYTES = 10_000_000;

    private final AgentExecutionResource resource = mock(AgentExecutionResource.class);
    private Javalin runningServer;
    private @Nullable String tlsCertificate;
    private @Nullable String tlsKey;

    @AfterEach
    void tearDown() {
        if (runningServer != null) {
            runningServer.stop();
            runningServer = null;
        }
    }

    @Test
    void start_shouldInitializeAndStartServer() {
        var resource = mock(AgentExecutionResource.class);
        var config = mock(AgentConfig.class);
        when(config.getStartPort()).thenReturn(8080);
        when(config.getHost()).thenReturn("localhost");

        AbstractServer server = new AbstractServer(resource, config);

        Javalin mockJavalin = mock(Javalin.class);
        when(mockJavalin.start(anyString(), anyInt())).thenReturn(mockJavalin);

        try (MockedStatic<Javalin> mockedJavalin = mockStatic(Javalin.class)) {
            mockedJavalin.when(() -> Javalin.create(any())).thenReturn(mockJavalin);

            server.start();

            mockedJavalin.verify(() -> Javalin.create(any()));
            verify(mockJavalin).start(anyString(), anyInt());
        }
    }

    @Test
    void mainEndpoint_shouldReturn401_whenTokenConfiguredButRequestUnauthenticated() throws Exception {
        int port = startServerWithToken(Optional.of(TOKEN));

        HttpResponse<String> response = send("POST", mainUrl(port), null);

        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void mainEndpoint_shouldReturn401_whenTokenWrong() throws Exception {
        int port = startServerWithToken(Optional.of(TOKEN));

        HttpResponse<String> response = send("POST", mainUrl(port), "Bearer nope");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).isEqualTo("Unauthorized");
    }

    @Test
    void mainEndpoint_shouldReturn200_whenTokenCorrect() throws Exception {
        int port = startServerWithToken(Optional.of(TOKEN));

        HttpResponse<String> response = send("POST", mainUrl(port), "Bearer " + TOKEN);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void agentCard_shouldBeReachable_withoutToken_whenTokenConfigured() throws Exception {
        int port = startServerWithToken(Optional.of(TOKEN));

        HttpResponse<String> response = send("GET", "http://localhost:" + port + AGENT_CARD_PATH, null);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void mainEndpoint_shouldBeReachable_whenNoTokenConfigured() throws Exception {
        int port = startServerWithToken(Optional.empty());

        HttpResponse<String> response = send("POST", mainUrl(port), null);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void sourceOffer_shouldNameTheAgentLicenceAndSource_whenSourceUrlConfigured() throws Exception {
        int port = startServer(null, SOURCE_URL);

        HttpResponse<String> response = send("GET", "http://localhost:" + port + SOURCE_PATH, null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(new ObjectMapper().readTree(response.body())).isEqualTo(new ObjectMapper().createObjectNode()
                .put("name", AGENT_NAME)
                .put("copyright", "Copyright (C) 2025-2026 Taras Paruta")
                .put("license", "AGPL-3.0-only")
                .put("licenseUrl", "https://www.gnu.org/licenses/agpl-3.0.html")
                .put("sourceUrl", SOURCE_URL));
    }

    @Test
    void sourceOffer_shouldBeReachableWithoutToken_whenTokenConfigured() throws Exception {
        int port = startServer(TOKEN, SOURCE_URL);

        HttpResponse<String> response = send("GET", "http://localhost:" + port + SOURCE_PATH, null);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void sourceOffer_shouldNotExist_whenNoSourceUrlConfigured() throws Exception {
        int port = startServer(null, null);

        HttpResponse<String> response = send("GET", "http://localhost:" + port + SOURCE_PATH, null);

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    void mainEndpoint_shouldReadABodyOfUpToTenMegabytes_andRefuseALargerOneWith413() throws Exception {
        doAnswer(invocation -> {
            Context context = invocation.getArgument(0);
            context.result(String.valueOf(context.bodyAsBytes().length));
            return null;
        }).when(resource).handle(any(Context.class));
        int port = startServer(null, null);

        var read = post(port, "a".repeat(TEXT_LIMIT_BYTES));
        var refused = post(port, "a".repeat(TEXT_LIMIT_BYTES + 1));

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(String.valueOf(TEXT_LIMIT_BYTES));
        assertThat(refused.statusCode()).isEqualTo(413);
        assertThat(refused.body()).isEqualTo("Content Too Large");
    }

    @Test
    void mainEndpoint_shouldServeOnlyTls13_withNoPlainHttpListener_whenTlsConfigured() throws Exception {
        int port = startServerWithTls(TlsIdentityTest.pem("server.crt"), TlsIdentityTest.pem("server.key"));
        var cardUrl = "https://127.0.0.1:%d%s".formatted(port, AGENT_CARD_PATH);

        try (var pinned = new PinnedTlsClients(TlsIdentityTest.pem("server.crt"), Set.of("127.0.0.1")).apply(cardUrl)) {
            var response = pinned.send(HttpRequest.newBuilder(URI.create(cardUrl)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
        }
        assertThatThrownBy(() -> send("GET", "http://127.0.0.1:%d%s".formatted(port, AGENT_CARD_PATH), null))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> tls12Client(TlsIdentityTest.pem("server.crt")).send(HttpRequest.newBuilder(URI.create(cardUrl)).GET()
                .build(), HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
    }

    @Test
    void start_shouldRefuse_aCertificateWithoutItsKey() throws Exception {
        assertThatThrownBy(() -> startServerWithTls(TlsIdentityTest.pem("server.crt"), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("AGENT_TLS_CERT").hasMessageContaining("AGENT_TLS_KEY");
    }

    @Test
    void start_shouldRefuse_anExpiredCertificate() throws Exception {
        assertThatThrownBy(() -> startServerWithTls(TlsIdentityTest.pem("expired.crt"), TlsIdentityTest.pem("expired.key")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("validity");
    }

    private int startServerWithTls(String certificate, @Nullable String key) throws IOException {
        tlsCertificate = certificate;
        tlsKey = key;
        return startServer(null, null);
    }

    private static HttpClient tls12Client(String certificatePem) throws Exception {
        var keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
        keyStore.load(null, null);
        keyStore.setCertificateEntry("server", CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificatePem.getBytes(StandardCharsets.US_ASCII))));
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keyStore);
        var context = SSLContext.getInstance("TLSv1.2");
        context.init(null, trust.getTrustManagers(), null);
        var parameters = new SSLParameters();
        parameters.setProtocols(new String[]{"TLSv1.2"});
        return HttpClient.newBuilder().sslContext(context).sslParameters(parameters).build();
    }

    private int startServer(@Nullable String token, @Nullable String sourceUrl) throws IOException {
        int port = findFreePort();
        when(resource.agentCard()).thenReturn(AgentCard.builder()
                .name(AGENT_NAME)
                .description("description")
                .version("1.0.0")
                .capabilities(AgentCapabilities.builder().build())
                .defaultInputModes(List.of("text"))
                .defaultOutputModes(List.of("text"))
                .skills(List.of())
                .supportedInterfaces(List.of())
                .build());
        var config = mock(AgentConfig.class);
        when(config.getStartPort()).thenReturn(port);
        when(config.getHost()).thenReturn("localhost");
        when(config.getAuthToken()).thenReturn(Optional.ofNullable(token));
        when(config.getSourceUrl()).thenReturn(Optional.ofNullable(sourceUrl));
        when(config.getTlsCert()).thenReturn(Optional.ofNullable(tlsCertificate));
        when(config.getTlsKey()).thenReturn(Optional.ofNullable(tlsKey));

        runningServer = new AbstractServer(resource, config).start();
        return port;
    }

    private int startServerWithToken(Optional<String> token) throws IOException {
        return startServer(token.orElse(null), null);
    }

    private static String mainUrl(int port) {
        return "http://localhost:" + port + "/";
    }

    private static HttpResponse<String> send(String method, String url, String authHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.GET();
        }
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(mainUrl(port))).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
