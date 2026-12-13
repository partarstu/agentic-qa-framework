// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.quaia.core.dto.SyncRequestFields.requireAtMost;
import static org.quaia.core.dto.SyncRequestFields.requireMatching;
import static org.quaia.core.dto.SyncRequestFields.requireUsableNamePattern;

/**
 * One validated request for a RAG sync, read from a route's body or the sync job's arguments; every field that reaches a query or a
 * REST path is checked here once, so each entry point refuses an invalid request alike.
 */
public sealed interface SyncRequest {

    /** The sync job's arguments that follow the source, e.g. {@code --project-key PROJ}. */
    @NotNull List<String> cliArguments();

    /** The id of the scope the request covers, which names its lock, cursor and outcome: a project or space key or a drive id. */
    @NotNull String scopeId();

    /** A sync of documents whose attachments a name pattern can narrow down. */
    sealed interface AttachmentFilteredSyncRequest extends SyncRequest {

        /** The name pattern of the attachments to sync, as {@link org.quaia.core.utils.NamePatterns} reads it; none or empty for all. */
        @Nullable String attachmentNamePattern();
    }

    /** The sync of one project's Jira issues or test cases. */
    record JiraSyncRequest(@NotNull String projectKey) implements SyncRequest {
        private static final Pattern PROJECT_KEY = Pattern.compile("[A-Z][A-Z0-9_]*");

        public JiraSyncRequest {
            requireMatching(projectKey, PROJECT_KEY, "projectKey");
        }

        @Override
        public @NotNull List<String> cliArguments() {
            return List.of("--project-key", projectKey);
        }

        @Override
        public @NotNull String scopeId() {
            return projectKey;
        }
    }

    /**
     * The sync of one Confluence space, or of one page of it.
     *
     * @param pageId       the one page to sync, a positive number; none for the whole space
     * @param skipPageBody whether only the attachments are synced, not the page bodies
     */
    record ConfluenceSyncRequest(@NotNull String spaceKey, @Nullable Long pageId, @Nullable String attachmentNamePattern,
                                 boolean skipPageBody) implements AttachmentFilteredSyncRequest {
        private static final Pattern SPACE_KEY = Pattern.compile("~?[A-Za-z0-9._~-]+");

        public ConfluenceSyncRequest {
            requireMatching(spaceKey, SPACE_KEY, "spaceKey");
            if (pageId != null && pageId <= 0) {
                throw new IllegalArgumentException("pageId %d is not a positive number".formatted(pageId));
            }
            requireUsableNamePattern(attachmentNamePattern);
        }

        @Override
        public @NotNull List<String> cliArguments() {
            var arguments = new ArrayList<>(List.of("--space-key", spaceKey));
            if (pageId != null) {
                arguments.addAll(List.of("--page-id", String.valueOf(pageId)));
            }
            if (attachmentNamePattern != null && !attachmentNamePattern.isEmpty()) {
                arguments.addAll(List.of("--attachment-name-pattern", attachmentNamePattern));
            }
            if (skipPageBody) {
                arguments.add("--skip-page-body");
            }
            return List.copyOf(arguments);
        }

        @Override
        public @NotNull String scopeId() {
            return spaceKey;
        }
    }

    /**
     * The sync of one SharePoint drive, or of one folder of it.
     *
     * @param driveId    the drive's id, which reaches the Graph REST path, so it holds no path or query characters
     * @param folderPath the one folder to sync; none for the whole drive
     */
    record SharePointSyncRequest(@NotNull String driveId, @Nullable String folderPath, @Nullable String attachmentNamePattern)
            implements AttachmentFilteredSyncRequest {
        private static final Pattern DRIVE_ID = Pattern.compile("[A-Za-z0-9!._-]{1,200}");
        private static final int MAX_FOLDER_PATH_LENGTH = 500;

        public SharePointSyncRequest {
            requireMatching(driveId, DRIVE_ID, "driveId");
            requireAtMost(folderPath, MAX_FOLDER_PATH_LENGTH, "folderPath");
            requireUsableNamePattern(attachmentNamePattern);
        }

        @Override
        public @NotNull List<String> cliArguments() {
            var arguments = new ArrayList<>(List.of("--drive-id", driveId));
            if (folderPath != null && !folderPath.isEmpty()) {
                arguments.addAll(List.of("--folder-path", folderPath));
            }
            if (attachmentNamePattern != null && !attachmentNamePattern.isEmpty()) {
                arguments.addAll(List.of("--attachment-name-pattern", attachmentNamePattern));
            }
            return List.copyOf(arguments);
        }

        @Override
        public @NotNull String scopeId() {
            return driveId;
        }
    }
}
