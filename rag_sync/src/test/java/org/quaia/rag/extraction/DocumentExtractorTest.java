// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.extraction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.quaia.core.clients.conversion.DocumentConversionClient;
import org.quaia.core.utils.ImageNormalizer;
import org.quaia.core.utils.PdfPageRenderer;
import org.quaia.rag.RagSyncConfig;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedText;
import org.quaia.rag.extraction.DocumentExtractor.ExtractionException;
import org.quaia.rag.extraction.DocumentExtractor.FileType;
import org.quaia.rag.extraction.DocumentExtractor.PageContent;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocumentException;
import org.quaia.rag.extraction.DocumentExtractor.ProtectedDocuments;
import org.quaia.rag.extraction.DocumentExtractor.SkipReason;

import java.awt.Color;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.quaia.core.LoggedMessages.loggedLinesOf;
import static org.quaia.rag.extraction.TestDocuments.EXCEL_DEFAULT_PASSWORD;
import static org.quaia.rag.extraction.TestDocuments.PASSWORD;
import static org.quaia.core.TestAgentConfigs.environment;

@ExtendWith(MockitoExtension.class)
class DocumentExtractorTest {
    private static final IllegalStateException SERVICE_FAILURE = new IllegalStateException("the service answered with malformed sheets");

    @Mock
    private Ocr ocr;
    @Mock
    private DocumentConversionClient documentConversion;

    private DocumentExtractor extractor;

    @BeforeEach
    void setUp() {
        lenient().when(ocr.extractText(any())).thenReturn("");
        extractor = extractorWith(new RagSyncConfig(environment(Map.of())));
    }

    private DocumentExtractor extractorWith(RagSyncConfig config) {
        var normalizer = new ImageNormalizer(config.getMaxImageDimension());
        var pdfExtractor = new PdfExtractor(config, ocr, normalizer, new PdfPageRenderer(config.getRenderDpi(), normalizer));
        return new DocumentExtractor(pdfExtractor, new ImageExtractor(config, ocr, normalizer), new OfficeTextExtractor(config),
                documentConversion, config);
    }

    @Test
    void extract_shouldKeepTxtAndMarkdownVerbatim_butNormalizeCsvWithoutDroppingDigitLines() {
        var content = "  kept  \n12\nword-\nwrapped\n".getBytes(UTF_8);

        assertThat(extractor.extract("notes.txt", content).pages().getFirst().text()).isEqualTo("  kept  \n12\nword-\nwrapped\n");
        assertThat(extractor.extract("notes.md", content).pages().getFirst().text()).isEqualTo("  kept  \n12\nword-\nwrapped\n");
        var csv = extractor.extract("notes.csv", content);
        assertThat(csv.pages().getFirst().text()).isEqualTo("kept\n12\nwordwrapped");
        assertThat(csv.pages().getFirst().image()).isNull();
        assertThat(csv.totalPageCount()).isEqualTo(1);
    }

    @Test
    void extract_shouldDecodeTextFilesThatAreNotUtf8AsWindows1252() {
        var document = extractor.extract("legacy.txt", "Größe € – “quoted”".getBytes(Charset.forName("windows-1252")));

        assertThat(document.pages().getFirst().text()).isEqualTo("Größe € – “quoted”");
    }

    @Test
    void extract_shouldLogACutFileWithItsName_itsPageCountAndTheIngestedPages() {
        var limited = extractorWith(new RagSyncConfig(environment(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "2"))));

        var logged = loggedLinesOf(DocumentExtractor.class, () -> assertThat(limited.extract("long.pdf", TestDocuments.pdf("one", "two",
                "three")).pages()).hasSize(2));

        assertThat(logged).containsExactly("WARN 'long.pdf' has 3 pages; ingesting only the first 2.");
    }

    @Test
    void extract_shouldLogNothing_whenTheFileHasNoMorePagesThanTheLimit() {
        var limited = extractorWith(new RagSyncConfig(environment(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "2"))));

        var logged = loggedLinesOf(DocumentExtractor.class, () -> limited.extract("exact.pdf", TestDocuments.pdf("one", "two")));

        assertThat(logged).isEmpty();
    }

    @Test
    void extract_shouldRefuseAPasswordProtectedFile_withoutConvertingIt() {
        assertThatThrownBy(() -> extractor.extract("locked.docx", TestDocuments.encryptedOoxml(TestDocuments.docx("Locked"))))
                .isInstanceOf(ProtectedDocumentException.class)
                .hasMessage("it is password-protected");
        verify(documentConversion, never()).toPdf(any(), anyString());
    }

    @Test
    void extract_shouldRefuseAPdfThatNeedsAPasswordToOpen() {
        assertThatThrownBy(() -> extractor.extract("locked.pdf", TestDocuments.encryptedPdf(PASSWORD, "Locked")))
                .isInstanceOf(ProtectedDocumentException.class)
                .hasMessage("it is password-protected");
    }

    @Test
    void extract_shouldRejectAFormatThatIsNotIngested() {
        assertThatThrownBy(() -> extractor.extract("archive.zip", new byte[]{1}))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("Attachments of type '.zip' are not ingested.");
        assertThatThrownBy(() -> extractor.extract("no-extension", new byte[]{1}))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("Attachments of type 'no-extension' are not ingested.");
    }

    @Test
    void extract_shouldReadPdfsAndImages_byTheirExtension() {
        assertThat(extractor.extract("guide.PDF", TestDocuments.pdf("A page of native text long enough.")).pages().getFirst().image())
                .isNotNull();
        assertThat(extractor.extract("scan.png", TestDocuments.imageBytes(TestDocuments.solidImage(20, 10, Color.WHITE), "png"))
                .pages()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"archive.zip, '.zip'", "no-extension, 'no-extension'"})
    void skipReason_shouldSkipAFormatThatIsNotIngested_asNoError(String fileName, String typeName) {
        lenient().when(documentConversion.isConfigured()).thenReturn(true);

        assertThat(extractor.skipReason(fileName))
                .contains(new SkipReason("attachments of type '%s' are not ingested".formatted(typeName), false));
    }

    @ParameterizedTest
    @CsvSource({"legacy.doc, .doc", "Book.XLSX, .xlsx", "Legacy.ODS, .ods"})
    void skipReason_shouldSkipAFormatThatNeedsTheUnconfiguredConversionService_asAnError(String fileName, String extension) {
        var reason = "'%s' needs the document conversion service, whose URL (DOCUMENT_CONVERSION_SERVICE_URL) is not configured";

        assertThat(extractor.skipReason(fileName)).contains(new SkipReason(reason.formatted(extension), true));
    }

    @ParameterizedTest
    @CsvSource({"legacy.doc, true", "book.xlsx, true", "guide.docx, false", "slides.pptx, false", "Scan.PNG, false", "notes.md, false"})
    void skipReason_shouldBeEmpty_whenTheFileCanBeIngested(String fileName, boolean conversionConfigured) {
        lenient().when(documentConversion.isConfigured()).thenReturn(conversionConfigured);

        assertThat(extractor.skipReason(fileName)).isEmpty();
    }

    @Test
    void skipReason_shouldLogNothing_whenTheFormatNeedsTheUnconfiguredService() {
        var lines = loggedLinesOf(DocumentExtractor.class, () -> assertThat(extractor.skipReason("legacy.doc")).isPresent());

        assertThat(lines).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {".docx", ".pptx", ".doc", ".ppt", ".odt", ".odp", ".rtf"})
    void extract_shouldReadOfficeDocumentsFromTheirConvertedPdf(String extension) {
        lenient().when(documentConversion.isConfigured()).thenReturn(true);
        when(documentConversion.toPdf(any(), anyString())).thenReturn(TestDocuments.pdf("Converted page has native text."));

        var document = extractor.extract("document%s".formatted(extension), "source".getBytes(UTF_8));

        assertThat(document.pages().getFirst().text()).contains("Converted page");
        assertThat(document.pages().getFirst().image()).isNotNull();
        verify(documentConversion).toPdf("source".getBytes(UTF_8), "document%s".formatted(extension));
    }

    @ParameterizedTest
    @ValueSource(strings = {".xlsx", ".xls", ".ods"})
    void extract_shouldReadAWorkbookAsTheMarkdownOfItsWorksheets_oneTextPageEach_upToThePageLimit(String extension) {
        var limited = extractorWith(new RagSyncConfig(environment(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "2"))));
        when(documentConversion.toMarkdown(any(), anyString(), anyInt()))
                .thenReturn(new MarkdownAnswer(List.of(new Sheet("A", "## Sheet 1: A"), new Sheet("B", "## Sheet 2: B")), 3));

        var document = limited.extract("book%s".formatted(extension), "source".getBytes(UTF_8));

        verify(documentConversion).toMarkdown("source".getBytes(UTF_8), "book%s".formatted(extension), 2);
        verify(documentConversion, never()).toPdf(any(), anyString());
        assertThat(document.totalPageCount()).isEqualTo(3);
        assertThat(document.pages()).extracting(PageContent::text).containsExactly("## Sheet 1: A", "## Sheet 2: B");
        assertThat(document.pages()).allSatisfy(page -> assertThat(page.image()).isNull());
    }

    @Test
    void extract_shouldFail_whenAWorkbookCannotBeConverted() {
        when(documentConversion.toMarkdown(any(), anyString(), anyInt())).thenThrow(SERVICE_FAILURE);

        assertThatThrownBy(() -> extractor.extract("legacy.xls", new byte[]{1}))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("Converting 'legacy.xls' failed: the service answered with malformed sheets")
                .hasCause(SERVICE_FAILURE);
    }

    @Test
    void extract_shouldFail_whenTheConversionOfAFormatWithoutANativeReaderFails() {
        lenient().when(documentConversion.isConfigured()).thenReturn(true);
        when(documentConversion.toPdf(any(), anyString())).thenThrow(SERVICE_FAILURE);

        assertThatThrownBy(() -> extractor.extract("legacy.doc", new byte[]{1}))
                .isInstanceOf(ExtractionException.class)
                .hasMessage("Converting 'legacy.doc' failed: the service answered with malformed sheets");
    }

    @Test
    void extract_shouldReadADocxNativelyWithAnError_withoutCallingTheService_whenItIsNotConfigured() {
        var lines = loggedLinesOf(DocumentExtractor.class, () -> {
            var document = extractor.extract("guide.docx", TestDocuments.docx("Native DOCX text"));

            assertThat(document.pages()).singleElement().satisfies(page -> {
                assertThat(page.text()).isEqualTo("Native DOCX text");
                assertThat(page.image()).isNull();
            });
        });

        assertThat(lines).containsExactly("ERROR 'guide.docx' is read by its native text-only reader: the URL of the document conversion "
                + "service (DOCUMENT_CONVERSION_SERVICE_URL) is not configured.");
        verify(documentConversion, never()).toPdf(any(), anyString());
    }

    @Test
    void extract_shouldFallBackToThePptxReader_withOnePagePerSlideAndTheTrueCount_whenTheConversionFails() {
        var limited = extractorWith(new RagSyncConfig(environment(Map.of("RAG_MAX_PAGES_PER_DOCUMENT", "1"))));
        when(documentConversion.isConfigured()).thenReturn(true);
        when(documentConversion.toPdf(any(), anyString())).thenThrow(SERVICE_FAILURE);

        var logged = loggedLinesOf(DocumentExtractor.class, () -> {
            var document = limited.extract("slides.pptx", TestDocuments.pptx("First slide", "Second slide"));

            assertThat(document.totalPageCount()).isEqualTo(2);
            assertThat(document.pages()).singleElement().satisfies(page -> assertThat(page.text()).contains("First slide"));
        });

        assertThat(logged).containsExactly("ERROR Converting 'slides.pptx' failed; falling back to its native text-only reader.",
                "WARN 'slides.pptx' has 2 pages; ingesting only the first 1.");
    }

    @Nested
    class ExtractedTextTests {
        @Test
        void normalizePage_shouldDropOnlyADigitOnlyFirstAndLastLine_asPageNumbers() {
            var text = " 7 \n multi   space \n42\nhyphen-\nated\n\n\nend \n 8 ";

            assertThat(ExtractedText.normalizePage(text)).isEqualTo("multi space\n42\nhyphenated\n\nend");
            assertThat(ExtractedText.normalize(text)).isEqualTo("7\nmulti space\n42\nhyphenated\n\nend\n8");
        }

        @Test
        void normalizePage_shouldDropAPageNumberSeparatedByBlankLines_andLeaveAPageOfOnlyANumberEmpty() {
            assertThat(ExtractedText.normalizePage("3\n\nApproval matrix applies.\n\n17")).isEqualTo("Approval matrix applies.");
            assertThat(ExtractedText.normalizePage("\n12\n")).isEmpty();
            assertThat(ExtractedText.normalizePage("")).isEmpty();
        }

        @Test
        void normalize_shouldKeepTheHyphen_whenTheNextLineStartsWithAnUpperCaseLetterOrADigit() {
            assertThat(ExtractedText.normalize("ABC-\n19\nPayment-\nGateway")).isEqualTo("ABC-\n19\nPayment-\nGateway");
        }

        @Test
        void normalize_shouldJoinAHyphenatedWord_afterTheWhiteSpaceAroundTheLineBreakIsRemoved() {
            assertThat(ExtractedText.normalize("speci- \t\n   fication 4-\nfold")).isEqualTo("specification 4fold");
        }

        @Test
        void normalize_shouldUnifyLineEndsAndCollapseTabs() {
            assertThat(ExtractedText.normalize("a\r\nb\rc\t\t d")).isEqualTo("a\nb\nc d");
        }

        @Test
        void normalize_shouldKeepAHyphenThatEndsNoWord() {
            assertThat(ExtractedText.normalize("list -\nitem\nword-\n-dash")).isEqualTo("list -\nitem\nword-\n-dash");
        }

        @Test
        void normalize_shouldJoinHyphenatedWordsOfAnyScript() {
            assertThat(ExtractedText.normalize("Größen-\nangabe")).isEqualTo("Größenangabe");
        }

        @Test
        void normalizePage_shouldDropPageNumbersOfDigitsOfAnyScript_butNoLineWithOtherText() {
            assertThat(ExtractedText.normalizePage("\u0661\u0662\ntext\n7 of 9")).isEqualTo("text\n7 of 9");
        }

        @Test
        void normalize_shouldTrimNoBreakSpaces_asWhiteSpace() {
            assertThat(ExtractedText.normalize("\u00A0kept\u202F\n\u2007")).isEqualTo("kept");
        }

        @Test
        void decode_shouldReadUtf8WithAndWithoutByteOrderMark() {
            assertThat(ExtractedText.decode("Größe".getBytes(UTF_8))).isEqualTo("Größe");
            assertThat(ExtractedText.decode(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'o', 'k'})).isEqualTo("ok");
        }

        @Test
        void decode_shouldFallBackToWindows1252_whenTheBytesAreNotUtf8() {
            assertThat(ExtractedText.decode(new byte[]{'G', 'r', (byte) 0xF6, (byte) 0xDF, 'e', ' ', (byte) 0x80, (byte) 0x93, 'x',
                    (byte) 0x94})).isEqualTo("Größe €“x”");
        }

        @Test
        void decode_shouldKeepTheByteOrderMarkAsWindows1252_whenTheRestIsNotUtf8() {
            assertThat(ExtractedText.decode(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, (byte) 0xFF})).isEqualTo("ï»¿ÿ");
        }

        @Test
        void decode_shouldReadUtf16ByItsByteOrderMark() {
            assertThat(ExtractedText.decode(withPrefix(new byte[]{(byte) 0xFF, (byte) 0xFE}, "Grüße €".getBytes(UTF_16LE))))
                    .isEqualTo("Grüße €");
            assertThat(ExtractedText.decode(withPrefix(new byte[]{(byte) 0xFE, (byte) 0xFF}, "Grüße €".getBytes(UTF_16BE))))
                    .isEqualTo("Grüße €");
        }

        private static byte[] withPrefix(byte[] prefix, byte[] content) {
            var joined = Arrays.copyOf(prefix, prefix.length + content.length);
            System.arraycopy(content, 0, joined, prefix.length, content.length);
            return joined;
        }

        @Test
        void decode_shouldReadAnEmptyFile() {
            assertThat(ExtractedText.decode(new byte[0])).isEmpty();
        }
    }

    @Nested
    class ProtectedDocumentsTests {
        @ParameterizedTest
        @ValueSource(strings = {".docx", ".pptx", ".xlsx"})
        void isProtected_shouldTellAnEncryptedOoxmlFile_fromAnUnencryptedOne(String extension) {
            var ooxml = TestDocuments.docx("Body");

            assertThat(ProtectedDocuments.isProtected(extension, TestDocuments.encryptedOoxml(ooxml))).isTrue();
            assertThat(ProtectedDocuments.isProtected(extension, ooxml)).isFalse();
        }

        @Test
        void isProtected_shouldTellAnEncryptedDoc_fromAnUnencryptedOne() {
            assertThat(ProtectedDocuments.isProtected(".doc", TestDocuments.doc(PASSWORD))).isTrue();
            assertThat(ProtectedDocuments.isProtected(".doc", TestDocuments.doc(null))).isFalse();
        }

        @Test
        void isProtected_shouldTellAnEncryptedPpt_fromAnUnencryptedOne() {
            assertThat(ProtectedDocuments.isProtected(".ppt", TestDocuments.ppt(PASSWORD))).isTrue();
            assertThat(ProtectedDocuments.isProtected(".ppt", TestDocuments.ppt(null))).isFalse();
        }

        @Test
        void isProtected_shouldTellAnXlsWithAPassword_fromOneEncryptedWithExcelsDefaultPasswordOrNone() {
            assertThat(ProtectedDocuments.isProtected(".xls", TestDocuments.xls(PASSWORD))).isTrue();
            assertThat(ProtectedDocuments.isProtected(".xls", TestDocuments.xls(EXCEL_DEFAULT_PASSWORD))).isFalse();
            assertThat(ProtectedDocuments.isProtected(".xls", TestDocuments.xls(null))).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {".odt", ".odp", ".ods"})
        void isProtected_shouldTellAnOpenDocumentWithEncryptedEntries_fromOneWithout(String extension) {
            assertThat(ProtectedDocuments.isProtected(extension, TestDocuments.openDocument(true))).isTrue();
            assertThat(ProtectedDocuments.isProtected(extension, TestDocuments.openDocument(false))).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {".doc", ".ppt", ".xls", ".docx", ".odt", ".rtf", ".pdf", ".txt"})
        void isProtected_shouldBeFalse_forContentOfNoReadableContainer(String extension) {
            assertThat(ProtectedDocuments.isProtected(extension, "random bytes of no format".getBytes(UTF_8))).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {".doc", ".ppt", ".xls"})
        void isProtected_shouldBeFalse_forAnOle2ContainerWithoutTheStreamItsFormatIsCheckedBy(String extension) {
            assertThat(ProtectedDocuments.isProtected(extension, TestDocuments.ole2ContainerWith("Other"))).isFalse();
        }

        @Test
        void isProtected_shouldBeFalse_forAnOpenDocumentArchiveWhoseManifestCannotBeRead() {
            var archive = TestDocuments.openDocument(true);
            var manifestName = "META-INF/manifest.xml".getBytes(UTF_8);
            var manifestHeaderEnd = indexOf(archive, manifestName) + manifestName.length;

            assertThat(ProtectedDocuments.isProtected(".odt", Arrays.copyOf(archive, manifestHeaderEnd + 8))).isFalse();
        }

        // An entry before the manifest whose compressed data is invalid fails the check only if the check decompresses it.
        @Test
        void isProtected_shouldReadOnlyTheManifest_withoutDecompressingTheEntriesBeforeIt() {
            var archive = TestDocuments.openDocument(true);
            var localHeaderLength = 30;
            var nameLengthOffset = 26;
            var extraLengthOffset = 28;
            var firstEntryDataStart = localHeaderLength + littleEndianShort(archive, nameLengthOffset)
                    + littleEndianShort(archive, extraLengthOffset);
            var invalidDeflateBlock = (byte) 0xFF;
            archive[firstEntryDataStart] = invalidDeflateBlock;

            assertThat(ProtectedDocuments.isProtected(".odt", archive)).isTrue();
        }

        private static int littleEndianShort(byte[] content, int offset) {
            return (content[offset] & 0xFF) | (content[offset + 1] & 0xFF) << 8;
        }

        private static int indexOf(byte[] content, byte[] part) {
            for (var index = 0; index <= content.length - part.length; index++) {
                if (Arrays.equals(content, index, index + part.length, part, 0, part.length)) {
                    return index;
                }
            }
            throw new IllegalArgumentException("The part is not in the content");
        }

        @Test
        void isProtected_shouldBeFalse_forATruncatedOle2Container() {
            var encrypted = TestDocuments.ppt(PASSWORD);

            assertThat(ProtectedDocuments.isProtected(".ppt", Arrays.copyOf(encrypted, 600))).isFalse();
        }
    }

    @Nested
    class FileTypeTests {
        @ParameterizedTest
        @CsvSource({
                "scan.png, RASTER_IMAGE", "photo.jpg, RASTER_IMAGE", "photo.jpeg, RASTER_IMAGE", "anim.gif, RASTER_IMAGE",
                "pic.webp, RASTER_IMAGE", "pic.bmp, RASTER_IMAGE", "fax.tiff, RASTER_IMAGE", "fax.tif, RASTER_IMAGE",
                "guide.pdf, PDF", "rows.csv, CSV", "notes.txt, PLAIN_TEXT", "readme.md, PLAIN_TEXT",
                "book.xlsx, SPREADSHEET", "legacy.xls, SPREADSHEET", "calc.ods, SPREADSHEET",
                "legacy.doc, OFFICE_DOCUMENT", "deck.ppt, OFFICE_DOCUMENT", "text.odt, OFFICE_DOCUMENT", "show.odp, OFFICE_DOCUMENT",
                "letter.rtf, OFFICE_DOCUMENT", "guide.docx, OFFICE_DOCUMENT", "slides.pptx, OFFICE_DOCUMENT"
        })
        void of_shouldResolveTheType_fromTheExtension(String fileName, FileType expected) {
            assertThat(FileType.of(fileName)).contains(expected);
        }

        @Test
        void of_shouldIgnoreTheCaseOfTheExtension() {
            assertThat(FileType.of("Scan.PNG")).contains(FileType.RASTER_IMAGE);
            assertThat(FileType.of("Guide.Docx")).contains(FileType.OFFICE_DOCUMENT);
        }

        @ParameterizedTest
        @CsvSource({"archive.zip", "no-extension", "dir.pdf/notes", "trailing.", "weird.pdf.zip"})
        void of_shouldBeEmpty_whenTheExtensionIsNotIngested(String fileName) {
            assertThat(FileType.of(fileName)).isEmpty();
        }
    }
}
