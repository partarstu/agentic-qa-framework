// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * A call of the document conversion service: its routes and query parameters, which take the file as the raw request body, and the
 * JSON answers of the Markdown and page-image routes; the PDF route answers with the PDF itself.
 */
public final class DocumentConversionCall {
    public static final String PDF_PATH = "/convert/pdf";
    public static final String MARKDOWN_PATH = "/convert/markdown";
    public static final String PAGE_IMAGES_PATH = "/convert/page-images";
    /** The file name of the converted document, whose extension selects how it is read. */
    public static final String FILE_NAME_PARAMETER = "fileName";
    /** The most worksheets of a workbook the Markdown route converts. */
    public static final String MAX_SHEETS_PARAMETER = "maxSheets";

    private DocumentConversionCall() {
    }

    /** One worksheet as a Markdown section: its heading and a table of its non-empty rows. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Sheet(@Nullable String name, @Nullable String markdown) {
    }

    /** The converted worksheets in tab order and how many worksheets the workbook has. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MarkdownAnswer(@Nullable List<Sheet> sheets, int totalSheetCount) {
    }

    /**
     * One PNG per rendered page in page order, an entry {@code null} for a page that could not be rendered, and how many pages the
     * PDF has.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PageImagesAnswer(@Nullable List<byte @Nullable []> pages, int totalPageCount) {
    }
}
