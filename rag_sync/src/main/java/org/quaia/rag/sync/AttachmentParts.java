// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag.sync;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.rag.content.PageChunker;
import org.quaia.rag.extraction.DocumentExtractor.ExtractedDocument;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;

import static org.quaia.core.clients.vector.DocumentPage.ContentKind.ATTACHMENT;

/** Turns an extracted attachment or file into the stored parts of its pages, the page image on the first part of each page. */
public final class AttachmentParts {
    private static final String FOLDER_SEPARATOR = "/";

    private AttachmentParts() {
    }

    /**
     * Returns the parts of every extracted page: its breadcrumb is the identity's prefix followed by {@code > page <n> of <total>}, its
     * text is split by the character budget, and an empty page yields one part holding only the breadcrumb.
     */
    public static @NotNull List<Part> of(@NotNull Identity identity, @NotNull ExtractedDocument document, int characterBudget) {
        var parts = new ArrayList<Part>();
        var pages = document.pages();
        for (int pageNumber = 1; pageNumber <= pages.size(); pageNumber++) {
            var page = pages.get(pageNumber - 1);
            var breadcrumb = "%s > page %d of %d".formatted(identity.breadcrumbPrefix(), pageNumber, document.totalPageCount());
            var texts = PageChunker.splitByBudget(page.text(), breadcrumb, characterBudget);
            var pageImage = page.image();
            var image = pageImage == null ? null : Base64.getEncoder().encodeToString(pageImage);
            for (int partIndex = 0; partIndex < Math.max(texts.size(), 1); partIndex++) {
                var text = texts.isEmpty() ? breadcrumb : "%s\n\n%s".formatted(breadcrumb, texts.get(partIndex));
                parts.add(identity.part(breadcrumb, text, pageNumber, document.totalPageCount(), partIndex, partIndex == 0 ? image : null));
            }
        }
        return parts;
    }

    /**
     * The payload fields every part of one document shares, and the prefix of its page breadcrumbs.
     *
     * @param folderAncestors every prefix of the SharePoint folder path
     */
    public record Identity(@NotNull DocumentSource source, @NotNull String spaceKey, @NotNull String pageId, @NotNull String pageTitle,
                           @Nullable String pageUrl, @Nullable String driveId, @Nullable String folderPath,
                           @Nullable List<String> folderAncestors, @NotNull String attachmentId, @NotNull String attachmentName,
                           @Nullable String mediaType, @NotNull String breadcrumbPrefix) {

        public Identity {
            folderAncestors = folderAncestors == null ? null : List.copyOf(folderAncestors);
        }

        /** An attachment of a Confluence page, whose breadcrumbs start with {@code <page title> > <attachment name>}. */
        public static @NotNull Identity confluence(@NotNull String spaceKey, @NotNull String pageId, @NotNull String pageTitle,
                                                   @Nullable String pageUrl, @NotNull String attachmentId, @NotNull String attachmentName,
                                                   @Nullable String mediaType) {
            return new Identity(DocumentSource.CONFLUENCE, spaceKey, pageId, pageTitle, pageUrl, null, null, null, attachmentId,
                    attachmentName, mediaType, "%s > %s".formatted(pageTitle, attachmentName));
        }

        /** A SharePoint file, whose breadcrumbs start with its path from the drive root, {@code <folder path>/<name>}. */
        public static @NotNull Identity sharePoint(@NotNull String itemId, @NotNull String name, @NotNull String driveId,
                                                   @NotNull String folderPath, @Nullable String mediaType) {
            return new Identity(DocumentSource.SHAREPOINT, "", itemId, name, null, driveId, folderPath, folderAncestors(folderPath), itemId,
                    name, mediaType, filePath(folderPath, name));
        }

        /** A SharePoint file's path from the drive root, {@code <folder path>/<name>}, or its name alone in the root. */
        public static @NotNull String filePath(@NotNull String folderPath, @NotNull String name) {
            return folderPath.isEmpty() ? name : "%s%s%s".formatted(folderPath, FOLDER_SEPARATOR, name);
        }

        /** Every prefix of a folder path ({@code Specs}, {@code Specs/Archive} for {@code Specs/Archive}); none for the drive root. */
        public static @NotNull List<String> folderAncestors(@NotNull String folderPath) {
            if (folderPath.isEmpty()) {
                return List.of();
            }
            var segments = List.of(folderPath.split(FOLDER_SEPARATOR, -1));
            return IntStream.rangeClosed(1, segments.size())
                    .mapToObj(depth -> String.join(FOLDER_SEPARATOR, segments.subList(0, depth)))
                    .toList();
        }

        private Part part(String breadcrumb, String text, int pageNumber, int pageCount, int partIndex, @Nullable String image) {
            return new Part(source, spaceKey, pageId, pageTitle, driveId, folderPath, folderAncestors, pageUrl, attachmentId,
                    attachmentName, mediaType, ATTACHMENT, attachmentName, breadcrumb, text, pageNumber, pageCount, partIndex, image);
        }
    }
}
