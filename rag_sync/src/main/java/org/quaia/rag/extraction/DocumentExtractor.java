// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import jakarta.inject.Singleton;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hssf.record.RecordFactoryInputStream;
import org.apache.poi.poifs.filesystem.DirectoryNode;
import org.apache.poi.poifs.filesystem.FileMagic;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.clients.conversion.OfficeFormat;
import org.quaia.rag.RagSyncConfig;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.regex.Pattern.UNICODE_CHARACTER_CLASS;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toUnmodifiableMap;
import static org.quaia.rag.content.UnicodeWhitespace.collapseBlankLineRuns;
import static org.quaia.rag.content.UnicodeWhitespace.strip;
import static org.quaia.core.clients.conversion.OfficeFormat.extensionOf;

/** Extracts the pages of an attachment or file by its format, after telling which files cannot be ingested at all. */
@Singleton
public final class DocumentExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentExtractor.class);

    private static final String DOCX = ".docx";
    private static final String PPTX = ".pptx";

    private final PdfExtractor pdfExtractor;
    private final ImageExtractor imageExtractor;
    private final OfficeTextExtractor officeTextExtractor;
    private final DocumentConversionClient documentConversion;
    private final int maxPages;

    DocumentExtractor(@NotNull PdfExtractor pdfExtractor, @NotNull ImageExtractor imageExtractor,
                      @NotNull OfficeTextExtractor officeTextExtractor, @NotNull DocumentConversionClient documentConversion,
                      @NotNull RagSyncConfig config) {
        this.pdfExtractor = pdfExtractor;
        this.imageExtractor = imageExtractor;
        this.officeTextExtractor = officeTextExtractor;
        this.documentConversion = documentConversion;
        this.maxPages = config.getMaxPagesPerDocument();
    }

    /** Why a file cannot be ingested at all, checked before its download; empty when it can. */
    public @NotNull Optional<SkipReason> skipReason(@NotNull String fileName) {
        var type = FileType.of(fileName);
        if (type.isEmpty()) {
            return Optional.of(new SkipReason("attachments of type '%s' are not ingested".formatted(typeNameOf(fileName)), false));
        }
        if (needsConversion(fileName, type.get()) && !documentConversion.isConfigured()) {
            var reason = "'%s' needs the document conversion service, whose URL (DOCUMENT_CONVERSION_SERVICE_URL) is not configured";
            return Optional.of(new SkipReason(reason.formatted(extensionOf(fileName)), true));
        }
        return Optional.empty();
    }

    /**
     * Extracts the pages of the file, blocking for its conversion by the document conversion service where its format needs one.
     *
     * @throws ProtectedDocumentException when the file is password-protected
     * @throws ExtractionException        when the format is not ingested, or the file cannot be read or converted
     */
    public @NotNull ExtractedDocument extract(@NotNull String fileName, byte @NotNull [] content) {
        var type = FileType.of(fileName).orElseThrow(
                () -> new ExtractionException("Attachments of type '%s' are not ingested.".formatted(typeNameOf(fileName))));
        if (ProtectedDocuments.isProtected(extensionOf(fileName), content)) {
            throw new ProtectedDocumentException();
        }
        var document = switch (type) {
            case PDF -> pdfExtractor.extract(content);
            case PLAIN_TEXT -> ExtractedDocument.singlePage(ExtractedText.decode(content));
            case CSV -> ExtractedDocument.singlePage(ExtractedText.normalize(ExtractedText.decode(content)));
            case RASTER_IMAGE -> imageExtractor.extract(extensionOf(fileName), content);
            case SPREADSHEET -> extractSpreadsheet(fileName, content);
            case OFFICE_DOCUMENT -> extractOfficeDocument(fileName, content);
        };
        if (document.totalPageCount() > document.pages().size()) {
            LOG.warn("'{}' has {} pages; ingesting only the first {}.", fileName, document.totalPageCount(), document.pages().size());
        }
        return document;
    }

    // A PDF clips a cell's text to its column width, so a workbook is read as the Markdown of its worksheets, one page each.
    private ExtractedDocument extractSpreadsheet(String fileName, byte[] content) {
        try {
            var answer = documentConversion.toMarkdown(content, fileName, maxPages);
            var pages = Objects.requireNonNull(answer.sheets()).stream().map(Sheet::markdown).map(PageContent::textOnly).toList();
            return new ExtractedDocument(pages, answer.totalSheetCount());
        } catch (HttpCallException | IllegalStateException e) {
            throw new ExtractionException("Converting '%s' failed: %s".formatted(fileName, e.getMessage()), e);
        }
    }

    private ExtractedDocument extractOfficeDocument(String fileName, byte[] content) {
        if (!documentConversion.isConfigured() && hasNativeReader(fileName)) {
            LOG.error("'{}' is read by its native text-only reader: the URL of the document conversion service "
                    + "(DOCUMENT_CONVERSION_SERVICE_URL) is not configured.", fileName);
            return extractNatively(fileName, content);
        }
        byte[] pdf;
        try {
            pdf = documentConversion.toPdf(content, fileName);
        } catch (HttpCallException | IllegalStateException e) {
            if (!hasNativeReader(fileName)) {
                throw new ExtractionException("Converting '%s' failed: %s".formatted(fileName, e.getMessage()), e);
            }
            LOG.error("Converting '{}' failed; falling back to its native text-only reader.", fileName, e);
            return extractNatively(fileName, content);
        }
        return pdfExtractor.extract(pdf);
    }

    private ExtractedDocument extractNatively(String fileName, byte[] content) {
        return extensionOf(fileName).equals(DOCX) ? officeTextExtractor.extractDocx(content) : officeTextExtractor.extractPptx(content);
    }

    /** Whether the file can only be read after its conversion: every office format but DOCX and PPTX, which have a text-only reader. */
    private static boolean needsConversion(String fileName, FileType type) {
        return type == FileType.SPREADSHEET || (type == FileType.OFFICE_DOCUMENT && !hasNativeReader(fileName));
    }

    private static boolean hasNativeReader(String fileName) {
        var extension = extensionOf(fileName);
        return extension.equals(DOCX) || extension.equals(PPTX);
    }

    private static String typeNameOf(String fileName) {
        var extension = extensionOf(fileName);
        return extension.isEmpty() ? fileName : extension;
    }

    /**
     * Why a file is not ingested.
     *
     * @param isError whether the skip is logged as an error: the file could be ingested, but the deployment lacks what it needs
     */
    public record SkipReason(@NotNull String description, boolean isError) {
    }

    /**
     * The extracted pages of a document and its true page count.
     *
     * @param totalPageCount the pages the document has, which exceeds the extracted ones when the page limit cut it
     */
    public record ExtractedDocument(@NotNull List<PageContent> pages, int totalPageCount) {

        public ExtractedDocument {
            pages = List.copyOf(pages);
        }

        static @NotNull ExtractedDocument singlePage(@NotNull String text) {
            return new ExtractedDocument(List.of(PageContent.textOnly(text)), 1);
        }
    }

    /** One extracted page: its normalized text and, where the format has one, its PNG image. */
    public record PageContent(@NotNull String text, byte @Nullable [] image) {

        public PageContent {
            image = image == null ? null : image.clone();
        }

        static @NotNull PageContent textOnly(@NotNull String text) {
            return new PageContent(text, null);
        }

        /** A copy of the PNG image, or {@code null} when the page is text-only. */
        @Override
        public byte @Nullable [] image() {
            return image == null ? null : image.clone();
        }
    }

    /** A document that could not be extracted: an unreadable or unsafe file, or a failed office conversion. */
    public static final class ExtractionException extends RuntimeException {

        ExtractionException(String message) {
            super(message);
        }

        ExtractionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A password-protected file, which is skipped rather than failed. */
    public static final class ProtectedDocumentException extends RuntimeException {

        public ProtectedDocumentException() {
            super("it is password-protected");
        }

        ProtectedDocumentException(@NotNull Throwable cause) {
            super("it is password-protected", cause);
        }
    }

    /**
     * Tells a password-protected office file by its container: encrypted OOXML and the legacy binary formats by their OLE2 structure,
     * OpenDocument by the encryption data of its manifest; a file whose container cannot be read is left to the extraction to fail.
     */
    static final class ProtectedDocuments {
        private static final String ENCRYPTION_INFO = "EncryptionInfo";
        private static final String WORD_DOCUMENT = "WordDocument";
        private static final int FIB_FLAGS_OFFSET = 10;
        private static final int FIB_ENCRYPTED = 0x0100;
        private static final String CURRENT_USER = "Current User";
        private static final int CURRENT_USER_HEADER_TOKEN_OFFSET = 12;
        private static final int ENCRYPTED_HEADER_TOKEN = 0xF3D1C4DF;
        private static final String WORKBOOK = "Workbook";
        private static final String ODF_MANIFEST = "META-INF/manifest.xml";
        private static final String ODF_ENCRYPTION_DATA = "encryption-data";
        private static final int MAX_MANIFEST_BYTES = 1 << 20;

        private ProtectedDocuments() {
        }

        static boolean isProtected(@NotNull String extension, byte @NotNull [] content) {
            return switch (extension) {
                case ".docx", ".pptx", ".xlsx", ".doc", ".ppt", ".xls" -> isProtectedOle2(extension, content);
                case ".odt", ".odp", ".ods" -> hasEncryptedOpenDocumentEntries(content);
                default -> false;
            };
        }

        // An unencrypted OOXML file is a ZIP archive; an encrypted one is an OLE2 container with its EncryptedPackage.
        private static boolean isProtectedOle2(String extension, byte[] content) {
            if (FileMagic.valueOf(content) != FileMagic.OLE2) {
                return false;
            }
            try (var fileSystem = new POIFSFileSystem(new ByteArrayInputStream(content))) {
                var root = fileSystem.getRoot();
                return switch (extension) {
                    case ".doc" -> hasEncryptedFileInformationBlock(root);
                    case ".ppt" -> hasEncryptedCurrentUser(root);
                    case ".xls" -> refusesTheDefaultPassword(root);
                    default -> root.hasEntry(ENCRYPTION_INFO);
                };
            } catch (IOException | RuntimeException e) {
                LOG.debug("The OLE2 container of a '{}' file could not be read; its extraction decides.", extension, e);
                return false;
            }
        }

        private static boolean hasEncryptedFileInformationBlock(DirectoryNode root) throws IOException {
            if (!root.hasEntry(WORD_DOCUMENT)) {
                return false;
            }
            try (var stream = root.createDocumentInputStream(WORD_DOCUMENT)) {
                stream.skipNBytes(FIB_FLAGS_OFFSET);
                return (stream.readUShort() & FIB_ENCRYPTED) != 0;
            }
        }

        private static boolean hasEncryptedCurrentUser(DirectoryNode root) throws IOException {
            if (!root.hasEntry(CURRENT_USER)) {
                return false;
            }
            try (var stream = root.createDocumentInputStream(CURRENT_USER)) {
                stream.skipNBytes(CURRENT_USER_HEADER_TOKEN_OFFSET);
                return stream.readInt() == ENCRYPTED_HEADER_TOKEN;
            }
        }

        // Excel encrypts a workbook that is only recommended read-only with its built-in default password, so such a workbook opens freely.
        private static boolean refusesTheDefaultPassword(DirectoryNode root) throws IOException {
            if (!root.hasEntry(WORKBOOK)) {
                return false;
            }
            try (var stream = root.createDocumentInputStream(WORKBOOK)) {
                // Reading the records up to the file's encryption header checks the default password against it.
                var _ = new RecordFactoryInputStream(stream, false);
                return false;
            } catch (EncryptedDocumentException _) {
                return true;
            }
        }

        // The manifest is found through the archive's central directory, so that no other entry is decompressed.
        private static boolean hasEncryptedOpenDocumentEntries(byte[] content) {
            try (var archive = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(content)).get()) {
                var manifestEntry = archive.getEntry(ODF_MANIFEST);
                if (manifestEntry == null) {
                    return false;
                }
                try (var manifest = archive.getInputStream(manifestEntry)) {
                    return new String(manifest.readNBytes(MAX_MANIFEST_BYTES), UTF_8).contains(ODF_ENCRYPTION_DATA);
                }
            } catch (IOException e) {
                LOG.debug("The archive of an OpenDocument file could not be read; its extraction decides.", e);
                return false;
            }
        }
    }

    /**
     * The file formats that document ingestion reads, each recognized by the lower-case extension of the file name; the office formats are
     * those of {@link OfficeFormat}.
     */
    enum FileType {
        RASTER_IMAGE(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".tiff", ".tif"),
        PDF(".pdf"),
        CSV(".csv"),
        PLAIN_TEXT(".txt", ".md"),
        SPREADSHEET,
        OFFICE_DOCUMENT;

        private static final Map<String, FileType> BY_EXTENSION = Arrays.stream(values())
                .flatMap(type -> type.extensions.stream().map(extension -> Map.entry(extension, type)))
                .collect(toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

        private final Set<String> extensions;

        FileType(String... extensions) {
            this.extensions = Set.of(extensions);
        }

        static @NotNull Optional<FileType> of(@NotNull String fileName) {
            return Optional.ofNullable(BY_EXTENSION.get(extensionOf(fileName))).or(() -> OfficeFormat.of(fileName).map(FileType::of));
        }

        private static FileType of(OfficeFormat format) {
            return switch (format) {
                case DOCUMENT -> OFFICE_DOCUMENT;
                case SPREADSHEET -> SPREADSHEET;
            };
        }
    }

    /**
     * Normalization and decoding of extracted text; blank means every character Unicode counts as white space, no-break spaces
     * included.
     */
    static final class ExtractedText {
        private static final Pattern HYPHENATED_LINE_BREAK = Pattern.compile("(?<=[\\p{L}\\p{N}])-\\n(?=\\p{Ll})", UNICODE_CHARACTER_CLASS);
        private static final Pattern HORIZONTAL_WHITESPACE = Pattern.compile("[ \\t]+");
        private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+", UNICODE_CHARACTER_CLASS);
        private static final byte[] UTF_8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        private static final byte[] UTF_16_LE_BOM = {(byte) 0xFF, (byte) 0xFE};
        private static final byte[] UTF_16_BE_BOM = {(byte) 0xFE, (byte) 0xFF};
        private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

        private ExtractedText() {
        }

        /** Normalizes line ends, white space, hyphenated line breaks and blank-line runs, keeping the order of the content. */
        static @NotNull String normalize(@NotNull String text) {
            var unifiedLineEnds = text.replace("\r\n", "\n").replace('\r', '\n');
            var lines = Arrays.stream(unifiedLineEnds.split("\n", -1))
                    .map(line -> strip(HORIZONTAL_WHITESPACE.matcher(line).replaceAll(" ")))
                    .collect(joining("\n"));
            var joinedWords = HYPHENATED_LINE_BREAK.matcher(lines).replaceAll("");
            return strip(collapseBlankLineRuns(joinedWords));
        }

        /** Normalizes the text of a PDF or image page, dropping its first and last line as page numbers when they are digits only. */
        static @NotNull String normalizePage(@NotNull String text) {
            var lines = new ArrayList<>(Arrays.asList(normalize(text).split("\n", -1)));
            if (isPageNumber(lines.getFirst())) {
                lines.removeFirst();
            }
            if (!lines.isEmpty() && isPageNumber(lines.getLast())) {
                lines.removeLast();
            }
            return strip(String.join("\n", lines));
        }

        private static boolean isPageNumber(String line) {
            return DIGITS_ONLY.matcher(line).matches();
        }

        /** Decodes UTF-8 with or without a byte order mark, UTF-16 by its byte order mark, and anything else as Windows-1252. */
        static @NotNull String decode(byte @NotNull [] content) {
            if (startsWith(content, UTF_16_LE_BOM)) {
                return new String(content, UTF_16_LE_BOM.length, content.length - UTF_16_LE_BOM.length, UTF_16LE);
            }
            if (startsWith(content, UTF_16_BE_BOM)) {
                return new String(content, UTF_16_BE_BOM.length, content.length - UTF_16_BE_BOM.length, UTF_16BE);
            }
            var bomLength = startsWith(content, UTF_8_BOM) ? UTF_8_BOM.length : 0;
            try {
                return UTF_8.newDecoder().decode(ByteBuffer.wrap(content, bomLength, content.length - bomLength)).toString();
            } catch (CharacterCodingException _) {
                return new String(content, WINDOWS_1252);
            }
        }

        private static boolean startsWith(byte[] content, byte[] prefix) {
            return content.length >= prefix.length && Arrays.equals(content, 0, prefix.length, prefix, 0, prefix.length);
        }
    }
}
