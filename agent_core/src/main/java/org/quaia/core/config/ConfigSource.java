// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.config;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.core.model.ModelFactory.ThinkingEffort;
import org.quaia.core.utils.CommonUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.stream;
import static java.util.Optional.ofNullable;
import static org.quaia.core.utils.CommonUtils.parseStringAsInteger;

/**
 * Reads the typed settings of a service from its environment variables and its configuration files, the module's first, then the
 * shared ones; the setting groups of this package and every module's configuration load through it.
 */
public abstract class ConfigSource {
    // Declared before LOG: creating LOG can configure logback, whose EnabledFlagCondition reads these values while this class is still
    // being initialised.
    private static final Set<String> ENABLED_FLAG_VALUES = Set.of("true", "1", "t");
    private static final String LIST_SEPARATOR = ",";
    private static final Logger LOG = LoggerFactory.getLogger(ConfigSource.class);
    private static final String MODULE_CONFIG_FILE = "config.properties";
    private static final String SHARED_CONFIG_FILE = "agent-core.properties";
    private static final double NANOS_PER_SECOND = 1_000_000_000d;

    private final Function<String, String> environment;
    private final List<String> configFileNames;
    // The module's file first, so that its values override the shared defaults.
    private final List<Properties> configFiles;
    private final Set<String> secretVariables = ConcurrentHashMap.newKeySet();

    public record ConfigProperty<T>(T value, boolean isSecret) {
    }

    /**
     * @param sharedConfigFiles the shared files whose defaults override those of {@code agent-core.properties}, in their order
     * @param environment       the environment variables, {@code null} for a variable that is not set, e.g. {@code System::getenv}
     */
    protected ConfigSource(@NotNull List<String> sharedConfigFiles, @NotNull Function<String, String> environment) {
        this.environment = environment;
        var fileNames = new ArrayList<String>();
        fileNames.add(MODULE_CONFIG_FILE);
        fileNames.addAll(sharedConfigFiles);
        fileNames.add(SHARED_CONFIG_FILE);
        this.configFileNames = List.copyOf(fileNames);
        this.configFiles = configFileNames.stream().map(ConfigSource::loadConfigFile).toList();
    }

    /** The environment variables this configuration reads, so that further settings of the same service read the same ones. */
    public @NotNull Function<String, String> environment() {
        return environment;
    }

    /** The environment variables this configuration has loaded as secrets. */
    public @NotNull Set<String> secretVariableNames() {
        return Set.copyOf(secretVariables);
    }

    /** Whether a flag setting is on: {@code true}, {@code 1} or {@code t} in any case. */
    public static boolean isEnabledFlag(@NotNull String value) {
        return ENABLED_FLAG_VALUES.contains(value.toLowerCase(Locale.ROOT));
    }

    /** The items of a comma-separated setting, trimmed, without the blank ones. */
    protected static @NotNull List<String> parseList(@NotNull String commaSeparatedValues) {
        return stream(commaSeparatedValues.split(LIST_SEPARATOR)).map(String::strip).filter(value -> !value.isEmpty()).toList();
    }

    protected static @NotNull Optional<String> nonBlank(@NotNull ConfigProperty<String> property) {
        return ofNullable(property.value()).filter(CommonUtils::isNotBlank);
    }

    protected static @NotNull OptionalInt optionalInt(@NotNull ConfigProperty<Integer> property) {
        return property.value() == null ? OptionalInt.empty() : OptionalInt.of(property.value());
    }

    protected static @NotNull Duration secondsToDuration(double seconds) {
        return Duration.ofNanos(Math.round(seconds * NANOS_PER_SECOND));
    }

    /**
     * Returns the value of a setting that must be a positive integer.
     *
     * @throws IllegalArgumentException naming the setting if the value is 0 or negative
     */
    protected static int requirePositive(String settingName, int value) {
        if (value <= 0) {
            throw new IllegalArgumentException("%s must be a positive integer, but is %d".formatted(settingName, value));
        }
        return value;
    }

    /** The value of an environment variable, empty when it is not set. */
    protected final Optional<String> getEnvironmentVariable(@NotNull String name) {
        return ofNullable(environment.apply(name));
    }

    /**
     * Loads a setting whose default is in the configuration files: a blank value falls through to the next source, a setting blank in
     * every source is {@code ""}.
     *
     * @throws IllegalStateException naming the key and the variable if no configuration file defines the key
     */
    protected <T> ConfigProperty<T> loadProperty(String key, String envVar, Function<String, T> converter, boolean isSecret) {
        return new ConfigProperty<>(converter.apply(resolveProperty(key, envVar, isSecret)), isSecret);
    }

    /** The trimmed, non-blank value of the environment variable, else of the module's configuration file, else of the shared ones. */
    protected Optional<String> getProperty(String key, String envVar, boolean isSecret) {
        if (isSecret && envVar != null) {
            secretVariables.add(envVar);
        }
        var environmentValue = nonBlankEnvironmentValue(envVar);
        if (environmentValue.isPresent()) {
            logSource("Using environment variable '%s' for key '%s'".formatted(envVar, key), environmentValue.get(), isSecret);
            return environmentValue;
        }
        var fileValue = configFiles.stream()
                .map(file -> file.getProperty(key))
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(CommonUtils::isNotBlank)
                .findFirst();
        fileValue.ifPresent(value -> logSource("Using property file value for key '%s'".formatted(key), value, isSecret));
        return fileValue;
    }

    /**
     * Reads a setting whose blank value means something of its own, e.g. that a feature is off: the trimmed value of the environment
     * variable, else of the module's configuration file, else of the shared ones, even when blank; empty when none of them sets it.
     */
    protected Optional<String> getPropertyKeepingBlank(String key, String envVar) {
        return getEnvironmentVariable(envVar)
                .or(() -> configFiles.stream().map(file -> file.getProperty(key)).filter(Objects::nonNull).findFirst())
                .map(String::trim);
    }

    /**
     * Loads a setting whose blank value is kept, as {@link #getPropertyKeepingBlank} reads it.
     *
     * @throws IllegalStateException naming the key and the variable if no configuration file defines the key
     */
    protected ConfigProperty<String> loadPropertyKeepingBlank(String key, String envVar) {
        return new ConfigProperty<>(requirePropertyKeepingBlank(key, envVar), false);
    }

    /**
     * The non-blank value of the setting, else {@code ""} when a configuration file defines it blank.
     *
     * @throws IllegalStateException naming the key and the variable if no configuration file defines the key
     */
    protected String resolveProperty(String key, String envVar, boolean isSecret) {
        return getProperty(key, envVar, isSecret).orElseGet(() -> {
            if (configFiles.stream().noneMatch(file -> file.containsKey(key))) {
                throw undefinedSetting(key, envVar);
            }
            return "";
        });
    }

    /** The trimmed value of the environment variable, empty when it is unset or blank. */
    protected Optional<String> nonBlankEnvironmentValue(@Nullable String envVar) {
        return ofNullable(envVar).flatMap(this::getEnvironmentVariable).map(String::trim).filter(CommonUtils::isNotBlank);
    }

    protected ConfigProperty<String> getRequiredProperty(String key, String envVar, boolean isSecret) {
        String value = getProperty(key, envVar, isSecret).orElseThrow(
                () -> new IllegalStateException(("The value of required property '%s' must be either " +
                        "present in the properties file, or in the environment variable '%s'").formatted(key, envVar)));
        return new ConfigProperty<>(value, isSecret);
    }

    protected ConfigProperty<String> loadPropertyAsString(String key, String envVar, boolean isSecret) {
        return loadProperty(key, envVar, Function.identity(), isSecret);
    }

    /** Loads a flag, on for {@code true}, {@code 1} or {@code t} in any case; a blank value falls through to the next source. */
    protected ConfigProperty<Boolean> loadPropertyAsFlag(String key, String envVar) {
        return loadProperty(key, envVar, ConfigSource::isEnabledFlag, false);
    }

    /**
     * Loads a flag whose blank value turns it off instead of taking the default.
     *
     * @throws IllegalStateException naming the key and the variable if no configuration file defines the key
     */
    protected ConfigProperty<Boolean> loadFlagKeepingBlank(String key, String envVar) {
        return new ConfigProperty<>(isEnabledFlag(requirePropertyKeepingBlank(key, envVar)), false);
    }

    /** Loads a comma-separated list, its items trimmed and blank ones dropped. */
    protected ConfigProperty<List<String>> loadPropertyAsList(String key, String envVar) {
        return loadProperty(key, envVar, ConfigSource::parseList, false);
    }

    /**
     * Loads a comma-separated list whose blank value is the empty list instead of the default.
     *
     * @throws IllegalStateException naming the key and the variable if no configuration file defines the key
     */
    protected ConfigProperty<List<String>> loadListKeepingBlank(String key, String envVar) {
        return new ConfigProperty<>(parseList(requirePropertyKeepingBlank(key, envVar)), false);
    }

    /**
     * Loads the constant of an enum that the value names in any case; a blank value falls through to the next source.
     *
     * @throws IllegalArgumentException naming the variable and the allowed values if the value names none
     */
    protected <E extends Enum<E>> ConfigProperty<E> loadPropertyAsEnum(String key, String envVar, Class<E> enumClass) {
        return loadProperty(key, envVar, value -> parseEnum(envVar, enumClass, value), false);
    }

    /**
     * Loads the constant of an enum whose blank value fails like a value that names none.
     *
     * @throws IllegalArgumentException naming the variable and the allowed values if the value is blank or names none
     */
    protected <E extends Enum<E>> ConfigProperty<E> loadEnumKeepingBlank(String key, String envVar, Class<E> enumClass) {
        return new ConfigProperty<>(parseEnum(envVar, enumClass, requirePropertyKeepingBlank(key, envVar)), false);
    }

    /**
     * Loads an integer; a set but blank value fails like an unparsable one, since no number setting has a meaning when blank.
     *
     * @throws IllegalArgumentException naming the property if the value is blank or no integer
     */
    protected ConfigProperty<Integer> loadPropertyAsInteger(String propertyKey, String envVar, boolean isSecret) {
        return loadNumber(propertyKey, envVar, Integer::parseInt, isSecret);
    }

    /**
     * Loads a long integer; a set but blank value fails like an unparsable one.
     *
     * @throws IllegalArgumentException naming the property if the value is blank or no long integer
     */
    protected ConfigProperty<Long> loadPropertyAsLong(String propertyKey, String envVar) {
        return loadNumber(propertyKey, envVar, Long::parseLong, false);
    }

    /**
     * Loads a decimal number; a set but blank value fails like an unparsable one.
     *
     * @throws IllegalArgumentException naming the property if the value is blank or no number
     */
    protected ConfigProperty<Double> loadPropertyAsDouble(String propertyKey, String envVar, boolean isSecret) {
        return loadNumber(propertyKey, envVar, Double::parseDouble, isSecret);
    }

    /**
     * Loads an optional positive integer; its value is {@code null} when the setting is unset or blank.
     *
     * @throws IllegalArgumentException if the value is not an integer or not positive
     */
    protected ConfigProperty<Integer> loadOptionalPositiveInteger(String propertyKey, String envVar) {
        var value = getProperty(propertyKey, envVar, false)
                .map(raw -> parseStringAsInteger(raw).orElseThrow(() -> new IllegalArgumentException(
                        "%s must be an integer, but is '%s'".formatted(envVar, raw))))
                .orElse(null);
        if (value != null) {
            requirePositive(envVar, value);
        }
        return new ConfigProperty<>(value, false);
    }

    /**
     * Loads the thinking effort of one agent: a blank value gives the configuration file's, {@code none} turns thinking off.
     *
     * @throws IllegalArgumentException if the value names no thinking effort
     */
    protected ConfigProperty<ThinkingEffort> loadThinkingEffort(String propertyKey, String envVar) {
        return loadPropertyAsEnum(propertyKey, envVar, ThinkingEffort.class);
    }

    /**
     * Parses a number setting.
     *
     * @throws IllegalArgumentException naming the property if the value is no number of the parser's type
     */
    protected static <T extends Number> T parseNumber(String propertyKey, String value, Function<String, T> parser) {
        try {
            return parser.apply(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("The value of property '%s' is not a correct number:%s".formatted(propertyKey, value), e);
        }
    }

    private <T extends Number> ConfigProperty<T> loadNumber(String propertyKey, String envVar, Function<String, T> parser,
                                                            boolean isSecret) {
        return new ConfigProperty<>(parseNumber(propertyKey, requirePropertyKeepingBlank(propertyKey, envVar), parser), isSecret);
    }

    private String requirePropertyKeepingBlank(String key, String envVar) {
        return getPropertyKeepingBlank(key, envVar).orElseThrow(() -> undefinedSetting(key, envVar));
    }

    private IllegalStateException undefinedSetting(String key, String envVar) {
        return new IllegalStateException("The setting '%s' (environment variable '%s') is defined in neither %s"
                .formatted(key, envVar, String.join(" nor ", configFileNames)));
    }

    private static <E extends Enum<E>> E parseEnum(String settingName, Class<E> enumClass, String value) {
        var constants = enumClass.getEnumConstants();
        return stream(constants)
                .filter(constant -> constant.name().equalsIgnoreCase(value))
                .findAny()
                .orElseThrow(() -> new IllegalArgumentException("%s must be one of %s, got '%s'".formatted(settingName,
                        stream(constants).map(constant -> constant.name().toLowerCase(Locale.ROOT)).toList(), value)));
    }

    private static Properties loadConfigFile(String fileName) {
        var props = new Properties();
        try (InputStream inputStream = ConfigSource.class.getClassLoader().getResourceAsStream(fileName)) {
            if (inputStream == null) {
                LOG.error("Cannot find resource file '{}' in classpath.", fileName);
                throw new IOException("Cannot find resource: %s".formatted(fileName));
            }
            props.load(new InputStreamReader(inputStream, UTF_8));
            LOG.info("Loaded properties from {}", fileName);
            return props;
        } catch (IOException e) {
            LOG.error("Error loading properties file {}", fileName, e);
            throw new UncheckedIOException(e);
        }
    }

    private static void logSource(String message, String value, boolean isSecret) {
        if (LOG.isDebugEnabled()) {
            LOG.debug(isSecret ? message : "%s with value '%s'".formatted(message, value));
        }
    }
}
