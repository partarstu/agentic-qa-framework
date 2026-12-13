// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.knowledge_graph.service;

import org.quaia.UiTestAgentConfig;

import java.io.IOException;
import java.nio.file.Path;

/**
 * CLI entry point for generating a knowledge graph health report outside the running application.
 *
 * <p>Usage: {@code mvn exec:java -pl ui_test_execution_agent
 *   -Dexec.mainClass=org.quaia.knowledge_graph.service.GraphHealthReportCli
 *   [-Dexec.args="--output path/to/report.html"]}</p>
 */
public class GraphHealthReportCli {

    public static void main(String[] args) {
        try (io.avaje.inject.BeanScope scope = io.avaje.inject.BeanScope.builder().build()) {
            var config = scope.get(org.quaia.UiTestAgentConfig.class);
            var outputPath = parseOutputPath(args, config);
            var service = scope.get(GraphHealthService.class);
            var reportPath = service.generateHtmlReport(outputPath);
            System.out.println("Health report generated: " + reportPath.toAbsolutePath());
        } catch (IllegalStateException e) {
            System.err.println("Neo4j connection failed: " + e.getMessage());
            System.exit(1);
        } catch (IOException e) {
            System.err.println("Failed to write report: " + e.getMessage());
            System.exit(2);
        }
    }

    private static Path parseOutputPath(String[] args, org.quaia.UiTestAgentConfig config) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--output".equals(args[i])) {
                return Path.of(args[i + 1]);
            }
        }
        return Path.of(config.getHealthReportOutputPath());
    }
}
