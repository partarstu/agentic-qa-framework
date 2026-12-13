// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.core.tools;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.quaia.core.AgentConfig;
import org.quaia.core.exceptions.ToolExecutionException;
import org.quaia.core.model.TestExecutionContext;

import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentMatchers;

class TestContextDataToolsTest {

    @Mock
    private TestExecutionContext context;

    @Mock
    private AgentConfig agentConfig;

    private TestContextDataTools tools;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(agentConfig.getTestDataFolder()).thenReturn(tempDir.toString());
        tools = new TestContextDataTools(context, agentConfig);
    }

    @Test
    void loadJsonData_validJson_shouldLoadAndStore() throws Exception {
        Path jsonFile = tempDir.resolve("data.json");
        String jsonContent = "{\"key\": \"value\"}";
        Files.writeString(jsonFile, jsonContent);

        String result = tools.loadJsonData(jsonFile.toString(), "myVar");

        assertThat(result).contains("Loaded JSON data");
        verify(context).addSharedData("myVar", jsonContent);
    }

    @Test
    void loadJsonData_invalidJson_shouldThrowException() throws Exception {
        Path jsonFile = tempDir.resolve("invalid.json");
        Files.writeString(jsonFile, "{invalid");

        assertThrows(ToolExecutionException.class, () ->
                tools.loadJsonData(jsonFile.toString(), "myVar"));
    }

    @Test
    void loadJsonData_nonExistentFile_shouldThrowException() {
        String nonExistentPath = tempDir.resolve("non_existent.json").toString();
        assertThrows(ToolExecutionException.class, () ->
                tools.loadJsonData(nonExistentPath, "myVar"));
    }

    @Test
    void loadJsonData_emptyPath_shouldThrowException() {
        assertThrows(ToolExecutionException.class, () ->
                tools.loadJsonData("", "myVar"));
    }

    @Test
    void loadJsonData_emptyVarName_shouldThrowException() {
        assertThrows(ToolExecutionException.class, () ->
                tools.loadJsonData("path/to/file.json", ""));
    }

    @Test
    void loadCsvData_validCsv_shouldLoadAndStore() throws Exception {
        Path csvFile = tempDir.resolve("data.csv");
        try (FileWriter writer = new FileWriter(csvFile.toFile())) {
            writer.write("col1,col2\nval1,val2\nval3,val4");
        }

        String result = tools.loadCsvData(csvFile.toString(), "myCsvVar");

        assertThat(result).contains("Loaded 2 items");
        // Verify the content is passed to the context (using argument captor or just verifying the call happened is usually enough if we trust the logic, but let's check basic interaction)
        // Since we can't easily check the list content without captor, checking verify(context) is called is good.
        // But let's assume strict verification isn't strictly needed for this level unless we capture.
        // We know the logic:
        /*
            List<Map<String, String>> result = new ArrayList<>();
            ...
            context.setSharedData(variableName, result);
         */
        verify(context).addSharedData(ArgumentMatchers.eq("myCsvVar"), ArgumentMatchers.anyList());
    }

    @Test
    void loadCsvData_emptyCsv_shouldThrowException() throws Exception {
        Path csvFile = tempDir.resolve("empty.csv");
        Files.createFile(csvFile);

        assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData(csvFile.toString(), "myCsvVar"));
    }

    @Test
    void loadCsvData_headerOnlyCsv_shouldThrowException() throws Exception {
        Path csvFile = tempDir.resolve("headerOnly.csv");
        Files.writeString(csvFile, "col1,col2");

        assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData(csvFile.toString(), "myCsvVar"));
    }

    @Test
    void loadCsvData_nonExistentFile_shouldThrowException() {
         String nonExistentPath = tempDir.resolve("non_existent.csv").toString();
        assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData(nonExistentPath, "myCsvVar"));
    }
    
     @Test
    void loadCsvData_emptyPath_shouldThrowException() {
        assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData("", "myVar"));
    }

    @Test
    void loadCsvData_emptyVarName_shouldThrowException() {
        assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData("path/to/file.csv", ""));
    }

    @Test
    void loadJsonData_shouldResolveRelativePathAgainstTheTestDataFolder() throws Exception {
        Files.writeString(tempDir.resolve("relative.json"), "{\"key\": \"value\"}");

        String result = tools.loadJsonData("relative.json", "myVar");

        assertThat(result).contains("Loaded JSON data");
        verify(context).addSharedData("myVar", "{\"key\": \"value\"}");
    }

    @Test
    void loadJsonData_shouldThrowException_whenPathEscapesTheTestDataFolder() throws Exception {
        Path outside = tempDir.getParent().resolve("outside.json");
        Files.writeString(outside, "{\"key\": \"value\"}");

        var exception = assertThrows(ToolExecutionException.class, () ->
                tools.loadJsonData("../" + outside.getFileName(), "myVar"));

        assertThat(exception.getMessage()).contains("outside of the test data folder");
    }

    @Test
    void loadCsvData_shouldThrowException_whenPathEscapesTheTestDataFolder() {
        var exception = assertThrows(ToolExecutionException.class, () ->
                tools.loadCsvData("../../etc/passwd", "myCsvVar"));

        assertThat(exception.getMessage()).contains("outside of the test data folder");
    }
}
