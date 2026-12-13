// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.dto;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.dto.SyncRequest.ConfluenceSyncRequest;
import org.quaia.core.dto.SyncRequest.JiraSyncRequest;
import org.quaia.core.dto.SyncRequest.SharePointSyncRequest;
import org.quaia.core.utils.JsonMappers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SyncRequestTest {
    private static final String TWO_HUNDRED_CHARACTERS = "a".repeat(200);

    @Test
    void scopeId_shouldBeTheProjectKeyTheSpaceKeyOrTheDriveId() {
        assertThat(new JiraSyncRequest("PROJ").scopeId()).isEqualTo("PROJ");
        assertThat(new ConfluenceSyncRequest("~dev", 42L, "^spec", true).scopeId()).isEqualTo("~dev");
        assertThat(new SharePointSyncRequest("b!drive-1", "Docs", null).scopeId()).isEqualTo("b!drive-1");
    }

    @Nested
    class Jira {

        @ParameterizedTest
        @ValueSource(strings = {"P", "PROJ", "AB_1", "A2B"})
        void jiraSyncRequest_shouldAcceptAProjectKeyOfCapitalsDigitsAndUnderscores_startingWithACapital(String projectKey) {
            assertThat(new JiraSyncRequest(projectKey).cliArguments()).containsExactly("--project-key", projectKey);
        }

        @ParameterizedTest
        @ValueSource(strings = {"proj", "1PROJ", "_PROJ", "PRO-J", "PROJ\n", "PROJ OR 1=1", "PR\u00D6J"})
        void jiraSyncRequest_shouldRefuseAnyOtherProjectKey(String projectKey) {
            assertThatThrownBy(() -> new JiraSyncRequest(projectKey))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("projectKey '%s' does not match".formatted(projectKey));
        }

        @ParameterizedTest
        @NullAndEmptySource
        void jiraSyncRequest_shouldRequireAProjectKey(String projectKey) {
            assertThatThrownBy(() -> new JiraSyncRequest(projectKey))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("projectKey is required");
        }

        @Test
        void jiraSyncRequest_shouldBeReadFromACamelCaseBody() {
            assertThat(JsonMappers.fromData(Map.of("projectKey", "PROJ"), JiraSyncRequest.class))
                    .isEqualTo(new JiraSyncRequest("PROJ"));
        }
    }

    @Nested
    class Confluence {

        @ParameterizedTest
        @ValueSource(strings = {"DEV", "~jdoe", "~5f1a-b2.c_d~e", "dev.space"})
        void confluenceSyncRequest_shouldAcceptASpaceKey_withAtMostOneLeadingTilde(String spaceKey) {
            assertThatCode(() -> new ConfluenceSyncRequest(spaceKey, null, null, false)).doesNotThrowAnyException();
        }

        @ParameterizedTest
        @ValueSource(strings = {"DEV/../x", "DE V", "DEV?x=1", "DEV\n", "\u00E9t\u00E9"})
        void confluenceSyncRequest_shouldRefuseASpaceKeyWithOtherCharacters(String spaceKey) {
            assertThatThrownBy(() -> new ConfluenceSyncRequest(spaceKey, null, null, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("spaceKey '%s' does not match".formatted(spaceKey));
        }

        @ParameterizedTest
        @ValueSource(longs = {0, -1})
        void confluenceSyncRequest_shouldRefuseAPageIdThatIsNotPositive(long pageId) {
            assertThatThrownBy(() -> new ConfluenceSyncRequest("DEV", pageId, null, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("pageId %d is not a positive number".formatted(pageId));
        }

        @Test
        void cliArguments_shouldNameEveryGivenOption_inTheRunnersOrder() {
            var request = new ConfluenceSyncRequest("DEV", 42L, "\\.pdf$", true);

            assertThat(request.cliArguments()).containsExactly("--space-key", "DEV", "--page-id", "42",
                    "--attachment-name-pattern", "\\.pdf$", "--skip-page-body");
        }

        @Test
        void cliArguments_shouldLeaveOutTheOptionsNotGiven_andAnEmptyPattern() {
            assertThat(new ConfluenceSyncRequest("DEV", null, "", false).cliArguments()).containsExactly("--space-key", "DEV");
            assertThat(new ConfluenceSyncRequest("DEV", null, null, false).cliArguments()).containsExactly("--space-key", "DEV");
        }

        @Test
        void confluenceSyncRequest_shouldBeReadFromACamelCaseBody_withItsDefaults() {
            var request = JsonMappers.fromData(Map.of("spaceKey", "DEV", "pageId", 7), ConfluenceSyncRequest.class);

            assertThat(request).isEqualTo(new ConfluenceSyncRequest("DEV", 7L, null, false));
        }
    }

    @Nested
    class AttachmentPattern {

        @Test
        void attachmentNamePattern_shouldAcceptTwoHundredCharacters() {
            assertThatCode(() -> new ConfluenceSyncRequest("DEV", null, TWO_HUNDRED_CHARACTERS, false)).doesNotThrowAnyException();
        }

        @Test
        void attachmentNamePattern_shouldRefuseMoreThanTwoHundredCharacters() {
            assertThatThrownBy(() -> new SharePointSyncRequest("b!drive", null, "a".repeat(201)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Name pattern exceeds the 200-character limit.");
        }

        @ParameterizedTest
        @ValueSource(strings = {"(", "(a+)+", "\\Qx\\E"})
        void attachmentNamePattern_shouldRefuseAPatternTheNameRulesCannotUse(String pattern) {
            assertThatThrownBy(() -> new ConfluenceSyncRequest("DEV", null, pattern, false))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new SharePointSyncRequest("b!drive", null, pattern))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void attachmentNamePattern_shouldBeKept_whenEmpty() {
            assertThat(new SharePointSyncRequest("b!drive", null, "").attachmentNamePattern()).isEmpty();
        }
    }

    @Nested
    class SharePoint {

        @ParameterizedTest
        @ValueSource(strings = {"b!AbC-1_2.3", "x"})
        void sharePointSyncRequest_shouldAcceptADriveIdOfTheAllowedCharacters(String driveId) {
            assertThat(new SharePointSyncRequest(driveId, null, null).cliArguments()).containsExactly("--drive-id", driveId);
        }

        @Test
        void sharePointSyncRequest_shouldAcceptADriveIdOfTwoHundredCharacters_andRefuseALongerOne() {
            assertThatCode(() -> new SharePointSyncRequest(TWO_HUNDRED_CHARACTERS, null, null)).doesNotThrowAnyException();
            assertThatThrownBy(() -> new SharePointSyncRequest("a".repeat(201), null, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {"b!drive/items", "drive?x", "drive id", "drive%2F"})
        void sharePointSyncRequest_shouldRefuseADriveIdWithPathOrQueryCharacters(String driveId) {
            assertThatThrownBy(() -> new SharePointSyncRequest(driveId, null, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("driveId '%s' does not match".formatted(driveId));
        }

        @ParameterizedTest
        @NullAndEmptySource
        void sharePointSyncRequest_shouldRequireADriveId(String driveId) {
            assertThatThrownBy(() -> new SharePointSyncRequest(driveId, null, null)).hasMessage("driveId is required");
        }

        @Test
        void folderPath_shouldAcceptFiveHundredCharacters_countedAsCharacters_andRefuseMore() {
            var fiveHundredSymbols = "\uD83D\uDCC1".repeat(500);

            assertThatCode(() -> new SharePointSyncRequest("b!drive", fiveHundredSymbols, null)).doesNotThrowAnyException();
            assertThatThrownBy(() -> new SharePointSyncRequest("b!drive", "%sa".formatted(fiveHundredSymbols), null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("folderPath is longer than 500 characters");
        }

        @Test
        void cliArguments_shouldNameTheFolderAndThePattern_whenGiven() {
            var request = new SharePointSyncRequest("b!drive", "Specs/Archive", ".*\\.docx");

            assertThat(request.cliArguments()).containsExactly("--drive-id", "b!drive", "--folder-path", "Specs/Archive",
                    "--attachment-name-pattern", ".*\\.docx");
            assertThat(new SharePointSyncRequest("b!drive", "", "").cliArguments()).containsExactly("--drive-id", "b!drive");
        }
    }
}
