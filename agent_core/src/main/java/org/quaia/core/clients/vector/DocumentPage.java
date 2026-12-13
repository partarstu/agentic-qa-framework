// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.vector.DocumentRetrieval.RetrievalScope;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchValue;
import org.quaia.core.clients.vector.VectorIndex.IndexedRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.google.common.base.Strings.isNullOrEmpty;

/**
 * A retrieved page of a reference document: its best-ranked part and, for an attachment page, the PNG image of the page.
 *
 * @param image the Base64 PNG image, or {@code null} when the page has none or it could not be read
 */
public record DocumentPage(@NotNull Part part, @Nullable String image) {

    /**
     * One stored part of a document, a chunk of a Confluence page body or a text part of an attachment page (an attachment of a Confluence
     * page, or a SharePoint file), as the syncs write it as the payload of its point and the reviews read it back.
     *
     * @param folderAncestors every prefix of the SharePoint folder path, so that a folder scope also matches its subfolders
     * @param breadcrumb      the breadcrumb that prefixes the text
     * @param text            the embedded text: the breadcrumb, a blank line and the content
     * @param pageNumber      the 1-based number of an attachment page
     * @param pageCount       the true page count of the attachment
     * @param partIndex       the 0-based index of the part within its page or chunk sequence
     * @param image           the Base64 PNG of an attachment page, stored on its first part only
     */
    public record Part(@NotNull DocumentSource source, @NotNull String spaceKey, @NotNull String pageId, @NotNull String pageTitle,
                       @Nullable String driveId, @Nullable String folderPath, @Nullable List<String> folderAncestors,
                       @Nullable String pageUrl, @Nullable String attachmentId, @Nullable String attachmentName, @Nullable String mediaType,
                       @NotNull ContentKind contentKind, @NotNull String documentName, @NotNull String breadcrumb, @NotNull String text,
                       @Nullable Integer pageNumber, @Nullable Integer pageCount, int partIndex, @Nullable String image) {
        private static final String BODY_SCOPE = "body";
        // The page segment the point ids already stored in the collections carry for an attachment part without a page number.
        private static final String MISSING_PAGE_NUMBER = "None";

        public Part {
            folderAncestors = folderAncestors == null ? null : List.copyOf(folderAncestors);
        }

        static @NotNull Part fromPayload(@NotNull DocumentSource source, @NotNull JsonNode payload) {
            return new Part(source, text(payload, "spaceKey"), text(payload, "pageId"), text(payload, "pageTitle"),
                    nullableText(payload, "driveId"), nullableText(payload, "folderPath"), nullableTexts(payload, "folderAncestors"),
                    nullableText(payload, "pageUrl"), nullableText(payload, "attachmentId"), nullableText(payload, "attachmentName"),
                    nullableText(payload, "mediaType"), ContentKind.fromPayloadValue(payload.path("contentKind").asText()),
                    text(payload, "documentName"), text(payload, "breadcrumb"), text(payload, "text"),
                    nullableInteger(payload, "pageNumber"), nullableInteger(payload, "pageCount"), payload.path("partIndex").asInt(),
                    nullableText(payload, "image"));
        }

        /**
         * The id of the part's point: the name-based UUID of {@code quaia:document:<source>:<attachment or page id>:<page number of an
         * attachment, else body>:<part index>}.
         */
        public @NotNull PointId pointId() {
            return documentPointId(partIndex);
        }

        /** The part as the point to index: its id, its text to embed and itself as the payload. */
        public @NotNull IndexedRecord toIndexedRecord() {
            return new IndexedRecord(pointId(), text, this);
        }

        boolean attachment() {
            return contentKind == ContentKind.ATTACHMENT;
        }

        /** The document the part belongs to: its attachment, else its page. */
        @NotNull String documentKey() {
            return isNullOrEmpty(attachmentId) ? pageId : attachmentId;
        }

        /**
         * The point id of the first part of the part's attachment page, which alone carries the page image; empty for a part that is no
         * attachment page.
         */
        @NotNull Optional<String> pageImagePointId() {
            if (!attachment() || isNullOrEmpty(attachmentId) || pageNumber == null) {
                return Optional.empty();
            }
            return Optional.of(documentPointId(0).toString());
        }

        private PointId documentPointId(int index) {
            var scope = isNullOrEmpty(attachmentId) ? BODY_SCOPE : Objects.toString(pageNumber, MISSING_PAGE_NUMBER);
            return PointId.nameBased("quaia:document:%s:%s:%s:%d".formatted(source.payloadValue(), documentKey(), scope, index));
        }

        private static String text(JsonNode payload, String field) {
            return payload.path(field).isTextual() ? payload.path(field).asText() : "";
        }

        private static String nullableText(JsonNode payload, String field) {
            return payload.path(field).isTextual() ? payload.path(field).asText() : null;
        }

        private static List<String> nullableTexts(JsonNode payload, String field) {
            if (!payload.path(field).isArray()) {
                return null;
            }
            var texts = new ArrayList<String>();
            for (var value : payload.path(field)) {
                texts.add(value.asText());
            }
            return texts;
        }

        private static Integer nullableInteger(JsonNode payload, String field) {
            return payload.path(field).isIntegralNumber() ? payload.path(field).asInt() : null;
        }
    }

    /** What a stored part holds: a chunk of a page body, or a part of an attachment page. */
    public enum ContentKind {
        PAGE_BODY("page_body"),
        ATTACHMENT("attachment");

        private final String payloadValue;

        ContentKind(String payloadValue) {
            this.payloadValue = payloadValue;
        }

        /** The value of the {@code contentKind} field in the payload. */
        @JsonValue
        public @NotNull String payloadValue() {
            return payloadValue;
        }

        static @NotNull ContentKind fromPayloadValue(@NotNull String payloadValue) {
            return ATTACHMENT.payloadValue.equals(payloadValue) ? ATTACHMENT : PAGE_BODY;
        }
    }

    /** A system whose documents the sync stores in a collection of their own, from which reviews retrieve reference documentation. */
    public enum DocumentSource {
        CONFLUENCE("confluence", "Confluence"),
        SHAREPOINT("sharepoint", "SharePoint");

        private final String payloadValue;
        private final String displayName;

        DocumentSource(String payloadValue, String displayName) {
            this.payloadValue = payloadValue;
            this.displayName = displayName;
        }

        /** The name of the source as people know it, e.g. in a label or an error message. */
        public @NotNull String displayName() {
            return displayName;
        }

        /** The value of the {@code source} field in the payload of every point of this source. */
        @JsonValue
        public @NotNull String payloadValue() {
            return payloadValue;
        }

        boolean isRetrievalEnabled(@NotNull AgentConfig config) {
            return switch (this) {
                case CONFLUENCE -> config.documentRetrieval().confluenceEnabled();
                case SHAREPOINT -> config.documentRetrieval().sharepointEnabled();
            };
        }

        @NotNull String collection(@NotNull AgentConfig config) {
            return switch (this) {
                case CONFLUENCE -> config.qdrant().confluenceCollectionName();
                case SHAREPOINT -> config.qdrant().sharepointCollectionName();
            };
        }

        /**
         * The exact conditions a query of this source runs under: the source itself, so that a document stored in the wrong collection
         * never surfaces, and the scope fields of this source; the fields of the other source and the document name are not among them.
         */
        @NotNull List<FieldCondition> scopeConditions(@NotNull RetrievalScope scope) {
            var conditions = new ArrayList<FieldCondition>();
            conditions.add(new FieldCondition("source", new MatchValue(payloadValue)));
            switch (this) {
                case CONFLUENCE -> {
                    addCondition(conditions, "spaceKey", scope.spaceKey());
                    addCondition(conditions, "pageId", scope.pageId());
                }
                case SHAREPOINT -> {
                    addCondition(conditions, "driveId", scope.driveId());
                    // Every stored part lists each prefix of its folder path, so a folder matches its subfolders too.
                    addCondition(conditions, "folderAncestors", scope.folderPath());
                }
            }
            return List.copyOf(conditions);
        }

        private static void addCondition(List<FieldCondition> conditions, String field, String value) {
            if (value != null) {
                conditions.add(new FieldCondition(field, new MatchValue(value)));
            }
        }
    }
}
