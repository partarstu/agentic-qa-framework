// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.conversion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class OfficeFormatTest {

    @ParameterizedTest
    @CsvSource({
            "legacy.doc, DOCUMENT", "guide.docx, DOCUMENT", "text.odt, DOCUMENT", "letter.rtf, DOCUMENT", "deck.ppt, DOCUMENT",
            "slides.pptx, DOCUMENT", "show.odp, DOCUMENT", "legacy.xls, SPREADSHEET", "book.xlsx, SPREADSHEET", "calc.ods, SPREADSHEET",
            "Folder/Guide.DOCX, DOCUMENT"
    })
    void of_shouldResolveTheFormat_fromTheExtensionInAnyCase(String fileName, OfficeFormat expected) {
        assertThat(OfficeFormat.of(fileName)).contains(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"guide.pdf", "notes.txt", "rows.csv", "no-extension", "docx", "dir.docx/notes", "trailing."})
    void of_shouldBeEmpty_whenTheExtensionNamesNoOfficeFormat(String fileName) {
        assertThat(OfficeFormat.of(fileName)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "folder/sub.dir/report.PDF|.pdf",
            "C:\\docs.v2\\scan.Png|.png",
            "mixed/path\\name.Tar.GZ|.gz",
            "dir.pdf/notes|''",
            "plain|''",
            "trailing.|."
    })
    void extensionOf_shouldReadTheLastPathSegmentOnly(String fileName, String expected) {
        assertThat(OfficeFormat.extensionOf(fileName)).isEqualTo(expected);
    }

    @Test
    void lastPathSegment_shouldDropForwardSlashAndBackslashPaths() {
        assertThat(OfficeFormat.lastPathSegment("../unsafe.docx")).isEqualTo("unsafe.docx");
        assertThat(OfficeFormat.lastPathSegment("a\\b/c\\d.docx")).isEqualTo("d.docx");
        assertThat(OfficeFormat.lastPathSegment("dir/")).isEmpty();
    }
}
