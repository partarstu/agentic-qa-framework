// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quaia.core.integration.ConfluenceDouble;
import org.quaia.core.integration.GraphDouble;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class RetrievalCorpusTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] SPEC = "spec v2 content".getBytes(UTF_8);
    private static final byte[] GLOSSARY = "glossary".getBytes(UTF_8);
    private static final byte[] NOTES = "Notes that outlive every rename.".getBytes(UTF_8);
    private static final String CONFLUENCE_METADATA = """
            {"spaces": {"HARNESSDOC": "9001", "RENAMEDOC": "9002"},
             "pages": {"7707": {"id": "7707", "status": "current", "title": "Rename Candidate", "spaceId": "9002",
                                "version": {"number": 1}, "body": {"storage": {"representation": "storage", "value": "<p>Stable</p>"}},
                                "_links": {"webui": "/spaces/RENAMEDOC/pages/7707"}}},
             "attachments": {"7707": [{"id": "att-3", "status": "current", "title": "notes.txt", "pageId": "7707",
                                       "mediaType": "text/plain", "fileSize": 32, "version": {"number": 1},
                                       "downloadLink": "/download/notes.txt"}]}}""";

    @TempDir
    private Path directory;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();

    @BeforeEach
    void writeCorpus() throws IOException {
        write("corpus/sharepoint/Specs/FEH_Payments_Spec_v2.pdf", SPEC);
        write("corpus/sharepoint/FEH_Glossary.md", GLOSSARY);
        write("corpus/confluence/confluence.json", CONFLUENCE_METADATA.getBytes(UTF_8));
        write("corpus/confluence/attachments/7707/notes.txt", NOTES);
        Files.writeString(directory.resolve(RetrievalCorpus.CHECKSUM_FILE), """
                %s *corpus/sharepoint/Specs/FEH_Payments_Spec_v2.pdf
                %s  corpus/sharepoint/FEH_Glossary.md

                %s *corpus/confluence/confluence.json
                %s *corpus/confluence/attachments/7707/notes.txt
                """.formatted(sha256(SPEC), sha256(GLOSSARY), sha256(CONFLUENCE_METADATA.getBytes(UTF_8)), sha256(NOTES)), UTF_8);
    }

    @Test
    void differences_shouldBeEmpty_whenEveryFileMatchesItsChecksumInTextOrBinaryModeLines() {
        assertThat(corpus().differences()).isEmpty();
    }

    @Test
    void differences_shouldNameAChangedAMissingAndAnExtraFileApart() throws IOException {
        write("corpus/sharepoint/FEH_Glossary.md", "changed".getBytes(UTF_8));
        Files.delete(directory.resolve("corpus/confluence/attachments/7707/notes.txt"));
        write("corpus/sharepoint/Extra.txt", "extra".getBytes(UTF_8));

        assertThat(corpus().differences()).containsExactly("changed: corpus/sharepoint/FEH_Glossary.md",
                "missing: corpus/confluence/attachments/7707/notes.txt", "extra: corpus/sharepoint/Extra.txt");
    }

    @Test
    void differences_shouldBeEmpty_forTheStoredCorpusOfTheCheck() throws URISyntaxException {
        var stored = Path.of(RetrievalCorpusTest.class.getResource("/retrieval_check").toURI());

        assertThat(new RetrievalCorpus(stored).differences()).isEmpty();
        assertThat(new RetrievalCorpus(stored).spaceKeys()).containsExactly("HARNESSDOC", "RENAMEDOC");
    }

    @Test
    void spaceKeys_shouldListTheStoredSpacesSorted() {
        assertThat(corpus().spaceKeys()).containsExactly("HARNESSDOC", "RENAMEDOC");
    }

    @Test
    void serveDrive_shouldListTheRootEveryFolderAndEveryFileWithTheirParents_andServeEachFilesContent() throws Exception {
        try (var graph = new GraphDouble(RetrievalCorpus.DRIVE_ID)) {
            corpus().serveDrive(graph);

            var items = get("%s/drives/%s/root/delta".formatted(graph.baseUrl(), RetrievalCorpus.DRIVE_ID)).path("value");
            var specFolder = RetrievalCorpus.itemId("folder", "Specs");
            var spec = RetrievalCorpus.itemId("file", "Specs/FEH_Payments_Spec_v2.pdf");
            assertThat(items).extracting(item -> item.path("name").asText())
                    .containsExactly("root", "FEH_Glossary.md", "Specs", "FEH_Payments_Spec_v2.pdf");
            assertThat(items.get(0).has("root")).isTrue();
            assertThat(items.get(0).path("parentReference").path("driveId").asText()).isEqualTo(RetrievalCorpus.DRIVE_ID);
            assertThat(items.get(2).path("id").asText()).isEqualTo(specFolder);
            assertThat(items.get(2).path("parentReference").path("id").asText()).isEqualTo("root");
            var specItem = items.get(3);
            assertThat(specItem.path("id").asText()).isEqualTo(spec);
            assertThat(specItem.path("parentReference").path("id").asText()).isEqualTo(specFolder);
            assertThat(specItem.path("file").path("mimeType").asText()).isEqualTo("application/pdf");
            assertThat(specItem.has("folder")).isFalse();
            assertThat(specItem.path("size").asInt()).isEqualTo(SPEC.length);
            var contentTag = sha256(SPEC).substring(0, 16);
            assertThat(specItem.path("cTag").asText()).isEqualTo("\"c:{%s},%s\"".formatted(spec, contentTag));
            assertThat(specItem.path("eTag").asText()).isEqualTo("\"{%s},%s\"".formatted(spec, contentTag));
            var content = "%s/drives/%s/items/%s/content".formatted(graph.baseUrl(), RetrievalCorpus.DRIVE_ID, spec);
            assertThat(getBytes(content)).isEqualTo(SPEC);
        }
    }

    @Test
    void serveSpaces_shouldAddEverySpacePageAndAttachment_andServeEachDownload() throws Exception {
        try (var confluence = new ConfluenceDouble()) {
            corpus().serveSpaces(confluence);

            var wiki = "%s/wiki/api/v2".formatted(confluence.baseUrl());
            assertThat(get("%s/spaces?keys=RENAMEDOC".formatted(wiki)).path("results").get(0).path("id").asText()).isEqualTo("9002");
            assertThat(get("%s/pages/7707".formatted(wiki)).path("body").path("storage").path("value").asText()).isEqualTo("<p>Stable</p>");
            assertThat(get("%s/pages/7707/attachments".formatted(wiki)).path("results").get(0).path("title").asText())
                    .isEqualTo("notes.txt");
            assertThat(getBytes("%s/wiki/download/notes.txt".formatted(confluence.baseUrl()))).isEqualTo(NOTES);
        }
    }

    @Test
    void copied_shouldServeTheDriveOncePerCopyInAFolderOfItsOwn_andTheSpacesOnce(@TempDir Path target) throws Exception {
        var copy = RetrievalCorpus.copied(directory, target, 2);

        try (var graph = new GraphDouble(RetrievalCorpus.DRIVE_ID); var confluence = new ConfluenceDouble()) {
            copy.serveDrive(graph);
            copy.serveSpaces(confluence);

            var items = get("%s/drives/%s/root/delta".formatted(graph.baseUrl(), RetrievalCorpus.DRIVE_ID)).path("value");
            assertThat(items).extracting(item -> item.path("name").asText()).containsExactly("root", "copy-001", "FEH_Glossary.md",
                    "Specs", "FEH_Payments_Spec_v2.pdf", "copy-002", "FEH_Glossary.md", "Specs", "FEH_Payments_Spec_v2.pdf");
            var secondSpec = RetrievalCorpus.itemId("file", "copy-002/Specs/FEH_Payments_Spec_v2.pdf");
            assertThat(getBytes("%s/drives/%s/items/%s/content".formatted(graph.baseUrl(), RetrievalCorpus.DRIVE_ID, secondSpec)))
                    .isEqualTo(SPEC);
            assertThat(copy.spaceKeys()).containsExactly("HARNESSDOC", "RENAMEDOC");
            assertThat(getBytes("%s/wiki/download/notes.txt".formatted(confluence.baseUrl()))).isEqualTo(NOTES);
        }
    }

    @Test
    void itemId_shouldBeTheKindAndTheFirstSixteenHexDigitsOfThePathsSha256_soThatItIsStableAcrossIndexings() {
        assertThat(RetrievalCorpus.itemId("file", "Specs/FEH_Payments_Spec_v2.pdf")).isEqualTo("file-41aa12c84af650f8");
        assertThat(RetrievalCorpus.itemId("folder", "Specs")).isEqualTo("folder-e1f44367527cdf10");
    }

    @Test
    void mediaType_shouldComeFromTheFixedTableByTheExtensionInAnyCase_andBeAnOctetStreamOtherwise() {
        assertThat(List.of("a.PDF", "b.docx", "c.xls", "d.md", "e.zip", "f.bin", "no-extension"))
                .extracting(RetrievalCorpus::mediaType)
                .containsExactly("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "application/vnd.ms-excel", "text/markdown", "application/zip", "application/octet-stream",
                        "application/octet-stream");
    }

    private RetrievalCorpus corpus() {
        return new RetrievalCorpus(directory);
    }

    private void write(String path, byte[] content) throws IOException {
        var file = directory.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    private JsonNode get(String url) throws IOException, InterruptedException {
        return JSON.readTree(http.send(HttpRequest.newBuilder(URI.create(url)).build(), BodyHandlers.ofString()).body());
    }

    private byte[] getBytes(String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), BodyHandlers.ofByteArray()).body();
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
