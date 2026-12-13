// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.SpreadsheetExtractor.CellText;
import org.quaia.core.dto.DocumentConversionCall.Sheet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.quaia.core.LoggedMessages.loggedMessagesOf;
import static org.quaia.core.TestAgentConfigs.environment;

class SpreadsheetExtractorTest {
    private static final int ALL_SHEETS = 200;
    private static final String FIRST_SHEET = """
            ## Sheet 1: First

            | Row | A | B |
            |-----|---|---|
            | 1 | Name | Value |
            | 2 | Alpha | 1 |
            | 3 | 4711 |  |""";
    private static final String SECOND_SHEET = """
            ## Sheet 2: Second

            | Row | A | B |
            |-----|---|---|
            | 1 | Beta | 2 |""";

    private final SpreadsheetExtractor extractor = new SpreadsheetExtractor(new DocumentConversionConfig(environment(Map.of())));

    @Test
    void extract_shouldWriteOneMarkdownTablePerSheet_upToTheLimit_andCountEverySheet() {
        var logged = loggedMessagesOf(SpreadsheetExtractor.class, () -> {
            var answer = extractor.extract(twoSheetWorkbook(), 1);

            assertThat(answer.totalSheetCount()).isEqualTo(2);
            assertThat(answer.sheets()).containsExactly(new Sheet("First", FIRST_SHEET));
        });

        assertThat(logged).containsExactly("The workbook has 2 worksheets; only the first 1 are converted.");
    }

    @Test
    void extract_shouldEndTheTableAtTheSizeLimit_andLeaveTheLaterSheetsOut_whenASparseSheetIsWide() {
        var limited = new SpreadsheetExtractor(new DocumentConversionConfig(environment(Map.of("CONVERSION_MAX_MARKDOWN_CHARACTERS",
                "20000"))));
        var workbook = workbook(sheet -> {
            for (int row = 0; row < 1000; row++) {
                sheet.createRow(row).createCell(0).setCellValue("value %d".formatted(row));
            }
            sheet.getRow(0).createCell(700).setCellValue("far right");
            sheet.getWorkbook().createSheet("Later").createRow(0).createCell(0).setCellValue("never converted");
        }, false);

        var answer = limited.extract(workbook, ALL_SHEETS);

        assertThat(answer.totalSheetCount()).isEqualTo(2);
        assertThat(answer.sheets()).singleElement().satisfies(sheet -> assertThat(sheet.markdown())
                .startsWith("## Sheet 1: Sheet\n\n| Row | A | B |")
                .contains("| 1 | value 0 |", "far right |")
                .doesNotContain("value 999")
                .endsWith("\n\nThe table ends here: the workbook exceeds the size limit of the conversion.")
                .hasSizeLessThan(20_000 + 3_000));
    }

    @Test
    void extract_shouldStopReadingASheet_onceItsCellTextsReachTheSizeLimit() {
        var limited = new SpreadsheetExtractor(new DocumentConversionConfig(environment(Map.of("CONVERSION_MAX_MARKDOWN_CHARACTERS",
                "300"))));
        var workbook = workbook(sheet -> {
            for (int row = 0; row < 1000; row++) {
                sheet.createRow(row).createCell(0).setCellValue("value %d".formatted(row));
            }
            // A shared string that does not exist fails the conversion if the parsing still reads this row.
            var unreadable = sheet.createRow(1000).createCell(0).getCTCell();
            unreadable.setT(STCellType.S);
            unreadable.setV("999999");
        }, false);

        var markdown = limited.extract(workbook, ALL_SHEETS).sheets().getFirst().markdown();

        assertThat(markdown).contains("| 1 | value 0 |").doesNotContain("value 999")
                .endsWith("\n\nThe table ends here: the workbook exceeds the size limit of the conversion.")
                .hasSizeLessThan(300 + 200);
    }

    @Test
    void extract_shouldEndTheTableWithinARow_whenOneRowOutgrowsTheSizeLimit() {
        var limited = new SpreadsheetExtractor(new DocumentConversionConfig(environment(Map.of("CONVERSION_MAX_MARKDOWN_CHARACTERS",
                "2000"))));
        var longText = "x".repeat(100);
        var workbook = workbook(sheet -> {
            var row = sheet.createRow(0);
            for (int column = 0; column < 500; column++) {
                row.createCell(column).setCellValue(longText);
            }
        }, false);

        var markdown = limited.extract(workbook, ALL_SHEETS).sheets().getFirst().markdown();

        assertThat(markdown).contains("| Row | A | B |", longText)
                .doesNotContain("| Z |")
                .endsWith("\n\nThe table ends here: the workbook exceeds the size limit of the conversion.")
                .hasSizeLessThan(2000 + 300);
    }

    @Test
    void extract_shouldWriteEverySheetInTabOrder_whenTheLimitAllows() {
        var answer = extractor.extract(twoSheetWorkbook(), ALL_SHEETS);

        assertThat(answer.sheets()).containsExactly(new Sheet("First", FIRST_SHEET), new Sheet("Second", SECOND_SHEET));
        assertThat(answer.totalSheetCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "3|3",
            "3.0|3",
            "2500.0|2500",
            "0.1|0.1",
            "-2.5|-2.5",
            "1E-05|0.00001",
            "0.0001|0.0001",
            "12345678|12345678",
            "12345678.0|12345678",
            "4006381333931|4006381333931",
            "123456789012.5|123456789012.5",
            "1E+16|10000000000000000",
            "1234567890123456.0|1234567890123456"
    })
    void extract_shouldWriteANumberCellInTheGeneralFormat_asItsStoredValueInFull(String raw, String expected) {
        var answer = extractor.extract(workbookWithCell(cell -> {
            cell.getCTCell().setV(raw);
            var style = cell.getSheet().getWorkbook().createCellStyle();
            style.setDataFormat(cell.getSheet().getWorkbook().createDataFormat().getFormat("General"));
            cell.setCellStyle(style);
        }, false), ALL_SHEETS);

        assertThat(answer.sheets().getFirst().markdown()).isEqualTo(singleCellSheet(expected));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "-2.5|0.00|-2.50",
            "0.3|0.00|0.30",
            "1234.5|#,##0.00|1,234.50",
            "45292.5|yyyy-mm-dd|2024-01-01 12:00:00",
            "45292.123456789|yyyy-mm-dd hh:mm:ss|2024-01-01 02:57:46.667000",
            "0.75|h:mm|18:00:00",
            "1.0833333333333333|[h]:mm:ss|1 day, 2:00:00",
            "2.5|[h]:mm:ss|2 days, 12:00:00",
            "0.5000000001|[h]:mm:ss|12:00:00",
            "-0.25|[h]:mm:ss|-1 day, 18:00:00",
            "59|m/d/yy|1900-02-28 00:00:00",
            "61|m/d/yy|1900-03-01 00:00:00",
            "3000000|m/d/yy|#VALUE!",
            "45292|\"Total: \"0|Total: 45292",
            "45292|[$-409]0|45292",
            "45292|[Red]0|45292"
    })
    void extract_shouldWriteANumberCell_asItsNumberFormatDisplaysIt(String raw, String format, String expected) {
        var answer = extractor.extract(workbookWithCell(cell -> {
            cell.getCTCell().setV(raw);
            var style = cell.getSheet().getWorkbook().createCellStyle();
            style.setDataFormat(cell.getSheet().getWorkbook().createDataFormat().getFormat(format));
            cell.setCellStyle(style);
        }, false), ALL_SHEETS);

        assertThat(answer.sheets().getFirst().markdown()).isEqualTo(singleCellSheet(expected));
    }

    @Test
    void extract_shouldWriteANumberCell_asItsStoredValueInFull_whenItsStyleHasAnUndefinedBuiltinFormat() {
        var answer = extractor.extract(workbookWithCell(cell -> {
            cell.getCTCell().setV("4006381333931");
            var style = cell.getSheet().getWorkbook().createCellStyle();
            style.setDataFormat((short) 0x1b);
            cell.setCellStyle(style);
        }, false), ALL_SHEETS);

        assertThat(answer.sheets().getFirst().markdown()).isEqualTo(singleCellSheet("4006381333931"));
    }

    @Test
    void extract_shouldCountDatesFrom1904_whenTheWorkbookUsesThatDateSystem() {
        var answer = extractor.extract(workbookWithCell(cell -> {
            cell.getCTCell().setV("1");
            var style = cell.getSheet().getWorkbook().createCellStyle();
            style.setDataFormat(cell.getSheet().getWorkbook().createDataFormat().getFormat("m/d/yy"));
            cell.setCellStyle(style);
        }, true), ALL_SHEETS);

        assertThat(answer.sheets().getFirst().markdown()).isEqualTo(singleCellSheet("1904-01-02 00:00:00"));
    }

    @Test
    void extract_shouldWriteBooleansErrorsStringsAndCachedFormulaResults() {
        var document = extractor.extract(workbook(sheet -> {
            var row = sheet.createRow(0);
            row.createCell(0).setCellValue(true);
            row.createCell(1).setCellValue(false);
            row.createCell(2).setCellErrorValue(FormulaError.DIV0);
            row.createCell(3).setCellValue("shared text");
            var formula = row.createCell(4);
            formula.setCellFormula("D1");
            formula.getCTCell().setT(STCellType.STR);
            formula.getCTCell().setV("cached text");
            var inline = row.createCell(5).getCTCell();
            inline.setT(STCellType.INLINE_STR);
            inline.addNewIs().setT("inline text");
            row.createCell(6).setCellFormula("1/0");
            row.createCell(7);
        }, false), ALL_SHEETS);

        assertThat(document.sheets().getFirst().markdown()).isEqualTo("""
                ## Sheet 1: Sheet

                | Row | A | B | C | D | E | F |
                |-----|---|---|---|---|---|---|
                | 1 | True | False | #DIV/0! | shared text | cached text | inline text |""");
    }

    @Test
    void extract_shouldJoinTheRunsOfAnInlineString_withoutItsPhoneticRuns() {
        var document = extractor.extract(workbook(sheet -> {
            var inline = sheet.createRow(0).createCell(0).getCTCell();
            inline.setT(STCellType.INLINE_STR);
            var text = inline.addNewIs();
            text.addNewR().setT("first run ");
            text.addNewR().setT("second run");
            text.addNewRPh().setT("phonetic");
        }, false), ALL_SHEETS);

        assertThat(document.sheets().getFirst().markdown()).isEqualTo(singleCellSheet("first run second run"));
    }

    @Test
    void extract_shouldLeaveOutRowsWithoutValues_keepingTheRowNumbers_andTrimTrailingEmptyColumns() {
        var document = extractor.extract(workbook(sheet -> {
            sheet.createRow(0).createCell(0).setCellValue("first");
            sheet.createRow(1).createCell(3);
            var third = sheet.createRow(2);
            third.createCell(0).setCellValue("");
            third.createCell(1).setCellValue("after empty");
            third.createCell(4).setCellValue("  ");
        }, false), ALL_SHEETS);

        assertThat(document.sheets().getFirst().markdown()).isEqualTo("""
                ## Sheet 1: Sheet

                | Row | A | B |
                |-----|---|---|
                | 1 | first |  |
                | 3 |  | after empty |""");
    }

    @Test
    void extract_shouldEscapeThePipesAndWriteTheLineBreaksOfACell_asMarkdownTableText() {
        var document = extractor.extract(workbookWithCell(cell -> cell.setCellValue(" a | b\r\nc\nd "), false), ALL_SHEETS);

        assertThat(document.sheets().getFirst().markdown()).isEqualTo(singleCellSheet("a \\| b<br>c<br>d"));
    }

    @Test
    void extract_shouldSayThatASheetHoldsNoValues_andReplaceTheControlCharactersOfItsName() {
        var document = extractor.extract(workbook(sheet -> sheet.getWorkbook().setSheetName(0, "Tab\nName"), false), ALL_SHEETS);

        assertThat(document.sheets()).containsExactly(new Sheet("Tab Name", "## Sheet 1: Tab Name\n\nThe worksheet holds no values."));
    }

    @Test
    void extract_shouldReleaseTheWorkbookWithoutAWarning() {
        var logged = loggedMessagesOf(OPCPackage.class, () -> extractor.extract(twoSheetWorkbook(), ALL_SHEETS));

        assertThat(logged).isEmpty();
    }

    @Test
    void extract_shouldRemoveItsTemporaryWorkbookFile() throws IOException {
        var before = temporaryWorkbookDirectories();

        extractor.extract(twoSheetWorkbook(), ALL_SHEETS);

        assertThat(temporaryWorkbookDirectories()).isEqualTo(before);
    }

    private static Set<Path> temporaryWorkbookDirectories() throws IOException {
        try (var entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.filter(path -> path.getFileName().toString().startsWith("xlsx-")).collect(Collectors.toSet());
        }
    }

    @Test
    void extract_shouldFail_whenTheContentIsNoWorkbook() {
        assertThatThrownBy(() -> extractor.extract("not a workbook".getBytes(), ALL_SHEETS))
                .isInstanceOf(ConversionFailedException.class)
                .hasMessageStartingWith("The spreadsheet could not be read: ");
    }

    @Test
    void isDateFormat_shouldIgnoreQuotedTextBracketedCodesAndEscapedLetters() {
        assertThat(CellText.isDateFormat("dd/mm/yyyy")).isTrue();
        assertThat(CellText.isDateFormat("[h]:mm")).isTrue();
        assertThat(CellText.isDateFormat("0.00;[Red]dd")).isFalse();
        assertThat(CellText.isDateFormat("\\d0")).isFalse();
        assertThat(CellText.isDateFormat("_d0")).isFalse();
        assertThat(CellText.isDateFormat("reserved-0x1b")).isFalse();
        assertThat(CellText.isDateFormat(null)).isFalse();
    }

    private static String singleCellSheet(String value) {
        return "## Sheet 1: Sheet\n\n| Row | A |\n|-----|---|\n| 1 | %s |".formatted(value);
    }

    /** A workbook with the sheets First (Name/Value, Alpha 1, a row with only 4711) and Second (Beta 2). */
    private static byte[] twoSheetWorkbook() {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var first = workbook.createSheet("First");
            var header = first.createRow(0);
            header.createCell(0).setCellValue("Name");
            header.createCell(1).setCellValue("Value");
            var alpha = first.createRow(1);
            alpha.createCell(0).setCellValue("Alpha");
            alpha.createCell(1).getCTCell().setV("1");
            first.createRow(2).createCell(0).getCTCell().setV("4711");
            var beta = workbook.createSheet("Second").createRow(0);
            beta.createCell(0).setCellValue("Beta");
            beta.createCell(1).getCTCell().setV("2");
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] workbookWithCell(Consumer<XSSFCell> cellSetup, boolean date1904) {
        return workbook(sheet -> cellSetup.accept(sheet.createRow(0).createCell(0)), date1904);
    }

    private static byte[] workbook(Consumer<XSSFSheet> sheetSetup, boolean date1904) {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            if (date1904) {
                var ctWorkbook = workbook.getCTWorkbook();
                (ctWorkbook.isSetWorkbookPr() ? ctWorkbook.getWorkbookPr() : ctWorkbook.addNewWorkbookPr()).setDate1904(true);
            }
            sheetSetup.accept(workbook.createSheet("Sheet"));
            workbook.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
