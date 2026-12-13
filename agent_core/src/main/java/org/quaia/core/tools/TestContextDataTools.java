// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import com.opencsv.CSVReader;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.quaia.core.AgentConfig;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.model.TestExecutionContext;
import org.quaia.core.config.scopes.BaseAgentRequestScope;
import jakarta.inject.Inject;
import org.quaia.core.utils.JsonMappers;

import java.util.*;

import static java.lang.Math.min;
import static org.quaia.core.exceptions.ToolExecutionException.retryable;
import static org.quaia.core.utils.CommonUtils.isBlank;

import java.nio.file.Files;
import java.nio.file.Path;

@BaseAgentRequestScope
public class TestContextDataTools extends AbstractTools {
    private final TestExecutionContext context;
    private final Path testDataFolder;

    @Inject
    public TestContextDataTools(TestExecutionContext context, AgentConfig agentConfig) {
        this.context = context;
        this.testDataFolder = Path.of(agentConfig.getTestDataFolder()).toAbsolutePath().normalize();
    }

    @Tool("Loads data from a file as a JSON string, validating it, and stores it in the test context.")
    public String loadJsonData(
            @P("Path to the JSON file, relative to the configured test data folder") String filePath,
            @P("Variable name under which the data will be stored in the test context") String variableName) {
        requireNonBlank(variableName, "Variable name cannot be null or empty");
        var file = resolveInTestDataFolder(filePath);

        try {
            if (!Files.exists(file)) {
                throw retryable("File does not exist: " + filePath);
            }

            String content = Files.readString(file);

            if (!content.trim().isEmpty()) {
                JsonMappers.PLAIN.readTree(content);
            }

            context.addSharedData(variableName, content);
            return "Loaded JSON data from " + filePath + " into shared variable '" + variableName + "'";
        } catch (Exception e) {
            throw rethrowAsToolException(e, "loading JSON data from " + filePath);
        }
    }

    private Path resolveInTestDataFolder(String filePath) {
        return resolveWithinFolder(testDataFolder, filePath, "test data folder");
    }

    @Tool("Loads CSV data from a file into a list of maps (dictionaries) where keys are column names, and stores it in the test context.")
    public String loadCsvData(
            @P("Path to the CSV file, relative to the configured test data folder") String filePath,
            @P("Variable name to store data") String variableName) {
        requireNonBlank(variableName, "Variable name cannot be null or empty");
        var file = resolveInTestDataFolder(filePath);

        try (CSVReader reader = new CSVReader(Files.newBufferedReader(file))) {
            List<String[]> allRows = reader.readAll();
            if (allRows.isEmpty()) {
                throw retryable("CSV file is empty: " + filePath);
            }

            String[] header = allRows.getFirst();
            if (header == null || header.length == 0) {
                throw retryable("CSV file contains no valid header: " + filePath);
            }
            if (allRows.size() < 2) {
                throw retryable("CSV file must contain at least one data row: " + filePath);
            }

            List<String[]> dataRows = allRows.subList(1, allRows.size());
            List<Map<String, String>> result = new ArrayList<>();
            for (String[] row : dataRows) {
                Map<String, String> rowMap = new LinkedHashMap<>();
                int length = min(header.length, row.length);
                for (int i = 0; i < length; i++) {
                    rowMap.put(header[i], row[i]);
                }
                result.add(rowMap);
            }

            context.addSharedData(variableName, result);
            return "Loaded " + result.size() + " items into shared variable '" + variableName + "'";
        } catch (Exception e) {
            throw rethrowAsToolException(e, "loading CSV data from " + filePath);
        }
    }

    @Tool("Stores a new variable into a test context.")
    public String storeVariableIntoContext(
            @P("Variable name to store") String variableName,
            @P("Value for the variable to store") String variableValue) {
        context.addSharedData(variableName, variableValue);
        return "Added variable '%s' with value '%s' to the test context.".formatted(variableName, variableValue);
    }
}
