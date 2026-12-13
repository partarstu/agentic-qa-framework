// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.integration.ConfluenceDouble;
import org.quaia.core.integration.GraphDouble;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

import static com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * The retrieval check's corpus: the SharePoint drive and the Confluence spaces stored under one directory beside their checksum file,
 * verified byte for byte and served by the Graph and Confluence doubles as the systems the sync job reads.
 */
public final class RetrievalCorpus {
    public static final String DRIVE_ID ="b!MJlnBadrjUyxxeTJk_mjfpN2rcvOfipGs2Wx8cD1Le0CRkU-ckWzRLQnPaGRQPDp";
    static final String CORPUS_DIRECTORY = "corpus";
    static final String CHECKSUM_FILE = "corpus.sha256";
    private static final String SHAREPOINT_DIRECTORY = "sharepoint";
    private static final String CONFLUENCE_DIRECTORY = "confluence";
    private static final String CONFLUENCE_METADATA = "confluence.json";
    private static final String ATTACHMENTS_DIRECTORY = "attachments";
    private static final String ROOT_ID = "root";
    private static final int ITEM_ID_HEX_LENGTH = 16;
    private static final String OCTET_STREAM = "application/octet-stream";
    // Fixed here, so that an item's media type never depends on the host's type table.
    private static final Map<String, String> MEDIA_TYPES = Map.ofEntries(
            Map.entry("csv", "text/csv"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("md", "text/markdown"),
            Map.entry("odt", "application/vnd.oasis.opendocument.text"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("png", "image/png"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("rtf", "application/rtf"),
            Map.entry("txt", "text/plain"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("zip", "application/zip"));
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path directory;

    /** @param directory the directory that holds the corpus directory and its checksum file */
    public RetrievalCorpus(@NotNull Path directory) {
        this.directory = directory;
    }

    /** A corpus in the target directory with the source's Confluence spaces and its drive the given times, each copy in a folder. */
    public static @NotNull RetrievalCorpus copied(@NotNull Path source, @NotNull Path target, int driveCopies) {
        var corpus = source.resolve(CORPUS_DIRECTORY);
        var copy = target.resolve(CORPUS_DIRECTORY);
        copyTree(corpus.resolve(CONFLUENCE_DIRECTORY), copy.resolve(CONFLUENCE_DIRECTORY));
        for (var index = 1; index <= driveCopies; index++) {
            copyTree(corpus.resolve(SHAREPOINT_DIRECTORY), copy.resolve(SHAREPOINT_DIRECTORY).resolve("copy-%03d".formatted(index)));
        }
        return new RetrievalCorpus(target);
    }

    /** The files that differ from the checksum file, in its form {@code changed|missing|extra: corpus/<path>}; empty when none does. */
    @NotNull List<String> differences() {
        var expected = checksums();
        var actual = corpusFiles();
        var differences = new ArrayList<String>();
        for (var entry : expected.entrySet()) {
            var content = actual.get(entry.getKey());
            if (content == null) {
                differences.add("missing: %s".formatted(entry.getKey()));
            } else if (!sha256(content).equals(entry.getValue())) {
                differences.add("changed: %s".formatted(entry.getKey()));
            }
        }
        for (var path : actual.keySet()) {
            if (!expected.containsKey(path)) {
                differences.add("extra: %s".formatted(path));
            }
        }
        return List.copyOf(differences);
    }

    /** The keys of the stored Confluence spaces, sorted. */
    public @NotNull List<String> spaceKeys() {
        return List.copyOf(new TreeSet<>(ImmutableList.copyOf(confluenceMetadata().path("spaces").fieldNames())));
    }

    /** Lists the drive's root, every folder and every file as a delta enumeration does, and serves each file's content. */
    public void serveDrive(@NotNull GraphDouble graph) {
        var root = directory.resolve(CORPUS_DIRECTORY).resolve(SHAREPOINT_DIRECTORY);
        var items = new ArrayList<JsonNode>();
        items.add(rootItem());
        for (var entry : sortedEntries(root)) {
            var relative = relativePath(root, entry);
            var parentId = entry.getParent().equals(root) ? ROOT_ID : itemId("folder", relativePath(root, entry.getParent()));
            if (Files.isDirectory(entry)) {
                items.add(item(itemId("folder", relative), entry.getFileName().toString(), parentId));
                continue;
            }
            var content = readBytes(entry);
            var itemId = itemId("file", relative);
            var contentTag = sha256(content).substring(0, ITEM_ID_HEX_LENGTH);
            var file = item(itemId, entry.getFileName().toString(), parentId);
            file.remove("folder");
            file.set("file", instance.objectNode().put("mimeType", mediaType(entry.getFileName().toString())));
            file.put("size", content.length).put("cTag", "\"c:{%s},%s\"".formatted(itemId, contentTag))
                    .put("eTag", "\"{%s},%s\"".formatted(itemId, contentTag));
            items.add(file);
            graph.serveContent(itemId, content);
        }
        graph.listItems(items);
    }

    /** Adds the stored spaces with their pages and attachments, and serves every attachment's download. */
    public void serveSpaces(@NotNull ConfluenceDouble confluence) {
        var metadata = confluenceMetadata();
        for (var space : metadata.path("spaces").properties()) {
            confluence.addSpace(space.getKey(), space.getValue().asText());
        }
        for (var page : metadata.path("pages")) {
            confluence.putPage(page);
        }
        var attachmentsDirectory = directory.resolve(CORPUS_DIRECTORY).resolve(CONFLUENCE_DIRECTORY).resolve(ATTACHMENTS_DIRECTORY);
        for (var page : metadata.path("attachments").properties()) {
            var attachments = ImmutableList.copyOf(page.getValue().elements());
            confluence.putAttachments(page.getKey(), attachments);
            for (var attachment : attachments) {
                var title = attachment.path("title").asText();
                confluence.serveDownload(title, readBytes(attachmentsDirectory.resolve(page.getKey()).resolve(title)),
                        attachment.path("mediaType").asText(OCTET_STREAM));
            }
        }
    }

    static @NotNull String mediaType(@NotNull String fileName) {
        var dot = fileName.lastIndexOf('.');
        return dot < 0 ? OCTET_STREAM : MEDIA_TYPES.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT), OCTET_STREAM);
    }

    // A stable id per path, so that the stored point ids stay the same from one indexing to the next.
    static @NotNull String itemId(@NotNull String kind, @NotNull String relativePath) {
        return "%s-%s".formatted(kind, sha256(relativePath.getBytes(UTF_8)).substring(0, ITEM_ID_HEX_LENGTH));
    }

    private Map<String, String> checksums() {
        var checksums = new LinkedHashMap<String, String>();
        for (var line : readLines(directory.resolve(CHECKSUM_FILE))) {
            if (line.isBlank()) {
                continue;
            }
            var fields = line.strip().split("\\s+", 2);
            if (fields.length != 2) {
                throw new IllegalStateException("A line of %s has no path: %s".formatted(CHECKSUM_FILE, line));
            }
            checksums.put(fields[1].startsWith("*") ? fields[1].substring(1) : fields[1], fields[0]);
        }
        return checksums;
    }

    private Map<String, byte[]> corpusFiles() {
        var files = new LinkedHashMap<String, byte[]>();
        for (var entry : sortedEntries(directory.resolve(CORPUS_DIRECTORY))) {
            if (Files.isRegularFile(entry)) {
                files.put(relativePath(directory, entry), readBytes(entry));
            }
        }
        return files;
    }

    private JsonNode confluenceMetadata() {
        var file = directory.resolve(CORPUS_DIRECTORY).resolve(CONFLUENCE_DIRECTORY).resolve(CONFLUENCE_METADATA);
        try {
            return JSON.readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("The Confluence metadata %s could not be read".formatted(file), e);
        }
    }

    private static ObjectNode rootItem() {
        var root = instance.objectNode().put("id", ROOT_ID).put("name", ROOT_ID);
        root.set("root", instance.objectNode());
        root.set("folder", instance.objectNode().put("childCount", 0));
        root.set("parentReference", instance.objectNode().put("driveId", DRIVE_ID));
        return root;
    }

    private static ObjectNode item(String id, String name, String parentId) {
        var item = instance.objectNode().put("id", id).put("name", name);
        item.set("folder", instance.objectNode().put("childCount", 0));
        item.set("parentReference", instance.objectNode().put("id", parentId).put("driveId", DRIVE_ID));
        return item;
    }

    private static List<Path> sortedEntries(Path root) {
        try (Stream<Path> entries = Files.walk(root)) {
            return entries.filter(entry -> !entry.equals(root)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("The corpus directory %s could not be listed".formatted(root), e);
        }
    }

    private static void copyTree(Path source, Path target) {
        try {
            for (var entry : sortedEntries(source)) {
                var copy = target.resolve(source.relativize(entry).toString());
                if (Files.isDirectory(entry)) {
                    Files.createDirectories(copy);
                } else {
                    Files.createDirectories(copy.getParent());
                    Files.copy(entry, copy);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("The corpus %s could not be copied to %s".formatted(source, target), e);
        }
    }

    private static String relativePath(Path base, Path entry) {
        return base.relativize(entry).toString().replace('\\', '/');
    }

    private static byte[] readBytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("The corpus file %s could not be read".formatted(file), e);
        }
    }

    private static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("The checksum file %s could not be read".formatted(file), e);
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK provides SHA-256", e);
        }
    }
}
