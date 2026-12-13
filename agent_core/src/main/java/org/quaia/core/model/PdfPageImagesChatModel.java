// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.model;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.dto.DocumentConversionCall.PageImagesAnswer;
import org.quaia.core.clients.HttpCalls.HttpCallException;
import org.quaia.core.clients.conversion.DocumentConversionClient;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * A chat model for a provider that cannot read a PDF: in every user message it replaces each PDF by its pages as images, each after a
 * "Page N of M" label, which the document conversion service renders; a PDF that cannot be rendered is left out and logged.
 */
final class PdfPageImagesChatModel implements ChatModel, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PdfPageImagesChatModel.class);
    private static final String PNG_MEDIA_TYPE = "image/png";
    private static final String PAGE_LABEL = "Page %d of %d";
    private static final String UNRENDERED_PAGE_LABEL = "Page %d of %d (it could not be rendered)";
    private static final String OMITTED_PAGES_LABEL = "Pages %d to %d of %d are left out.";

    private final ChatModel delegate;
    private final PageImageSource pageImages;

    PdfPageImagesChatModel(@NotNull ChatModel delegate, @NotNull PageImageSource pageImages) {
        this.delegate = delegate;
        this.pageImages = pageImages;
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest, ChatRequestOptions options) {
        if (chatRequest.messages().stream().noneMatch(PdfPageImagesChatModel::hasPdf)) {
            return delegate.chat(chatRequest, options);
        }
        var messages = chatRequest.messages().stream().map(this::withPageImages).toList();
        return delegate.chat(chatRequest.toBuilder().messages(messages).build(), options);
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public void close() throws Exception {
        if (delegate instanceof AutoCloseable closeableDelegate) {
            closeableDelegate.close();
        }
    }

    private static boolean hasPdf(ChatMessage message) {
        return message instanceof UserMessage userMessage && userMessage.contents().stream().anyMatch(PdfFileContent.class::isInstance);
    }

    private ChatMessage withPageImages(ChatMessage message) {
        if (!(message instanceof UserMessage userMessage) || !hasPdf(userMessage)) {
            return message;
        }
        var contents = new ArrayList<Content>();
        for (var content : userMessage.contents()) {
            if (content instanceof PdfFileContent pdf) {
                contents.addAll(pagesOf(pdf));
            } else {
                contents.add(content);
            }
        }
        return userMessage.toBuilder().contents(contents).build();
    }

    private List<Content> pagesOf(PdfFileContent pdf) {
        var base64Pdf = pdf.pdfFile().base64Data();
        if (base64Pdf == null) {
            LOG.error("A PDF given by its URL cannot be rendered as page images for a model without PDF input; it is left out.");
            return List.of();
        }
        return pageImages.of(base64Pdf).map(PdfPageImagesChatModel::labelledPages).orElse(List.of());
    }

    private static List<Content> labelledPages(PageImagesAnswer answer) {
        var pages = Objects.requireNonNull(answer.pages());
        var total = answer.totalPageCount();
        var contents = new ArrayList<Content>(pages.size() * 2 + 1);
        for (int index = 0; index < pages.size(); index++) {
            var image = pages.get(index);
            if (image == null) {
                contents.add(TextContent.from(UNRENDERED_PAGE_LABEL.formatted(index + 1, total)));
                continue;
            }
            contents.add(TextContent.from(PAGE_LABEL.formatted(index + 1, total)));
            contents.add(ImageContent.from(Base64.getEncoder().encodeToString(image), PNG_MEDIA_TYPE));
        }
        if (pages.size() < total) {
            contents.add(TextContent.from(OMITTED_PAGES_LABEL.formatted(pages.size() + 1, total, total)));
        }
        return contents;
    }

    /**
     * The page images of PDFs from the document conversion service, kept in a bounded cache, because an agent sends the same PDF with
     * every turn of its conversation; it is thread-safe.
     */
    static final class PageImageSource {
        private static final long MAX_CACHED_IMAGE_BYTES = 64L * 1024 * 1024;
        private static final Duration CACHE_EXPIRY = Duration.ofMinutes(30);

        private final DocumentConversionClient conversion;
        private final Cache<String, PageImagesAnswer> renderedPdfs = CacheBuilder.newBuilder()
                .maximumWeight(MAX_CACHED_IMAGE_BYTES)
                .weigher((String _, PageImagesAnswer answer) -> imageBytesOf(answer))
                .expireAfterAccess(CACHE_EXPIRY)
                .build();

        PageImageSource(@NotNull DocumentConversionClient conversion) {
            this.conversion = conversion;
        }

        /** The page images of the PDF, empty when the service is not configured or failed, which is logged. */
        @NotNull Optional<PageImagesAnswer> of(@NotNull String base64Pdf) {
            if (!conversion.isConfigured()) {
                LOG.error("A PDF is left out for a model without PDF input: its pages need the document conversion service, whose URL "
                        + "(DOCUMENT_CONVERSION_SERVICE_URL) is not configured.");
                return Optional.empty();
            }
            var key = sha256(base64Pdf);
            var cached = renderedPdfs.getIfPresent(key);
            if (cached != null) {
                return Optional.of(cached);
            }
            try {
                var answer = conversion.toPageImages(Base64.getDecoder().decode(base64Pdf));
                logOmittedPages(answer);
                renderedPdfs.put(key, answer);
                return Optional.of(answer);
            } catch (HttpCallException | IllegalStateException | IllegalArgumentException e) {
                LOG.error("A PDF is left out for a model without PDF input: rendering its pages failed.", e);
                return Optional.empty();
            }
        }

        private static void logOmittedPages(PageImagesAnswer answer) {
            var rendered = Objects.requireNonNull(answer.pages()).size();
            if (rendered < answer.totalPageCount()) {
                LOG.error("A PDF has {} pages; a model without PDF input gets only the first {} of them.", answer.totalPageCount(),
                        rendered);
            }
        }

        private static int imageBytesOf(PageImagesAnswer answer) {
            var bytes = Objects.requireNonNull(answer.pages()).stream().filter(Objects::nonNull).mapToLong(page -> page.length).sum();
            return (int) Math.min(bytes, Integer.MAX_VALUE);
        }

        private static String sha256(String text) {
            try {
                return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("Every Java runtime provides SHA-256", e);
            }
        }
    }
}
