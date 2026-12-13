// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quaia.core.AgentConfig;
import org.quaia.core.error.RetryPolicy;
import org.quaia.core.model.ModelFactory.ThinkingEffort;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.withEnvironment;

class ConfigSourceTest {
    private static final String THINKING_KEY = "some.agent.thinking.level";
    private static final String THINKING_VARIABLE = "SOME_AGENT_THINKING_LEVEL";
    private static final String FLAG_KEY = "some.flag.setting";
    private static final String FLAG_VARIABLE = "SOME_FLAG_SETTING";
    private static final String LIST_KEY = "some.list.setting";
    private static final String LIST_VARIABLE = "SOME_LIST_SETTING";
    private static final String ENUM_KEY = "some.enum.setting";
    private static final String ENUM_VARIABLE = "SOME_ENUM_SETTING";
    private static final String LONG_KEY = "some.long.setting";
    private static final String LONG_VARIABLE = "SOME_LONG_SETTING";

    private final AgentConfig config = new AgentConfig();

    private enum SampleProvider {
        GOOGLE, OPENAI, GROQ, ANTHROPIC, HCOMPANY, QWEN
    }

    @Test
    void secretVariableNames_shouldNameTheVariablesLoadedAsSecrets_andNoOther() {
        var configured = withEnvironment(Map.of());

        assertThat(configured.secretVariableNames()).contains("AGENT_AUTH_TOKEN", "ANTHROPIC_API_KEY", "ANTHROPIC_ENDPOINT", "GROQ_ENDPOINT",
                "HCOMPANY_ENDPOINT", "OPENAI_ENDPOINT", "QWEN_ENDPOINT").doesNotContain("MODEL_NAME");
        configured.loadPropertyAsString(FLAG_KEY, "SOME_SECRET_SETTING", true);
        configured.loadPropertyAsString(FLAG_KEY, "SOME_PLAIN_SETTING", false);
        assertThat(configured.secretVariableNames()).contains("SOME_SECRET_SETTING").doesNotContain("SOME_PLAIN_SETTING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai", "OpenAI", "OPENAI"})
    void loadPropertyAsEnum_shouldTakeTheConstantTheValueNamesInAnyCase(String value) {
        var configured = withEnvironment(Map.of(ENUM_VARIABLE, value));

        assertThat(configured.loadPropertyAsEnum(ENUM_KEY, ENUM_VARIABLE, SampleProvider.class).value())
                .isEqualTo(SampleProvider.OPENAI);
    }

    @Test
    void loadPropertyAsEnum_shouldTakeTheFilesValue_whenTheVariableIsBlank() {
        var configured = withEnvironment(Map.of(ENUM_VARIABLE, " "));

        assertThat(configured.loadPropertyAsEnum(ENUM_KEY, ENUM_VARIABLE, SampleProvider.class).value())
                .isEqualTo(SampleProvider.QWEN);
    }

    @Test
    void loadPropertyAsEnum_shouldFailNamingTheValueAndTheSupportedConstants_whenTheValueNamesNone() {
        var configured = withEnvironment(Map.of(ENUM_VARIABLE, "unknown"));

        assertThatThrownBy(() -> configured.loadPropertyAsEnum(ENUM_KEY, ENUM_VARIABLE, SampleProvider.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SOME_ENUM_SETTING must be one of [google, openai, groq, anthropic, hcompany, qwen], got 'unknown'");
    }

    @Test
    void loadEnumKeepingBlank_shouldFailNamingTheVariable_whenTheVariableIsSetBlank_andTakeTheFilesValueOtherwise() {
        assertThat(config.loadEnumKeepingBlank(ENUM_KEY, ENUM_VARIABLE, SampleProvider.class).value())
                .isEqualTo(SampleProvider.QWEN);
        assertThatThrownBy(() -> withEnvironment(Map.of(ENUM_VARIABLE, " "))
                .loadEnumKeepingBlank(ENUM_KEY, ENUM_VARIABLE, SampleProvider.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SOME_ENUM_SETTING must be one of [google, openai, groq, anthropic, hcompany, qwen], got ''");
    }

    @Test
    void loadPropertyAsLong_shouldTakeTheVariable_andFailNamingThePropertyWhenItIsNoLongInteger() {
        assertThat(withEnvironment(Map.of(LONG_VARIABLE, "5000000000")).loadPropertyAsLong(LONG_KEY, LONG_VARIABLE).value())
                .isEqualTo(5_000_000_000L);
        assertThatThrownBy(() -> withEnvironment(Map.of(LONG_VARIABLE, "5.5")).loadPropertyAsLong(LONG_KEY, LONG_VARIABLE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The value of property 'some.long.setting' is not a correct number:5.5");
    }

    @Test
    void loadPropertyAsFlag_shouldTakeTheFilesValue_whenTheVariableIsUnsetOrBlank() {
        assertThat(config.loadPropertyAsFlag(FLAG_KEY, FLAG_VARIABLE).value()).isTrue();
        assertThat(withEnvironment(Map.of(FLAG_VARIABLE, " ")).loadPropertyAsFlag(FLAG_KEY, FLAG_VARIABLE).value()).isTrue();
        assertThat(withEnvironment(Map.of(FLAG_VARIABLE, "false")).loadPropertyAsFlag(FLAG_KEY, FLAG_VARIABLE).value()).isFalse();
    }

    @Test
    void loadFlagKeepingBlank_shouldBeOff_whenTheVariableIsSetBlank_andTakeTheFilesValueOtherwise() {
        assertThat(config.loadFlagKeepingBlank(FLAG_KEY, FLAG_VARIABLE).value()).isTrue();
        assertThat(withEnvironment(Map.of(FLAG_VARIABLE, " ")).loadFlagKeepingBlank(FLAG_KEY, FLAG_VARIABLE).value()).isFalse();
        assertThat(withEnvironment(Map.of(FLAG_VARIABLE, "1")).loadFlagKeepingBlank(FLAG_KEY, FLAG_VARIABLE).value()).isTrue();
    }

    @Test
    void loadPropertyAsList_shouldTrimTheItemsAndDropTheBlankOnes() {
        assertThat(config.loadPropertyAsList(LIST_KEY, LIST_VARIABLE).value()).containsExactly("first", "second");
        assertThat(withEnvironment(Map.of(LIST_VARIABLE, "Closed, Done ,,")).loadPropertyAsList(LIST_KEY, LIST_VARIABLE).value())
                .containsExactly("Closed", "Done");
    }

    @Test
    void loadPropertyAsList_shouldTakeTheFilesList_whenTheVariableIsBlank() {
        assertThat(withEnvironment(Map.of(LIST_VARIABLE, " ")).loadPropertyAsList(LIST_KEY, LIST_VARIABLE).value())
                .containsExactly("first", "second");
    }

    @Test
    void loadListKeepingBlank_shouldBeEmpty_whenTheVariableIsSetBlank_andTakeTheFilesListOtherwise() {
        assertThat(config.loadListKeepingBlank(LIST_KEY, LIST_VARIABLE).value()).containsExactly("first", "second");
        assertThat(withEnvironment(Map.of(LIST_VARIABLE, " ")).loadListKeepingBlank(LIST_KEY, LIST_VARIABLE).value()).isEmpty();
    }

    @Test
    void loadPropertyAsString_shouldTakeTheTrimmedVariable_andTheFilesValueWhenTheVariableIsBlank() {
        assertThat(withEnvironment(Map.of("MODEL_NAME", " some-model ")).loadPropertyAsString("model.name", "MODEL_NAME", false).value())
                .isEqualTo("some-model");
        assertThat(withEnvironment(Map.of("MODEL_NAME", " ")).loadPropertyAsString("model.name", "MODEL_NAME", false).value())
                .isEqualTo("anthropic:claude-haiku-5-5");
    }

    @Test
    void requirePositive_shouldReturnAPositiveValue() {
        assertThat(ConfigSource.requirePositive("some.setting", 1)).isEqualTo(1);
    }

    @Test
    void loadThinkingEffort_shouldGiveTheFilesEffort_whenTheVariableIsUnsetOrBlank() {
        assertThat(config.loadThinkingEffort(THINKING_KEY, THINKING_VARIABLE).value()).isEqualTo(ThinkingEffort.LOW);
        assertThat(withEnvironment(Map.of(THINKING_VARIABLE, "  ")).loadThinkingEffort(THINKING_KEY, THINKING_VARIABLE).value())
                .isEqualTo(ThinkingEffort.LOW);
    }

    @Test
    void loadThinkingEffort_shouldFailNamingTheKeyAndTheVariable_whenNoFileDefinesTheSetting() {
        assertThatThrownBy(() -> config.loadThinkingEffort("unset.thinking", THINKING_VARIABLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("The setting 'unset.thinking' (environment variable 'SOME_AGENT_THINKING_LEVEL') is defined in neither "
                        + "config.properties nor agent-core.properties");
    }

    @Test
    void loadProperty_shouldBeEmpty_whenTheKeyIsBlankInEveryFile() {
        assertThat(config.loadProperty("source.url", "SOURCE_URL", value -> value, false).value()).isEmpty();
    }

    @Test
    void getPropertyKeepingBlank_shouldKeepTheModuleFilesBlankValue_andBeEmptyForAKeyNoFileDefines() {
        assertThat(config.getPropertyKeepingBlank("some.blank.setting", "SOME_BLANK_SETTING")).contains("");
        assertThat(config.getPropertyKeepingBlank("undefined.setting", "UNDEFINED_SETTING")).isEmpty();
    }

    @Test
    void loaders_shouldFailNamingTheKeyAndTheVariable_whenNoFileDefinesTheSetting() {
        var message = "The setting 'undefined.setting' (environment variable 'UNDEFINED_SETTING') is defined in neither "
                + "config.properties nor agent-core.properties";

        assertThatThrownBy(() -> config.loadProperty("undefined.setting", "UNDEFINED_SETTING", value -> value, false))
                .isInstanceOf(IllegalStateException.class).hasMessage(message);
        assertThatThrownBy(() -> config.loadPropertyAsInteger("undefined.setting", "UNDEFINED_SETTING", false))
                .isInstanceOf(IllegalStateException.class).hasMessage(message);
        assertThatThrownBy(() -> config.loadPropertyKeepingBlank("undefined.setting", "UNDEFINED_SETTING"))
                .isInstanceOf(IllegalStateException.class).hasMessage(message);
        assertThatThrownBy(() -> config.loadPropertyAsDouble("undefined.setting", "UNDEFINED_SETTING", false))
                .isInstanceOf(IllegalStateException.class).hasMessage(message);
        assertThatThrownBy(() -> config.loadPropertyAsEnum("undefined.setting", "UNDEFINED_SETTING", SampleProvider.class))
                .isInstanceOf(IllegalStateException.class).hasMessage(message);
    }

    @Test
    void loadProperty_shouldTakeTheEnvironmentVariable_whenTheKeyIsInNoFile() {
        var configured = withEnvironment(Map.of("UNDEFINED_SETTING", "from-environment"));

        assertThat(configured.loadProperty("undefined.setting", "UNDEFINED_SETTING", value -> value, false).value())
                .isEqualTo("from-environment");
    }

    @Test
    void getProperty_shouldLogTheValueOfASettingOnlyWhenItIsNoSecret() {
        var configured = withEnvironment(Map.of("SOME_SECRET", "secret-value", "SOME_PLAIN", "plain-value"));

        var messages = loggedMessagesOf(ConfigSource.class, () -> {
            configured.getProperty("some.secret", "SOME_SECRET", true);
            configured.getProperty("some.plain", "SOME_PLAIN", false);
        });

        assertThat(messages).containsExactly("Using environment variable 'SOME_SECRET' for key 'some.secret'",
                "Using environment variable 'SOME_PLAIN' for key 'some.plain' with value 'plain-value'");
    }

    @Test
    void loadOptionalPositiveInteger_shouldBeUnset_whenTheSettingIsUnsetOrBlank() {
        assertThat(config.loadOptionalPositiveInteger("unset.cap", "SOME_CAP").value()).isNull();
        assertThat(withEnvironment(Map.of("SOME_CAP", " ")).loadOptionalPositiveInteger("unset.cap", "SOME_CAP").value()).isNull();
    }

    @Test
    void loadOptionalPositiveInteger_shouldTakeAPositiveValue() {
        assertThat(withEnvironment(Map.of("SOME_CAP", " 7 ")).loadOptionalPositiveInteger("unset.cap", "SOME_CAP").value()).isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void requirePositive_shouldFailNamingTheSetting_whenTheValueIsNotPositive(int value) {
        assertThatThrownBy(() -> ConfigSource.requirePositive("some.setting", value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("some.setting must be a positive integer, but is %d".formatted(value));
    }

    @ParameterizedTest
    @CsvSource({"none, NONE", "NONE, NONE", "' None ', NONE", "MINIMAL, MINIMAL", "low, LOW", "Medium, MEDIUM", "HIGH, HIGH",
            "xhigh, XHIGH"})
    void loadThinkingEffort_shouldTakeTheConfiguredEffortInAnyCase_whateverTheFileSays(String raw, ThinkingEffort expected) {
        var configured = withEnvironment(Map.of(THINKING_VARIABLE, raw));

        assertThat(configured.loadThinkingEffort(THINKING_KEY, THINKING_VARIABLE).value()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"true", "off", "extreme"})
    void loadThinkingEffort_shouldFailNamingTheVariableAndTheAllowedValues_whenTheValueIsUnknown(String raw) {
        var configured = withEnvironment(Map.of(THINKING_VARIABLE, raw));

        assertThatThrownBy(() -> configured.loadThinkingEffort(THINKING_KEY, THINKING_VARIABLE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("SOME_AGENT_THINKING_LEVEL must be one of [none, minimal, low, medium, high, xhigh], got '%s'".formatted(raw));
    }

    @ParameterizedTest
    @CsvSource({"0, SOME_CAP must be a positive integer", "-3, SOME_CAP must be a positive integer", "many, SOME_CAP must be an integer"})
    void loadOptionalPositiveInteger_shouldFailNamingTheVariable_whenTheValueIsNotAPositiveInteger(String raw,
                                                                                                  String expectedMessageStart) {
        var configured = withEnvironment(Map.of("SOME_CAP", raw));

        assertThatThrownBy(() -> configured.loadOptionalPositiveInteger("unset.cap", "SOME_CAP"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith(expectedMessageStart);
    }
}
