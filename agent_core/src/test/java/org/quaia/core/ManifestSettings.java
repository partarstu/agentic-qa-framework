// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.jetbrains.annotations.NotNull;
import org.quaia.core.config.ConfigSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.TreeSet;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keeps a service's settings list {@code deploy/settings/<workload>.txt} equal to the settings its configurations read, so that the CI
 * system can override any of them; neither the secrets it loads, the manifest's secrets nor the workload's secret references are on the
 * list, and every secret it loads must be one of the manifest's.
 */
public final class ManifestSettings {
    private static final Path DEPLOY = Path.of("..", "deploy");
    private static final String WRITE_PROPERTY = "manifest.settings.write";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private ManifestSettings() {
    }

    /** A further configuration a workload reads, registered for {@link ServiceLoader} in the test resources of its module. */
    public interface WorkloadConfiguration {
        @NotNull String workload();

        @NotNull ConfigSource create(@NotNull Function<String, String> environment);
    }

    /**
     * Fails when the workload's settings list differs from the settings the configuration reads, or when the configuration reads a secret
     * the manifest does not declare; with {@code -Dmanifest.settings.write=true} it writes the list instead of comparing it.
     */
    public static void assertSettingsListIsCurrent(@NotNull String workload,
                                                   @NotNull Function<Function<String, String>, ? extends ConfigSource> newConfiguration)
            throws IOException {
        var names = new TreeSet<String>();
        Function<String, String> recordingEnvironment = name -> {
            names.add(name);
            return null;
        };
        var secrets = new TreeSet<>(newConfiguration.apply(recordingEnvironment).secretVariableNames());
        ServiceLoader.load(WorkloadConfiguration.class).stream().map(ServiceLoader.Provider::get)
                .filter(further -> further.workload().equals(workload))
                .forEach(further -> secrets.addAll(further.create(recordingEnvironment).secretVariableNames()));
        var manifest = YAML.readTree(DEPLOY.resolve("manifest.yaml").toFile());
        assertThat(manifest.path("services").path(workload).isObject()).as("deploy/manifest.yaml has the workload %s", workload).isTrue();
        var declaredSecrets = new TreeSet<String>();
        manifest.path("secrets").forEach(secret -> declaredSecrets.add(secret.asText()));
        names.removeAll(secrets);
        names.removeAll(declaredSecrets);
        manifest.path("services").path(workload).path("secrets").fieldNames().forEachRemaining(names::remove);
        var list = DEPLOY.resolve("settings").resolve(workload + ".txt");
        if (Boolean.getBoolean(WRITE_PROPERTY)) {
            Files.createDirectories(list.getParent());
            Files.writeString(list, String.join("\n", names) + "\n", UTF_8);
        }
        assertThat(Files.exists(list) ? Files.readAllLines(list, UTF_8) : List.of())
                .as("deploy/settings/%s.txt; after adding or removing a setting, rewrite it with -D%s=true", workload, WRITE_PROPERTY)
                .containsExactlyElementsOf(names);
        assertThat(secrets).as("secrets %s reads that deploy/manifest.yaml does not declare under secrets", workload)
                .isSubsetOf(declaredSecrets);
    }
}
