// Copyright © 2025-2026 Taras Paruta (partarstu@gmail.com)
// SPDX-License-Identifier: AGPL-3.0-only
// Full license text and warranty disclaimer: LICENSE in the repository root.
package org.quaia.conversion;

import jakarta.inject.Singleton;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.BuiltinFormats;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFRelation;
import org.apache.xmlbeans.XmlException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.WorkbookDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.quaia.conversion.OfficeConverter.ConversionFailedException;
import org.quaia.conversion.OfficeConverter.TemporaryDirectory;
import org.quaia.core.dto.DocumentConversionCall.MarkdownAnswer;
import org.quaia.core.dto.DocumentConversionCall.Sheet;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static java.util.regex.Pattern.CASE_INSENSITIVE;

/**
 * Reads an XLSX workbook as one Markdown section per worksheet, in tab order: a heading with the sheet's position and name and a table
 * of its rows that hold a value, under their row numbers and column letters. The workbook is read from a temporary file, so only the
 * part being parsed is inflated, and each worksheet up to the limit is streamed while the others are only counted.
 */
@Singleton
final class SpreadsheetExtractor {
    private static final Logger LOG = LoggerFactory.getLogger(SpreadsheetExtractor.class);
    private static final String SHEET_HEADING = "## Sheet %d: %s";
    private static final String EMPTY_SHEET = "The worksheet holds no values.";
    private static final String CUT_TABLE = "The table ends here: the workbook exceeds the size limit of the conversion.";
    private static final String ROW_HEADER = "Row";
    // The separator and padding a cell adds to its text in the table.
    private static final int CELL_MARKUP_CHARACTERS = 3;
    private static final Pattern LINE_BREAK = Pattern.compile("\\r\\n|\\r|\\n");
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("\\p{Cntrl}");

    private final int maxCharacters;

    SpreadsheetExtractor(@NotNull DocumentConversionConfig config) {
        this.maxCharacters = config.getMaxMarkdownCharacters();
    }

    /**
     * Converts the first worksheets of the workbook, at most the given number and as many as fit the Markdown size limit, and counts
     * every worksheet.
     *
     * @throws ConversionFailedException when the content is no readable XLSX workbook
     */
    @NotNull MarkdownAnswer extract(byte @NotNull [] content, int maxSheets) {
        try (var directory = TemporaryDirectory.create("xlsx-"); var opened = new ReadOnlyWorkbook(openWorkbook(directory, content))) {
            var workbook = opened.workbook();
            var reader = new XSSFReader(workbook);
            var cells = new CellText(new ReadOnlySharedStringsTable(workbook, false), reader.getStylesTable(), isDate1904(reader));
            var converted = new ArrayList<Sheet>();
            var remainingCharacters = maxCharacters;
            var worksheetCount = 0;
            var sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
            while (sheets.hasNext()) {
                try (var sheet = sheets.next()) {
                    if (!XSSFRelation.WORKSHEET.getContentType().equals(sheets.getSheetPart().getContentType())) {
                        continue;
                    }
                    worksheetCount++;
                    if (worksheetCount <= maxSheets && remainingCharacters > 0) {
                        var name = CONTROL_CHARACTERS.matcher(sheets.getSheetName()).replaceAll(" ");
                        var markdown = markdownOf(worksheetCount, name, rowsOf(sheet, cells, remainingCharacters), remainingCharacters);
                        remainingCharacters -= markdown.length();
                        converted.add(new Sheet(name, markdown));
                    }
                }
            }
            if (worksheetCount > converted.size()) {
                LOG.warn("The workbook has {} worksheets; only the first {} are converted.", worksheetCount, converted.size());
            }
            return new MarkdownAnswer(converted, worksheetCount);
        } catch (IOException | OpenXML4JException | SAXException | XmlException | ParserConfigurationException | RuntimeException e) {
            // POI reports a damaged or foreign file with unchecked exceptions too; either way the workbook is not converted.
            throw new ConversionFailedException("The spreadsheet could not be read: %s".formatted(e.getMessage()), e);
        }
    }

    private static OPCPackage openWorkbook(TemporaryDirectory directory, byte[] content) throws IOException, InvalidFormatException {
        var file = Files.write(directory.path().resolve("workbook.xlsx"), content);
        return OPCPackage.open(file.toFile(), PackageAccess.READ);
    }

    /** A workbook opened read-only, released without saving when closed. */
    private record ReadOnlyWorkbook(OPCPackage workbook) implements AutoCloseable {
        @Override
        public void close() {
            workbook.revert();
        }
    }

    private static boolean isDate1904(XSSFReader reader) throws IOException, OpenXML4JException, XmlException {
        try (var workbookXml = reader.getWorkbookData()) {
            var workbook = WorkbookDocument.Factory.parse(workbookXml).getWorkbook();
            return workbook.isSetWorkbookPr() && workbook.getWorkbookPr().getDate1904();
        }
    }

    // The parsing stops once the collected cell texts reach the limit, so that neither the rows nor one row outgrow it in memory.
    private static SheetRows rowsOf(InputStream sheet, CellText cells, int maxCharacters)
            throws IOException, SAXException, ParserConfigurationException {
        var handler = new SheetHandler(cells, maxCharacters);
        var parser = XMLHelper.newXMLReader();
        parser.setContentHandler(handler);
        try {
            parser.parse(new InputSource(sheet));
        } catch (CharacterLimitReachedException _) {
            return new SheetRows(handler.rows, true);
        }
        return new SheetRows(handler.rows, false);
    }

    /** The worksheet's section, its table ending at the cell that reaches the character limit or where its rows were cut. */
    static @NotNull String markdownOf(int position, @NotNull String name, @NotNull SheetRows sheetRows, int maxCharacters) {
        var heading = SHEET_HEADING.formatted(position, name);
        var rows = sheetRows.rows();
        if (rows.isEmpty()) {
            return "%s\n\n%s".formatted(heading, EMPTY_SHEET);
        }
        var columnCount = rows.stream().mapToInt(row -> row.cells().lastKey() + 1).max().orElseThrow();
        var table = new StringBuilder(heading).append("\n\n| ").append(ROW_HEADER).append(" |");
        for (int column = 0; column < columnCount; column++) {
            table.append(' ').append(CellReference.convertNumToColString(column)).append(" |");
        }
        table.append("\n|-----|").append("---|".repeat(columnCount));
        for (var row : rows) {
            table.append("\n| ").append(row.number()).append(" |");
            for (int column = 0; column < columnCount; column++) {
                if (table.length() >= maxCharacters) {
                    return table.append("\n\n").append(CUT_TABLE).toString();
                }
                table.append(' ').append(escaped(row.cells().getOrDefault(column, ""))).append(" |");
            }
        }
        return sheetRows.isCut() ? table.append("\n\n").append(CUT_TABLE).toString() : table.toString();
    }

    private static String escaped(String cellText) {
        return LINE_BREAK.matcher(cellText.strip().replace("|", "\\|")).replaceAll("<br>");
    }

    /** A row that holds a value: its number in the sheet and its non-blank cell texts by zero-based column. */
    record SheetRow(int number, @NotNull SortedMap<Integer, String> cells) {
    }

    /** The rows of a worksheet that hold a value, and whether the character limit cut them short. */
    record SheetRows(@NotNull List<SheetRow> rows, boolean isCut) {
    }

    /** Ends the parsing of a worksheet whose collected cell texts reached the character limit. */
    private static final class CharacterLimitReachedException extends SAXException {
    }

    /** Collects the rows that hold a value, in the order of the sheet's XML, with their positions. */
    private static final class SheetHandler extends DefaultHandler {
        private final CellText cells;
        private final int maxCharacters;
        private final List<SheetRow> rows = new ArrayList<>();
        private long collectedCharacters;
        private final StringBuilder text = new StringBuilder();
        private SortedMap<Integer, String> rowCells = new TreeMap<>();
        private int rowNumber;
        private int column = -1;
        private String cellType = CellText.NUMBER_TYPE;
        private @Nullable String styleIndex;
        private @Nullable String storedValue;
        private @Nullable StringBuilder inlineText;
        private boolean isCollectingText;
        private boolean isInPhoneticRun;

        private SheetHandler(CellText cells, int maxCharacters) {
            this.cells = cells;
            this.maxCharacters = maxCharacters;
        }

        @Override
        public void startElement(String uri, String localName, String qualifiedName, Attributes attributes) {
            switch (localName) {
                case "row" -> startRow(attributes);
                case "c" -> startCell(attributes);
                case "v" -> startText();
                case "is" -> inlineText = new StringBuilder();
                case "rPh" -> isInPhoneticRun = true;
                case "t" -> {
                    text.setLength(0);
                    isCollectingText = inlineText != null && !isInPhoneticRun;
                }
                default -> {
                    // Formulas, merged ranges and the other elements of a sheet hold no stored value.
                }
            }
        }

        @Override
        public void characters(char[] characters, int start, int length) {
            if (isCollectingText) {
                text.append(characters, start, length);
            }
        }

        @Override
        public void endElement(String uri, String localName, String qualifiedName) throws SAXException {
            switch (localName) {
                case "v" -> {
                    storedValue = text.toString();
                    isCollectingText = false;
                }
                case "t" -> {
                    if (isCollectingText && inlineText != null) {
                        inlineText.append(text);
                    }
                    text.setLength(0);
                    isCollectingText = false;
                }
                case "rPh" -> isInPhoneticRun = false;
                case "c" -> endCell();
                case "row" -> {
                    if (!rowCells.isEmpty()) {
                        rows.add(new SheetRow(rowNumber, rowCells));
                    }
                }
                default -> {
                    // Only the elements above end a value, a cell or a row.
                }
            }
        }

        private void endCell() throws CharacterLimitReachedException {
            var value = cells.of(cellType, storedValue, inlineText == null ? null : inlineText.toString(), styleIndex);
            if (value.isEmpty() || value.get().isBlank()) {
                return;
            }
            rowCells.put(column, value.get());
            collectedCharacters += value.get().length() + CELL_MARKUP_CHARACTERS;
            if (collectedCharacters >= maxCharacters) {
                rows.add(new SheetRow(rowNumber, rowCells));
                throw new CharacterLimitReachedException();
            }
        }

        // A row or a cell without its reference follows the previous one, as the format defines.
        private void startRow(Attributes attributes) {
            var reference = attributes.getValue("r");
            rowNumber = reference == null ? rowNumber + 1 : Integer.parseInt(reference);
            rowCells = new TreeMap<>();
            column = -1;
        }

        private void startCell(Attributes attributes) {
            var reference = attributes.getValue("r");
            column = reference == null ? column + 1 : new CellReference(reference).getCol();
            cellType = attributes.getValue("t") == null ? CellText.NUMBER_TYPE : attributes.getValue("t");
            styleIndex = attributes.getValue("s");
            storedValue = null;
            inlineText = null;
        }

        private void startText() {
            text.setLength(0);
            isCollectingText = true;
        }
    }

    /**
     * The text of a stored spreadsheet cell of one workbook: numbers in the General format as their stored value in full, other numbers
     * as their number format displays them, booleans as
     * {@code True}/{@code False}, date-formatted numbers as a date and time, a time of day or a duration.
     */
    static final class CellText {
        static final String NUMBER_TYPE = "n";
        private static final String SHARED_STRING_TYPE = "s";
        private static final String BOOLEAN_TYPE = "b";
        private static final String INLINE_STRING_TYPE = "inlineStr";
        private static final String INVALID_DATE = "#VALUE!";
        private static final Pattern QUOTED_OR_BRACKETED = Pattern.compile("\".*?\"|\\[(?!hh?\\]|mm?\\]|ss?\\])[^\\]]*\\]");
        private static final Pattern DATE_PART = Pattern.compile("(?<![_\\\\])[dmhysDMHYS]");
        private static final Pattern ELAPSED_TIME = Pattern.compile(
                "\\[hh?\\](:mm(:ss(\\.0*)?)?)?|\\[mm?\\](:ss(\\.0*)?)?|\\[ss?\\](\\.0*)?", CASE_INSENSITIVE);
        private static final String UNDEFINED_BUILTIN_FORMAT_PREFIX = "reserved-";
        private static final LocalDateTime WINDOWS_EPOCH = LocalDateTime.of(1899, 12, 30, 0, 0);
        private static final LocalDateTime MAC_EPOCH = LocalDateTime.of(1904, 1, 1, 0, 0);
        // Serial days below this in the 1900 date system lie before the fictitious 29 February 1900 that the system counts.
        private static final int FIRST_SERIAL_AFTER_LEAP_DAY = 60;
        private static final long SECONDS_PER_DAY = 86_400;
        private static final long MILLIS_PER_SECOND = 1_000;
        private static final long MICROS_PER_SECOND = 1_000_000;
        private static final long MICROS_PER_DAY = SECONDS_PER_DAY * MICROS_PER_SECOND;
        private static final long NANOS_PER_MICRO = 1_000;
        private static final long NANOS_PER_MILLI = 1_000_000;
        private static final long MAX_DURATION_DAYS = 999_999_999;
        private static final int MAX_YEAR = 9999;
        private static final String GENERAL_FORMAT = BuiltinFormats.getBuiltinFormat(0);

        private final SharedStrings sharedStrings;
        private final @Nullable StylesTable styles;
        private final boolean date1904;
        private final DataFormatter numberFormatter = new DataFormatter(Locale.ROOT);

        CellText(@NotNull SharedStrings sharedStrings, @Nullable StylesTable styles, boolean date1904) {
            this.sharedStrings = sharedStrings;
            this.styles = styles;
            this.date1904 = date1904;
        }

        /**
         * The cell's text, empty when the cell holds no value.
         *
         * @param type        the cell's stored type attribute, {@code n} when it has none
         * @param storedValue the text of the cell's value element
         * @param inlineText  the text of the cell's inline string, without phonetic runs
         * @param styleIndex  the cell's style attribute
         */
        @NotNull Optional<String> of(@NotNull String type, @Nullable String storedValue, @Nullable String inlineText,
                                     @Nullable String styleIndex) {
            if (INLINE_STRING_TYPE.equals(type)) {
                return Optional.ofNullable(inlineText);
            }
            if (storedValue == null || storedValue.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(switch (type) {
                case SHARED_STRING_TYPE -> sharedStrings.getItemAt(Integer.parseInt(storedValue.strip())).getString();
                case BOOLEAN_TYPE -> new BigInteger(storedValue.strip()).signum() != 0 ? "True" : "False";
                case NUMBER_TYPE -> number(storedValue, styleIndex);
                default -> storedValue;
            });
        }

        private String number(String raw, @Nullable String styleIndex) {
            var value = Double.parseDouble(raw);
            var style = styleOf(styleIndex).filter(cellStyle -> isDefinedFormat(cellStyle.getDataFormatString()));
            var format = style.map(XSSFCellStyle::getDataFormatString).orElse(GENERAL_FORMAT);
            if (isDateFormat(format)) {
                return isElapsedTimeFormat(format) ? duration(value) : dateTime(value, date1904 ? MAC_EPOCH : WINDOWS_EPOCH);
            }
            // The General format shows 12 or more digits in scientific notation, which would cut an ID or a barcode short.
            if (format.equalsIgnoreCase(GENERAL_FORMAT)) {
                return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
            }
            return numberFormatter.formatRawCellContents(value, style.map(XSSFCellStyle::getDataFormat).orElse((short) 0), format);
        }

        private static boolean isDefinedFormat(@Nullable String format) {
            return format != null && !format.startsWith(UNDEFINED_BUILTIN_FORMAT_PREFIX);
        }

        private Optional<XSSFCellStyle> styleOf(@Nullable String styleIndex) {
            var index = styleIndex == null ? 0 : Integer.parseInt(styleIndex);
            return styles == null || index >= styles.getNumCellStyles() ? Optional.empty() : Optional.of(styles.getStyleAt(index));
        }

        static boolean isDateFormat(@Nullable String format) {
            if (format == null || format.startsWith(UNDEFINED_BUILTIN_FORMAT_PREFIX)) {
                return false;
            }
            var firstSection = QUOTED_OR_BRACKETED.matcher(format.split(";", -1)[0]).replaceAll("");
            return DATE_PART.matcher(firstSection).find();
        }

        private static boolean isElapsedTimeFormat(String format) {
            return ELAPSED_TIME.matcher(format.split(";", -1)[0]).find();
        }

        private static String dateTime(double value, LocalDateTime epoch) {
            var day = Math.floor(value);
            var millis = (long) Math.rint((value - day) * SECONDS_PER_DAY * MILLIS_PER_SECOND);
            var millisPerDay = SECONDS_PER_DAY * MILLIS_PER_SECOND;
            if (value >= 0 && value < 1 && millis < millisPerDay) {
                return timeOfDay(LocalTime.ofNanoOfDay(millis * NANOS_PER_MILLI));
            }
            var leapDayCorrection = value > 0 && value < FIRST_SERIAL_AFTER_LEAP_DAY && epoch.equals(WINDOWS_EPOCH) ? 1 : 0;
            if (Math.abs(day) > MAX_DURATION_DAYS) {
                return INVALID_DATE;
            }
            var dateTime = epoch.plusDays((long) day + leapDayCorrection).plusNanos(millis * NANOS_PER_MILLI);
            if (dateTime.getYear() < 1 || dateTime.getYear() > MAX_YEAR) {
                return INVALID_DATE;
            }
            return "%04d-%02d-%02d %s".formatted(dateTime.getYear(), dateTime.getMonthValue(), dateTime.getDayOfMonth(),
                    timeOfDay(dateTime.toLocalTime()));
        }

        private static String timeOfDay(LocalTime time) {
            var micros = time.getNano() / NANOS_PER_MICRO;
            var text = "%02d:%02d:%02d".formatted(time.getHour(), time.getMinute(), time.getSecond());
            return micros == 0 ? text : "%s.%06d".formatted(text, micros);
        }

        /** A duration in days, rounded to milliseconds when it has a fraction of a second, written as {@code 1 day, 2:00:00}. */
        private static String duration(double days) {
            if (Math.abs(days) > MAX_DURATION_DAYS) {
                return INVALID_DATE;
            }
            var micros = new BigDecimal(days).multiply(BigDecimal.valueOf(MICROS_PER_DAY))
                    .setScale(0, RoundingMode.HALF_EVEN).longValueExact();
            var fraction = Math.floorMod(micros, MICROS_PER_SECOND);
            if (fraction != 0) {
                var roundedFraction = BigDecimal.valueOf(fraction).setScale(-3, RoundingMode.HALF_EVEN).longValueExact();
                micros = Math.floorDiv(micros, MICROS_PER_SECOND) * MICROS_PER_SECOND + roundedFraction;
            }
            var wholeDays = Math.floorDiv(micros, MICROS_PER_DAY);
            var time = LocalTime.ofNanoOfDay(Math.floorMod(micros, MICROS_PER_DAY) * NANOS_PER_MICRO);
            var clock = "%d:%02d:%02d".formatted(time.getHour(), time.getMinute(), time.getSecond());
            var subSecond = time.getNano() == 0 ? "" : ".%06d".formatted(time.getNano() / NANOS_PER_MICRO);
            var dayPart = wholeDays == 0 ? "" : "%d day%s, ".formatted(wholeDays, Math.abs(wholeDays) == 1 ? "" : "s");
            return "%s%s%s".formatted(dayPart, clock, subSecond);
        }
    }
}
