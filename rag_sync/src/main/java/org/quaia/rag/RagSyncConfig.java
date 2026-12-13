// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.rag;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.AgentConfig;

import java.time.Duration;
import java.util.List;

/** The settings of the RAG sync that no other service reads: the document ingestion and the test case index. */
@Singleton
public class RagSyncConfig extends AgentConfig {
    private static final int CHARACTERS_PER_TOKEN = 4;

    private final ConfigProperty<Integer> chunkMaxTokens;
    private final ConfigProperty<Long> maxAttachmentBytes;
    private final ConfigProperty<Integer> maxPagesPerDocument;
    private final ConfigProperty<Integer> renderDpi;
    private final ConfigProperty<Integer> maxImageDimension;
    private final ConfigProperty<Integer> ocrTextThresholdCharacters;
    private final ConfigProperty<String> ocrLanguages;
    private final ConfigProperty<List<String>> testCaseIndexStatuses;
    private final ConfigProperty<Integer> egressWaitSeconds;

    @Inject
    public RagSyncConfig() {
        this(System::getenv);
    }

    /** @param environment the environment variables the settings are read from */
    public RagSyncConfig(@NotNull Function<String, String> environment) {
        super(environment);
        this.chunkMaxTokens = loadPropertyAsInteger("rag.chunk.max.tokens", "RAG_CHUNK_MAX_TOKENS", false);
        this.maxAttachmentBytes = loadPropertyAsLong("rag.max.attachment.bytes", "RAG_MAX_ATTACHMENT_BYTES");
        this.maxPagesPerDocument = loadPropertyAsInteger("rag.max.pages.per.document", "RAG_MAX_PAGES_PER_DOCUMENT", false);
        this.renderDpi = loadPropertyAsInteger("rag.render.dpi", "RAG_RENDER_DPI", false);
        this.maxImageDimension = loadPropertyAsInteger("rag.max.image.dimension", "RAG_MAX_IMAGE_DIMENSION", false);
        this.ocrTextThresholdCharacters = loadPropertyAsInteger("rag.ocr.text.threshold.characters",
                "RAG_OCR_TEXT_THRESHOLD_CHARACTERS", false);
        this.ocrLanguages = loadPropertyAsString("rag.ocr.languages", "RAG_OCR_LANGUAGES", false);
        this.testCaseIndexStatuses = loadPropertyAsList("test.case.index.statuses", "TEST_CASE_INDEX_STATUSES");
        this.egressWaitSeconds = loadPropertyAsInteger("rag.sync.egress.wait.seconds", "RAG_SYNC_EGRESS_WAIT_SECONDS", false);
    }

    /** How long a sync job waits for its source system to accept a connection before it starts; zero starts at once. */
    public @NotNull Duration getEgressWait() {
        return Duration.ofSeconds(Math.max(0, egressWaitSeconds.value()));
    }

    /** The statuses of the test cases the test case index holds; empty for every status. */
    public @NotNull List<String> getTestCaseIndexStatuses() {
        return testCaseIndexStatuses.value();
    }

    /** The token budget of one chunk, its breadcrumb included. */
    public int getChunkMaxTokens() {
        return chunkMaxTokens.value();
    }

    /** The characters one token is estimated at when a chunk is measured against its token budget. */
    public int getCharactersPerToken() {
        return CHARACTERS_PER_TOKEN;
    }

    /** The character budget of one chunk, its breadcrumb included: the token budget at the estimated characters per token. */
    public int getChunkCharacterBudget() {
        return getChunkMaxTokens() * getCharactersPerToken();
    }

    /** The largest attachment, by its listed size, that is downloaded at all. */
    public long getMaxAttachmentBytes() {
        return maxAttachmentBytes.value();
    }

    /** The most pages of one document that are ingested; the true page count is recorded beyond it. */
    public int getMaxPagesPerDocument() {
        return maxPagesPerDocument.value();
    }

    /** The resolution at which a PDF page is rendered into its page image. */
    public int getRenderDpi() {
        return renderDpi.value();
    }

    /** The largest width or height of a page image. */
    public int getMaxImageDimension() {
        return maxImageDimension.value();
    }

    /** The fewest characters of native text below which a page counts as image-only and is read by OCR. */
    public int getOcrTextThresholdCharacters() {
        return ocrTextThresholdCharacters.value();
    }

    /** The OCR languages, as tessdata names joined by {@code +}, e.g. {@code script/Latin}. */
    public @NotNull String getOcrLanguages() {
        return ocrLanguages.value();
    }
}
