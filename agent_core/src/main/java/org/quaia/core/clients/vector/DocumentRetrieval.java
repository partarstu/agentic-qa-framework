// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.clients.vector;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.CharMatcher;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.AgentConfig;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.vector.DocumentPage.DocumentSource;
import org.quaia.core.clients.vector.DocumentPage.Part;
import org.quaia.core.clients.vector.VectorFilter.FieldCondition;
import org.quaia.core.clients.vector.VectorFilter.MatchAny;
import org.quaia.core.clients.vector.VectorSearch.VectorQuery;
import org.quaia.core.manager.BudgetManager;
import org.quaia.core.utils.TaskContext;
import org.quaia.core.utils.TaskContext.Failure;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;

import static com.google.common.base.Strings.emptyToNull;
import static com.google.common.base.Strings.isNullOrEmpty;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;

/**
 * Retrieves the reference documentation of a review from every enabled document source: the attachment pages and page passages most
 * similar to the query texts within an optional scope, with the image of every attachment page; it is thread-safe.
 */
public final class DocumentRetrieval {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentRetrieval.class);
    // The fields a hit carries; the heavy page image is read only for the pages that are returned.
    static final List<String> HIT_PAYLOAD_FIELDS = List.of("source", "spaceKey", "pageId", "pageTitle", "pageUrl", "folderPath",
            "attachmentId", "attachmentName", "contentKind", "documentName", "breadcrumb", "text", "pageNumber", "pageCount", "partIndex");
    private static final String DOCUMENT_NAME_FIELD = "documentName";
    private static final String IMAGE_FIELD = "image";
    private static final String IMAGE_MEDIA_TYPE = "image/png";
    private static final String DRIVE_ROOT = "(drive root)";
    /** What the header of every retrieved part starts with, followed by its label. */
    public static final String HEADER_PREFIX = "Reference documentation: ";

    private final VectorSearch vectorSearch;
    private final AgentConfig config;
    private final BudgetManager budgetManager;

    DocumentRetrieval(@NotNull VectorSearch vectorSearch, @NotNull AgentConfig config, @NotNull BudgetManager budgetManager) {
        this.vectorSearch = vectorSearch;
        this.config = config;
        this.budgetManager = budgetManager;
    }

    /**
     * Queries every enabled source at the same time and returns the pages of the best documents, merged by rank across the sources.
     *
     * @return no pages when no source is enabled or nothing is similar enough
     * @throws DocumentRetrievalException if a source fails, so that no review runs on part of the documentation
     */
    public @NotNull List<DocumentPage> retrieve(@NotNull List<String> queryTexts, @NotNull RetrievalScope scope) {
        var sources = Arrays.stream(DocumentSource.values()).filter(source -> source.isRetrievalEnabled(config)).toList();
        if (sources.isEmpty()) {
            LOG.warn("No document source has retrieval enabled; returning no reference documentation.");
            return List.of();
        }
        var documentsPerSource = inEverySource(sources, source -> documentsOf(source, queryTexts, scope));
        var documents = interleave(List.copyOf(documentsPerSource.values()));
        var pages = documents.subList(0, Math.min(config.documentRetrieval().maxResults(), documents.size())).stream()
                .flatMap(List::stream)
                .toList();
        return withPageImages(pages);
    }

    /**
     * The model content of the pages: per page a header text with its {@link #label(Part)}, then the page image, else the page text; a page
     * with neither is left out with its header and its label.
     */
    public static @NotNull ReferenceDocumentation assemble(@NotNull List<DocumentPage> pages) {
        var contents = new ArrayList<Content>(pages.size() * 2);
        var labels = new ArrayList<String>(pages.size());
        for (var page : pages) {
            Content pageContent;
            if (page.image() != null) {
                pageContent = ImageContent.from(page.image(), IMAGE_MEDIA_TYPE);
            } else if (!page.part().text().isEmpty()) {
                pageContent = TextContent.from(page.part().text());
            } else {
                continue;
            }
            var label = label(page.part());
            labels.add(label);
            contents.add(TextContent.from(HEADER_PREFIX + label));
            contents.add(pageContent);
        }
        return new ReferenceDocumentation(contents, labels);
    }

    /**
     * What identifies the part and its document: the file name and page number (with the page count when known) of an attachment page, or
     * the page title, section headings and passage number of a page passage, then its source, space or folder, owning page and link.
     */
    public static @NotNull String label(@NotNull Part part) {
        var details = new ArrayList<String>();
        details.add("source: %s".formatted(part.source().displayName()));
        switch (part.source()) {
            case SHAREPOINT -> details.add("folder: %s".formatted(isNullOrEmpty(part.folderPath()) ? DRIVE_ROOT : part.folderPath()));
            case CONFLUENCE -> {
                details.add("space: %s".formatted(part.spaceKey()));
                if (part.attachment()) {
                    details.add("Confluence page: %s".formatted(part.pageTitle()));
                }
            }
        }
        if (!part.attachment() && !isNullOrEmpty(part.pageUrl())) {
            details.add("URL: %s".formatted(part.pageUrl()));
        }
        return "%s (%s)".formatted(identification(part), String.join("; ", details));
    }

    private List<List<Part>> documentsOf(DocumentSource source, List<String> queryTexts, RetrievalScope scope) {
        var conditions = new ArrayList<>(source.scopeConditions(scope));
        if (scope.documentName() != null) {
            var matchingNames = matchingDocumentNames(source, conditions, scope.documentName());
            if (matchingNames.isEmpty()) {
                LOG.info("No {} document name contains the referenced name; returning an empty result without a query.",
                        source.payloadValue());
                return List.of();
            }
            conditions.add(new FieldCondition(DOCUMENT_NAME_FIELD, new MatchAny(matchingNames)));
        }
        int pagesPerDocument = config.documentRetrieval().maxRetrievedPagesPerDocument();
        var query = new VectorQuery(source.collection(config), queryTexts, new VectorFilter(conditions, List.of()),
                config.documentRetrieval().maxResults() * pagesPerDocument, config.documentRetrieval().minSimilarityScore(), false,
                HIT_PAYLOAD_FIELDS);
        var parts = vectorSearch.search(query).stream().map(hit -> Part.fromPayload(source, hit.payload())).toList();
        return groupIntoDocuments(parts, pagesPerDocument, config.documentRetrieval().maxResults());
    }

    // Qdrant has no substring filter, so the names are matched here and the query filters by the exact names that matched.
    private List<String> matchingDocumentNames(DocumentSource source, List<FieldCondition> conditions, String documentName) {
        var referencedName = documentName.toLowerCase(Locale.ROOT);
        var names = storedDocumentNames(source, new VectorFilter(conditions, List.of()));
        var matching = List.copyOf(names.stream().filter(name -> name.toLowerCase(Locale.ROOT).contains(referencedName))
                .collect(toCollection(TreeSet::new)));
        LOG.info("The referenced document name matched {} of {} {} name(s).", matching.size(), names.size(), source.payloadValue());
        return matching;
    }

    private List<String> storedDocumentNames(DocumentSource source, VectorFilter scopeFilter) {
        return vectorSearch.scrollPayloads(source.collection(config), scopeFilter, List.of(DOCUMENT_NAME_FIELD)).stream()
                .map(payload -> payload.path(DOCUMENT_NAME_FIELD).asText(""))
                .filter(name -> !name.isEmpty())
                .toList();
    }

    // The hits come best first, so the first hit of a page or passage is its best-ranked part, and the documents come in the order of their
    // best page or passage.
    private static List<List<Part>> groupIntoDocuments(List<Part> hits, int pagesPerDocument, int maxDocuments) {
        var bestPartPerPage = new LinkedHashMap<PageKey, Part>();
        hits.forEach(part -> bestPartPerPage.putIfAbsent(PageKey.of(part), part));
        var documents = new LinkedHashMap<String, List<Part>>();
        for (var part : bestPartPerPage.values()) {
            var documentPages = documents.computeIfAbsent(part.documentKey(), _ -> new ArrayList<>());
            if (documentPages.size() < pagesPerDocument) {
                documentPages.add(part);
            }
        }
        return documents.values().stream().limit(maxDocuments).map(List::copyOf).toList();
    }

    static <T> List<T> interleave(List<List<T>> rankedLists) {
        var merged = new ArrayList<T>();
        int longest = rankedLists.stream().mapToInt(List::size).max().orElse(0);
        for (int rank = 0; rank < longest; rank++) {
            for (var list : rankedLists) {
                if (rank < list.size()) {
                    merged.add(list.get(rank));
                }
            }
        }
        return merged;
    }

    private List<DocumentPage> withPageImages(List<Part> parts) {
        var sources = parts.stream().map(Part::source).distinct().toList();
        var imagesPerSource = inEverySource(sources, source -> pageImages(source, parts));
        return parts.stream()
                .map(part -> new DocumentPage(part, part.pageImagePointId().map(imagesPerSource.get(part.source())::get).orElse(null)))
                .toList();
    }

    // A failed read leaves the pages on their text, since a page image only refines what the text already holds.
    private Map<String, String> pageImages(DocumentSource source, List<Part> parts) {
        var pointIds = parts.stream().filter(part -> part.source() == source).flatMap(part -> part.pageImagePointId().stream()).toList();
        if (pointIds.isEmpty()) {
            return Map.of();
        }
        Map<String, JsonNode> payloads;
        try {
            payloads = vectorSearch.retrievePayloads(source.collection(config), pointIds);
        } catch (HttpCallException | UncheckedIOException e) {
            LOG.error("Failed to fetch {} page image(s); the pages fall back to their text.", pointIds.size(), e);
            return Map.of();
        }
        var images = new LinkedHashMap<String, String>();
        payloads.forEach((pointId, payload) -> {
            var image = payload.path(IMAGE_FIELD).asText("");
            if (!image.isEmpty()) {
                normalizedBase64(pointId, image).ifPresent(normalized -> images.put(pointId, normalized));
            }
        });
        return images;
    }

    // The stored Base64 may carry line breaks or other characters outside its alphabet; the model gets it in the basic alphabet only.
    private static Optional<String> normalizedBase64(String pointId, String image) {
        try {
            return Optional.of(Base64.getEncoder().encodeToString(Base64.getMimeDecoder().decode(image)));
        } catch (IllegalArgumentException e) {
            LOG.error("The page image of point {} is no valid Base64; the page falls back to its text.", pointId, e);
            return Optional.empty();
        }
    }

    private <T> Map<DocumentSource, T> inEverySource(List<DocumentSource> sources, Function<DocumentSource, T> work) {
        var results = new EnumMap<DocumentSource, T>(DocumentSource.class);
        var failures = TaskContext.capture(budgetManager).runForEachSettled(sources, work, results::put);
        for (var failure : failures) {
            LOG.error("{} document retrieval failed.", failure.element().payloadValue(), failure.cause());
        }
        if (!failures.isEmpty()) {
            throw retrievalFailure(failures);
        }
        return results;
    }

    private static DocumentRetrievalException retrievalFailure(List<Failure<DocumentSource>> failures) {
        var names = failures.stream().map(failure -> failure.element().displayName()).collect(joining(", "));
        var exception = new DocumentRetrievalException("Document retrieval failed for: %s.".formatted(names), failures.getFirst().cause());
        failures.subList(1, failures.size()).forEach(failure -> exception.addSuppressed(failure.cause()));
        return exception;
    }

    private static String identification(Part part) {
        if (!part.attachment()) {
            return "%s, passage %d".formatted(isNullOrEmpty(part.breadcrumb()) ? part.pageTitle() : part.breadcrumb(),
                    part.partIndex() + 1);
        }
        var ofTotal = part.pageCount() == null || part.pageCount() == 0 ? "" : " of %d".formatted(part.pageCount());
        return "%s, page %d%s".formatted(part.attachmentName(), part.pageNumber(), ofTotal);
    }

    // An attachment page is its attachment and page number; a passage is its page, or its document without a page id, and its index.
    private record PageKey(@Nullable String item, @Nullable Integer pageNumber, @Nullable Integer passageIndex) {

        static PageKey of(Part part) {
            return part.attachment()
                    ? new PageKey(part.attachmentId(), part.pageNumber(), null)
                    : new PageKey(part.pageId().isEmpty() ? part.documentName() : part.pageId(), null, part.partIndex());
        }
    }

    /** The model content of the retrieved pages and passages, and the label of each of them that reaches the model, in their order. */
    public record ReferenceDocumentation(@NotNull List<Content> contents, @NotNull List<String> labels) {
        public static final ReferenceDocumentation NONE = new ReferenceDocumentation(List.of(), List.of());

        public ReferenceDocumentation {
            contents = List.copyOf(contents);
            labels = List.copyOf(labels);
        }
    }

    /** A document retrieval failed in at least one source, so no reference documentation is returned at all. */
    public static final class DocumentRetrievalException extends RuntimeException {

        DocumentRetrievalException(@NotNull String message, @NotNull Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The optional scope of a document retrieval; each source applies only its own fields, and the document name applies to both.
     * An empty field counts as absent, and the folder path is relative to its drive, without leading or trailing slashes.
     *
     * @param spaceKey     the Confluence space
     * @param pageId       the Confluence page
     * @param documentName a name the attachment file name or page title must contain, ignoring case
     * @param driveId      the SharePoint drive
     * @param folderPath   the SharePoint folder, its subfolders included
     */
    public record RetrievalScope(@Nullable String spaceKey, @Nullable String pageId, @Nullable String documentName,
                                 @Nullable String driveId, @Nullable String folderPath) {
        public static final RetrievalScope UNSCOPED = new RetrievalScope(null, null, null, null, null);

        public RetrievalScope {
            spaceKey = emptyToNull(spaceKey);
            pageId = emptyToNull(pageId);
            documentName = emptyToNull(documentName);
            driveId = emptyToNull(driveId);
            folderPath = folderPath == null ? null : emptyToNull(CharMatcher.is('/').trimFrom(folderPath));
        }
    }
}
