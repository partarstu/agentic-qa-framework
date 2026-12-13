// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * @param attachmentSkipPostfix the postfix of a file stem that keeps a Jira attachment from the model, compared ignoring case; empty when
 *                              none is skipped
 * @param attachmentMaxBytes    the size limit of a Jira attachment handed to the model, in bytes
 * @param additionalFieldIds    the IDs of the Jira custom fields an agent fetches with the issue as part of its content, in the configured
 *                              order
 */
public record JiraSettings(@NotNull Optional<String> url, @NotNull Optional<String> username, @NotNull Optional<String> apiToken,
                           @NotNull String attachmentSkipPostfix, int attachmentMaxBytes, @NotNull Duration attachmentDownloadTimeout,
                           @NotNull List<String> additionalFieldIds) {
    private static final Pattern CUSTOM_FIELD_ID = Pattern.compile("customfield_\\p{Nd}+");

    @Override
    public @NotNull String toString() {
        return "JiraSettings[url=%s, username=%s]".formatted(url, username);
    }

    public static @NotNull JiraSettings load(@NotNull ConfigSource source) {
        return new JiraSettings(
                ConfigSource.nonBlank(source.loadPropertyAsString("jira.url", "JIRA_URL", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("jira.username", "JIRA_USERNAME", false)),
                ConfigSource.nonBlank(source.loadPropertyAsString("jira.api.token", "JIRA_API_TOKEN", true)),
                source.loadPropertyKeepingBlank("jira.attachment.skip.postfix", "JIRA_ATTACHMENT_SKIP_POSTFIX").value(),
                source.loadPropertyAsInteger("jira.attachment.max.bytes", "JIRA_ATTACHMENT_MAX_BYTES", false).value(),
                ConfigSource.secondsToDuration(source.loadPropertyAsDouble(
                        "jira.attachment.download.timeout.seconds", "JIRA_ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS", false).value()),
                source.loadProperty("jira.additional.field.ids", "JIRA_ADDITIONAL_FIELD_IDS", JiraSettings::parseCustomFieldIds, false)
                        .value());
    }

    private static List<String> parseCustomFieldIds(String commaSeparatedIds) {
        var fieldIds = new LinkedHashSet<String>();
        for (var fieldId : ConfigSource.parseList(commaSeparatedIds)) {
            if (!CUSTOM_FIELD_ID.matcher(fieldId).matches()) {
                throw new IllegalArgumentException(("JIRA_ADDITIONAL_FIELD_IDS entry '%s' is not a valid Jira custom field ID " +
                        "(expected 'customfield_' followed by digits).").formatted(fieldId));
            }
            fieldIds.add(fieldId);
        }
        return List.copyOf(fieldIds);
    }
}
