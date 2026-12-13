// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.utils;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.quaia.core.AgentConfig;

import static java.util.regex.Matcher.quoteReplacement;

public class PromptUtils {
    /** The separator of the parts a prompt is built of. */
    public static final String PART_SEPARATOR = System.lineSeparator().repeat(2);
    private static final Logger LOG = LoggerFactory.getLogger(PromptUtils.class);
    private static final Pattern INCLUDE_LINE = Pattern.compile("^\\{\\{>\\s*([^\\s}]+)\\s*}}$", Pattern.MULTILINE);
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*}}");

    /**
     * Loads the prompt, replacing each {@code {{> <agent path>/<version>/<file name>}}} line with the loaded content of that file, and
     * taking each file, includes too, from the agent's prompt overrides directory when it holds one at the same
     * {@code <agent path>/<version>/<file name>} path.
     *
     * @throws IllegalArgumentException if the overrides directory does not exist, an override resolves outside it, or an override's
     *                                  {@code {{name}}} placeholders differ from the bundled file's
     */
    public static String loadSystemPrompt(@NotNull AgentConfig config, @NotNull String agentPath, @NotNull String version,
                                          @NotNull String fileName) {
        return loadSystemPrompt(agentPath, version, fileName, config.getPromptOverridesDir().orElse(null));
    }

    static String loadSystemPrompt(@NotNull String agentPath, @NotNull String version, @NotNull String fileName,
                                   @Nullable Path overridesDir) {
        if (overridesDir != null && !Files.isDirectory(overridesDir)) {
            throw new IllegalArgumentException(
                    "PROMPT_OVERRIDES_DIR is set to '%s', which is missing or not a directory".formatted(overridesDir));
        }
        return loadPrompt(agentPath + "/" + version + "/" + fileName, List.of(), overridesDir);
    }

    private static String loadPrompt(String promptPath, List<String> includingPrompts, @Nullable Path overridesDir) {
        var includeChain = Stream.concat(includingPrompts.stream(), Stream.of(promptPath)).toList();
        if (includingPrompts.contains(promptPath)) {
            throw new IllegalArgumentException("Prompt include cycle: " + String.join(" -> ", includeChain));
        }
        var prompt = findOverride(promptPath, overridesDir)
                .map(override -> loadOverride(override, findBundledPrompt(promptPath).orElse(null)))
                .orElseGet(() -> findBundledPrompt(promptPath)
                        .orElseThrow(() -> new IllegalArgumentException("Prompt file not found: " + bundledResourcePath(promptPath))));
        return resolveIncludes(prompt, includeChain, overridesDir);
    }

    private static String bundledResourcePath(String promptPath) {
        return "prompt_templates/system/agents/" + promptPath;
    }

    private static Optional<String> findBundledPrompt(String promptPath) {
        String path = bundledResourcePath(promptPath);
        LOG.info("Loading system prompt from: {}", path);
        try (InputStream inputStream = PromptUtils.class.getClassLoader().getResourceAsStream(path)) {
            if (inputStream == null) {
                return Optional.empty();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
                return Optional.of(reader.lines().collect(Collectors.joining(System.lineSeparator())));
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to load prompt from " + path, e);
        }
    }

    private static Optional<Path> findOverride(String promptPath, @Nullable Path overridesDir) {
        if (overridesDir == null) {
            return Optional.empty();
        }
        var candidate = overridesDir.resolve(promptPath).normalize();
        if (!Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        try {
            var override = candidate.toRealPath();
            if (!override.startsWith(overridesDir.toRealPath())) {
                throw new IllegalArgumentException("The prompt override '%s' resolves outside '%s'".formatted(override, overridesDir));
            }
            LOG.info("Using prompt override '{}' instead of the bundled prompt '{}'", override, promptPath);
            return Optional.of(override);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not resolve the prompt override '%s'".formatted(candidate), e);
        }
    }

    private static String loadOverride(Path override, @Nullable String bundled) {
        String prompt;
        try {
            prompt = String.join(System.lineSeparator(), Files.readAllLines(override, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the prompt override '%s'".formatted(override), e);
        }
        if (bundled != null) {
            checkPlaceholders(override, placeholders(prompt), placeholders(bundled));
        }
        return prompt;
    }

    private static void checkPlaceholders(Path override, Set<String> overridePlaceholders, Set<String> bundledPlaceholders) {
        var missing = new TreeSet<>(bundledPlaceholders);
        missing.removeAll(overridePlaceholders);
        var unknown = new TreeSet<>(overridePlaceholders);
        unknown.removeAll(bundledPlaceholders);
        var details = new ArrayList<String>();
        if (!missing.isEmpty()) {
            details.add("missing: " + missing);
        }
        if (!unknown.isEmpty()) {
            details.add("unknown: " + unknown);
        }
        if (!details.isEmpty()) {
            throw new IllegalArgumentException("The prompt override '%s' has placeholders that differ from the bundled prompt (%s)"
                    .formatted(override, String.join("; ", details)));
        }
    }

    private static Set<String> placeholders(String prompt) {
        return PLACEHOLDER.matcher(prompt).results().map(match -> match.group(1)).collect(Collectors.toUnmodifiableSet());
    }

    private static String resolveIncludes(String prompt, List<String> includeChain, @Nullable Path overridesDir) {
        return INCLUDE_LINE.matcher(prompt)
                .replaceAll(include -> quoteReplacement(loadPrompt(include.group(1), includeChain, overridesDir)));
    }
}
