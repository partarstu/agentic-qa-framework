// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import io.avaje.inject.BeanScope;
import io.javalin.Javalin;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.MetadataRecords;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Acquired;
import org.quaia.core.clients.vector.sync.SyncLockStore.LockState.Held;
import org.quaia.core.clients.vector.sync.SyncLockStore;
import org.quaia.core.clients.vector.sync.SyncScope;
import org.quaia.core.integration.ConfluenceDouble;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.quaia.core.integration.DocumentConversionDouble;
import org.quaia.core.integration.EmbeddingServiceDouble;
import org.quaia.core.integration.GraphDouble;
import org.quaia.core.integration.JiraRestDouble;
import org.quaia.core.integration.QdrantDouble;
import org.quaia.core.integration.SmokeSeed;
import org.quaia.core.integration.WireMockDouble;
import org.quaia.core.integration.ZephyrDouble;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.TestCli;
import org.quaia.rag.sync.RagSyncRoutes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.quaia.core.TestAgentConfigs.environment;
import static org.quaia.core.integration.SmokeSeed.attachment;
import static org.quaia.core.integration.SmokeSeed.page;
import static org.quaia.core.integration.SmokeSeed.resource;

/**
 * The local sync service started from its real bean scope with the stack's settings, against the doubles of Qdrant, the embedding
 * service, the document conversion service, Jira, Zephyr, Confluence and Graph, seeded as the stand-ins of the QuAIA e2e stack are.
 */
final class RagSyncStack implements AutoCloseable {
    static final String API_KEY = "smoke-internal-key";
    static final String PROJECT_KEY = SmokeSeed.PROJECT_KEY;
    static final String STORY_KEY = SmokeSeed.STORY_KEY;
    static final String CLOSED_ISSUE_KEY = SmokeSeed.CLOSED_ISSUE_KEY;
    static final String SPACE_KEY = SmokeSeed.SPACE_KEY;
    static final String RENAME_SPACE_KEY = "RENAMEDOC";
    static final String RENAME_PAGE_ID = "7707";
    static final String PAGE_TITLE = SmokeSeed.PAGE_TITLE;
    static final String DRIVE_ID = SmokeSeed.DRIVE_ID;
    static final String SHAREPOINT_FILE_NAME = SmokeSeed.SHAREPOINT_FILE_NAME;
    static final String TENANT = "smoke-tenant";
    static final String TICKETS_COLLECTION = "jira_issues";
    static final String DOCUMENTS_COLLECTION = "confluence_documents";
    static final String SHAREPOINT_COLLECTION = "sharepoint_documents";
    static final String TEST_CASES_COLLECTION = "test_cases";
    static final String METADATA_COLLECTION = "rag_metadata";
    static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration SYNC_TIMEOUT = Duration.ofSeconds(10);
    private static final byte[] NOTES = "Notes that outlive every rename.".getBytes(UTF_8);
    private static final String WORKSHEET = "## Sheet %d: %s\n\n| Row | A | B |\n|-----|---|---|\n| 1 | %s | %d |";

    final QdrantDouble qdrant = new QdrantDouble();
    final EmbeddingServiceDouble embeddingService = new EmbeddingServiceDouble();
    final DocumentConversionDouble documentConversion = new DocumentConversionDouble();
    final JiraRestDouble jira = new JiraRestDouble();
    final ZephyrDouble zephyr = new ZephyrDouble();
    final ConfluenceDouble confluence = new ConfluenceDouble();
    final GraphDouble graph = new GraphDouble(DRIVE_ID);
    private final HttpClient http = HttpClient.newHttpClient();
    private final RagSyncConfig config;
    private final BeanScope scope;
    private final Javalin service;
    private final String serviceUrl;
    private int renamePageVersion = 1;

    /** A sync service's answer: its status and its JSON body. */
    record Answer(int status, JsonNode body) {
    }

    RagSyncStack() {
        this(Map.of());
    }

    /** The stack with the service's settings overridden by the given ones. */
    RagSyncStack(Map<String, String> settings) {
        jira.answerSearches(SmokeSeed.jiraIssues());
        SmokeSeed.storeTestCases(zephyr);
        seedConfluence();
        SmokeSeed.seedDrive(graph);
        documentConversion.answerMarkdown(convertedWorkbook());
        var port = freePort();
        var environment = new HashMap<>(Map.ofEntries(
                Map.entry("PORT", String.valueOf(port)),
                Map.entry("AGENT_HOST", "localhost"),
                Map.entry("INTERNAL_SERVICE_API_KEY", API_KEY),
                Map.entry("QDRANT_URL", qdrant.baseUrl()),
                Map.entry("EMBEDDING_SERVICE_URL", embeddingService.baseUrl()),
                Map.entry("DOCUMENT_CONVERSION_SERVICE_URL", documentConversion.baseUrl()),
                Map.entry("JIRA_URL", jira.baseUrl()),
                Map.entry("JIRA_USERNAME", "smoke"),
                Map.entry("JIRA_API_TOKEN", "jira-token"),
                Map.entry("TEST_MANAGEMENT_SYSTEM", "zephyr"),
                Map.entry("ZEPHYR_BASE_URL", zephyr.baseUrl()),
                Map.entry("ZEPHYR_API_TOKEN", "zephyr-token"),
                Map.entry("CONFLUENCE_URL", confluence.baseUrl()),
                Map.entry("CONFLUENCE_USERNAME", "smoke"),
                Map.entry("CONFLUENCE_API_TOKEN", "confluence-token"),
                Map.entry("SHAREPOINT_TENANT_ID", TENANT),
                Map.entry("SHAREPOINT_CLIENT_ID", "smoke-client"),
                Map.entry("SHAREPOINT_CLIENT_SECRET", "smoke-secret"),
                Map.entry("SHAREPOINT_AUTHORITY_URL", graph.baseUrl()),
                Map.entry("SHAREPOINT_GRAPH_BASE_URL", graph.baseUrl())));
        environment.putAll(settings);
        config = new RagSyncConfig(environment(environment));
        scope = BeanScope.builder().bean(RagSyncConfig.class, config).bean(AgentConfig.class, config).build();
        service = scope.get(RagSyncRoutes.class).start("localhost", port);
        serviceUrl = "http://localhost:%d".formatted(port);
    }

    /** Posts the request to the source's sync route with the internal-service key, as the orchestrator does, and waits for its answer. */
    Answer sync(String source, Map<String, Object> request) {
        try {
            var call = HttpRequest.newBuilder(URI.create("%s/sync/%s".formatted(serviceUrl, source)))
                    .header("X-API-Key", API_KEY)
                    .header("Content-Type", "application/json")
                    .timeout(SYNC_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                    .build();
            var response = http.send(call, BodyHandlers.ofString());
            return new Answer(response.statusCode(), JSON.readTree(response.body()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The sync request was interrupted", e);
        }
    }

    /** Acquires the scope's lock as the orchestrator does before it calls the service, and returns the holder's token. */
    String acquireLock(String source, String scopeId) {
        var locks = new SyncLockStore(scope.get(MetadataRecords.class), config.ragSync().lockTtl(), config.ragSync().startAllowance());
        return switch (locks.acquire(new SyncScope(source, scopeId))) {
            case Acquired(var lock) -> Objects.requireNonNull(lock.holderToken());
            case Held _ -> throw new IllegalStateException("The scope %s:%s is locked already".formatted(source, scopeId));
        };
    }

    /** Runs the command-line runner of the job with the arguments against the stack and returns its exit code. */
    int runCli(String... arguments) {
        return TestCli.execute(scope, arguments);
    }

    /** The payloads of the points stored in the collection, none while it does not exist. */
    List<JsonNode> payloads(String collection) {
        if (!qdrant.collections().contains(collection)) {
            return List.of();
        }
        return qdrant.points(collection).stream().map(point -> point.path("payload")).toList();
    }

    /** Renames the page of the rename space, a new version, and its text attachment, which keeps its version. */
    void renameInRenameSpace(String pageTitle, String attachmentName) {
        renamePageVersion++;
        confluence.putPage(renamePage(pageTitle, renamePageVersion));
        confluence.putAttachments(RENAME_PAGE_ID, renameAttachments(attachmentName));
        confluence.serveDownload(attachmentName, NOTES, "text/plain");
    }

    /** The names of the object's fields, in their order. */
    static List<String> fieldNamesOf(JsonNode object) {
        return ImmutableList.copyOf(object.fieldNames());
    }

    @Override
    public void close() {
        service.stop();
        scope.close();
        http.close();
        Stream.of(qdrant, embeddingService, documentConversion, jira, zephyr, confluence, graph).forEach(WireMockDouble::close);
    }

    private void seedConfluence() {
        SmokeSeed.seedDocumentation(confluence);
        confluence.addSpace(RENAME_SPACE_KEY, "9002");
        confluence.putPage(renamePage("Rename Candidate", renamePageVersion));
        confluence.putAttachments(RENAME_PAGE_ID, renameAttachments("notes.txt"));
        confluence.serveDownload("notes.txt", NOTES, "text/plain");
        confluence.serveDownload("limits.xls", resource("limits.xls"), "application/vnd.ms-excel");
    }

    private static JsonNode renamePage(String title, int version) {
        return page(RENAME_PAGE_ID, title, "9002", version, "<h2>Section</h2><p>Stable page text.</p>",
                "/spaces/RENAMEDOC/pages/7707/%s".formatted(title.replace(' ', '+')));
    }

    private static List<JsonNode> renameAttachments(String notesName) {
        return List.of(attachment("att-3", notesName, RENAME_PAGE_ID, "text/plain", NOTES.length),
                attachment("att-4", "limits.xls", RENAME_PAGE_ID, "application/vnd.ms-excel", resource("limits.xls").length));
    }

    /** The worksheets the conversion service makes of the legacy workbook {@code limits.xls}, with the cells' full texts. */
    private static MarkdownAnswer convertedWorkbook() {
        return new MarkdownAnswer(List.of(
                new Sheet("Limits", WORKSHEET.formatted(1, "Limits", "Reset requests allowed per hour for one account", 3)),
                new Sheet("Windows", WORKSHEET.formatted(2, "Windows", "Reset link validity window in minutes", 60))),
                2);
    }

    private static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
