package com.spendinganalyzer.service;

import com.spendinganalyzer.dto.ColumnDetectionResult;
import com.spendinganalyzer.model.ParsedTransaction;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class FileParsingService {

    private static final Pattern DATE_HEADERS =
            Pattern.compile("^(date|transaction date|posted date|posting date)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DESC_HEADERS =
            Pattern.compile("^(description|memo|payee|name|merchant|details)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern AMOUNT_HEADERS =
            Pattern.compile("^(amount|transaction amount)$", Pattern.CASE_INSENSITIVE);
    /**
     * This app's own transactions export carries both an unsigned {@code amount} (direction is in
     * {@code type}) and a {@code signed_amount}. Reading the unsigned one as a signed amount would
     * re-import every debit as a credit, so a signed column wins whenever a file has one.
     */
    private static final Pattern SIGNED_AMOUNT_HEADERS =
            Pattern.compile("^signed[ _]amount$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEBIT_HEADERS =
            Pattern.compile("^(debit|withdrawal|amount debit)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDIT_HEADERS =
            Pattern.compile("^(credit|deposit|amount credit)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CATEGORY_HEADERS =
            Pattern.compile("^(category|type of transaction)$", Pattern.CASE_INSENSITIVE);

    /** U+FEFF, built from its code point so the source holds no invisible character. */
    private static final String BYTE_ORDER_MARK = String.valueOf((char) 0xFEFF);

    /**
     * What a statement holds.
     *
     * @param unreadable rows left out because their date, description or amount couldn't be read -- so
     *                   the import can say so, rather than a missing payment passing unnoticed. A blank
     *                   row or a zero amount isn't one: there was nothing to read.
     */
    public record ParsedFile(List<ParsedTransaction> transactions, int unreadable) {
        static final ParsedFile EMPTY = new ParsedFile(List.of(), 0);
    }

    /**
     * One row, by column name: its text, and -- from Excel -- the exact value of each number in it. A
     * cell's text is what the sheet shows, which can be rounded (12.50 formatted as "13") or dressed
     * up in ways no parser should have to undo, so an amount is read from the number when there is one.
     */
    private record Line(Map<String, String> text, Map<String, BigDecimal> numbers) {
        String text(String column) {
            return text.getOrDefault(column, "");
        }

        /** Signed; null when it's blank or isn't an amount. */
        BigDecimal amount(String column, StatementAmounts amounts) {
            BigDecimal shown = amounts.parse(text(column));
            BigDecimal exact = numbers.get(column);
            if (exact == null) return shown;
            // The exact size, going the way it's shown: a positive number can be formatted as "12.50 DR".
            return exact.signum() > 0 && shown != null && shown.signum() < 0 ? exact.negate() : exact;
        }
    }

    public static class ParseException extends RuntimeException {
        public ParseException(String message) {
            super(message);
        }
    }

    /**
     * Thrown instead of the plain {@link ParseException} specifically when required columns
     * couldn't be auto-detected, carrying the file's headers and whatever partial detection did
     * succeed -- {@link com.spendinganalyzer.controller.UploadController} turns this into a 422
     * with {@link #result} as the body, so the frontend can offer a mapping form instead of just
     * failing the import outright.
     */
    public static class ColumnDetectionException extends ParseException {
        public final transient ColumnDetectionResult result;

        public ColumnDetectionException(ColumnDetectionResult result) {
            super("Could not detect required columns (date, description, amount). Found headers: "
                    + String.join(", ", result.headers()));
            this.result = result;
        }
    }

    /**
     * An explicit column-to-header mapping, for when auto-detection can't confidently work out
     * every required column on its own. Any field left null falls back to the usual header-name
     * guessing, so a caller only needs to specify the columns that actually need correcting.
     *
     * <p>Names are compared against headers with any byte-order mark removed, so a name is
     * stripped the same way here -- otherwise a name copied from a BOM-carrying header could
     * never match.
     */
    public record ColumnMapping(
            String dateColumn,
            String descriptionColumn,
            String amountColumn,
            String debitColumn,
            String creditColumn,
            String categoryColumn
    ) {
        public static final ColumnMapping AUTO = new ColumnMapping(null, null, null, null, null, null);

        public ColumnMapping {
            dateColumn = withoutByteOrderMark(dateColumn);
            descriptionColumn = withoutByteOrderMark(descriptionColumn);
            amountColumn = withoutByteOrderMark(amountColumn);
            debitColumn = withoutByteOrderMark(debitColumn);
            creditColumn = withoutByteOrderMark(creditColumn);
            categoryColumn = withoutByteOrderMark(categoryColumn);
        }
    }

    public List<ParsedTransaction> parseCsv(InputStream input) throws IOException {
        return parseCsv(input, ColumnMapping.AUTO);
    }

    public List<ParsedTransaction> parseCsv(InputStream input, ColumnMapping mapping) throws IOException {
        return readCsv(input, mapping, "USD").transactions();
    }

    /** @param currency of the account the file is for, which can settle the order its dates are in */
    public ParsedFile readCsv(InputStream input, ColumnMapping mapping, String currency) throws IOException {
        List<Line> rows = new ArrayList<>();
        String text = StatementText.decode(input.readAllBytes());
        // As lenient as Excel where nothing is lost by it: a blank header (from a trailing comma) is a
        // column to ignore, and text after a closing quote is kept. A quote that's never closed isn't
        // let through -- it would swallow every row after it.
        CSVFormat format = CSVFormat.DEFAULT.builder()
                .setHeader()
                .setSkipHeaderRecord(true)
                .setIgnoreSurroundingSpaces(true)
                .setTrim(true)
                .setAllowMissingColumnNames(true)
                .setTrailingData(true)
                .get();

        try (CSVParser parser = format.parse(new StringReader(text))) {
            // A file saved with a UTF-8 byte-order mark -- every CSV this app exports, and plenty
            // that Excel writes -- arrives with U+FEFF glued to the first header name, which
            // trim() leaves alone. Key rows by the stripped name so detection, the headers echoed
            // on a 422, and names mapped back from that form all see plain "date".
            List<String> headers = parser.getHeaderNames().stream()
                    .filter(h -> !withoutByteOrderMark(h).isBlank()).toList();
            if (headers.isEmpty()) {
                throw new ParseException("The file's first row has no column names. Take out anything above the"
                        + " row that says date, description and amount, and import it again.");
            }
            for (CSVRecord record : parser) {
                Map<String, String> row = new LinkedHashMap<>();
                for (String header : headers) {
                    row.put(withoutByteOrderMark(header), record.isSet(header) ? record.get(header) : "");
                }
                rows.add(new Line(row, Map.of()));
            }
        } catch (IOException | UncheckedIOException e) {
            // Read from memory, so this is never the disk or the network: only a quote can do it.
            // +2: the header, and counting from one -- what a spreadsheet or text editor shows.
            throw new ParseException("Row " + (rows.size() + 2) + " or one just after it opens a quotation mark (\")"
                    + " that's never closed, so the rest of the file can't be read. Fix that and import it again.");
        }

        return toTransactions(rows, mapping, currency);
    }

    public List<ParsedTransaction> parseExcel(InputStream input) throws IOException {
        return parseExcel(input, ColumnMapping.AUTO);
    }

    public List<ParsedTransaction> parseExcel(InputStream input, ColumnMapping mapping) throws IOException {
        return readExcel(input, mapping, "USD").transactions();
    }

    /** @param currency as for {@link #readCsv} */
    public ParsedFile readExcel(InputStream input, ColumnMapping mapping, String currency) throws IOException {
        List<Line> rows = new ArrayList<>();

        try (Workbook workbook = open(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            if (sheet == null) return ParsedFile.EMPTY;

            DataFormatter formatter = new DataFormatter();
            formatter.setUseCachedValuesForFormulaCells(true); // worked out just before, in evaluate()
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

            Row headerRow = sheet.getRow(sheet.getFirstRowNum());
            if (headerRow == null) return ParsedFile.EMPTY;

            List<String> headers = new ArrayList<>();
            short lastCol = headerRow.getLastCellNum();
            for (int c = 0; c < lastCol; c++) {
                Cell cell = headerRow.getCell(c, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
                headers.add(formatter.formatCellValue(cell).trim());
            }

            for (int r = sheet.getFirstRowNum() + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                Map<String, String> text = new LinkedHashMap<>();
                Map<String, BigDecimal> numbers = new HashMap<>();
                for (int c = 0; c < headers.size(); c++) {
                    String header = headers.get(c);
                    if (header.isEmpty()) continue;
                    Cell cell = row.getCell(c, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
                    evaluate(cell, evaluator);
                    text.put(header, cellToString(cell, formatter));
                    BigDecimal number = number(cell);
                    if (number != null) numbers.put(header, number);
                }
                rows.add(new Line(text, numbers));
            }
        }

        return toTransactions(rows, mapping, currency);
    }

    private static Workbook open(InputStream input) {
        try {
            return WorkbookFactory.create(input);
        } catch (EncryptedDocumentException e) {
            throw new ParseException("This workbook is protected with a password. Save a copy without one and import that.");
        } catch (IOException | RuntimeException e) {
            // POI has a different exception for each way a file can turn out not to be a workbook --
            // and many banks' ".xls" downloads are really web pages or text.
            throw new ParseException("This file couldn't be opened as an Excel workbook. If your bank offers"
                    + " a CSV or OFX download, try that, or open it in a spreadsheet app and save it as .xlsx first.");
        }
    }

    /**
     * Works a formula out and keeps the result with the cell. One using a function POI doesn't know
     * keeps the result it was saved with.
     */
    private static void evaluate(Cell cell, FormulaEvaluator evaluator) {
        if (cell.getCellType() != CellType.FORMULA) return;
        try {
            evaluator.evaluateFormulaCell(cell);
        } catch (RuntimeException e) {
            // The saved result will do.
        }
    }

    private static boolean isNumber(Cell cell) {
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return type == CellType.NUMERIC;
    }

    private static String cellToString(Cell cell, DataFormatter formatter) {
        // A date is read as one, not the way it's shown -- typed in, or worked out by a formula.
        return isNumber(cell) && DateUtil.isCellDateFormatted(cell)
                ? cell.getLocalDateTimeCellValue().toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
                : formatter.formatCellValue(cell).trim();
    }

    /** The number a cell holds or its formula comes to; null for text, blanks, dates and errors. */
    private static BigDecimal number(Cell cell) {
        if (!isNumber(cell) || DateUtil.isCellDateFormatted(cell)) return null;
        // Four decimals is past any currency's smallest unit; beyond that is floating-point residue.
        return BigDecimal.valueOf(cell.getNumericCellValue()).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private ParsedFile toTransactions(List<Line> rows, ColumnMapping mapping, String currency) {
        if (rows.isEmpty()) return ParsedFile.EMPTY;

        List<String> headers = new ArrayList<>(rows.get(0).text().keySet());

        // An explicit mapping only overrides the columns it actually names -- anything left null
        // still falls back to the usual guess, so correcting one wrong column doesn't require
        // re-specifying the ones auto-detection already got right.
        String dateCol = mapping.dateColumn() != null ? mapping.dateColumn() : findColumn(headers, DATE_HEADERS);
        String descCol = mapping.descriptionColumn() != null ? mapping.descriptionColumn() : findColumn(headers, DESC_HEADERS);
        String amountCol = mapping.amountColumn() != null ? mapping.amountColumn() : findAmountColumn(headers);
        String debitCol = mapping.debitColumn() != null ? mapping.debitColumn() : findColumn(headers, DEBIT_HEADERS);
        String creditCol = mapping.creditColumn() != null ? mapping.creditColumn() : findColumn(headers, CREDIT_HEADERS);
        String categoryCol = mapping.categoryColumn() != null ? mapping.categoryColumn() : findColumn(headers, CATEGORY_HEADERS);

        if (dateCol == null || descCol == null || (amountCol == null && debitCol == null && creditCol == null)) {
            throw new ColumnDetectionException(
                    new ColumnDetectionResult(headers, dateCol, descCol, amountCol, debitCol, creditCol, categoryCol));
        }

        // Both are read against the whole file: one row can't say whether 03/04 is March or April, or
        // whether an amount with no sign is money in or out, but the rows around it often can.
        StatementDates dates = StatementDates.forFile(rows.stream().map(r -> r.text(dateCol)).toList(), currency);
        StatementAmounts amounts = amountCol == null ? StatementAmounts.ALONE
                : StatementAmounts.forFile(rows.stream().map(r -> r.text(amountCol)).toList());

        List<ParsedTransaction> results = new ArrayList<>();
        int unreadable = 0;

        for (Line row : rows) {
            String dateRaw = row.text(dateCol);
            String descRaw = row.text(descCol);
            BigDecimal amount = amountCol != null
                    ? row.amount(amountCol, amounts)
                    : fromTwoColumns(row, debitCol, creditCol);

            String amountRaw = amountCol != null ? row.text(amountCol)
                    : (debitCol != null ? row.text(debitCol) : "") + (creditCol != null ? row.text(creditCol) : "");
            boolean blank = dateRaw.isBlank() && descRaw.isBlank() && amountRaw.isBlank();
            if (blank || (amount != null && amount.signum() == 0)) continue;

            String date = dates.parse(dateRaw);
            if (date == null || descRaw.isBlank() || amount == null) {
                unreadable++;
                continue;
            }

            String category = null;
            if (categoryCol != null) {
                String c = row.text(categoryCol).trim();
                category = c.isEmpty() ? null : c;
            }

            results.add(new ParsedTransaction(date, descRaw.trim(), amount.abs().doubleValue(),
                    amount.signum() < 0 ? "debit" : "credit", category));
        }

        return new ParsedFile(results, unreadable);
    }

    /**
     * From separate debit and credit columns: the column says which way, so a sign in it doesn't. Null
     * when neither holds an amount.
     */
    private static BigDecimal fromTwoColumns(Line row, String debitCol, String creditCol) {
        BigDecimal debit = debitCol == null ? null : row.amount(debitCol, StatementAmounts.ALONE);
        BigDecimal credit = creditCol == null ? null : row.amount(creditCol, StatementAmounts.ALONE);
        if (debit != null && debit.signum() != 0) return debit.abs().negate();
        if (credit != null && credit.signum() != 0) return credit.abs();
        return debit != null ? debit : credit;
    }

    private static String withoutByteOrderMark(String name) {
        return name == null ? null : name.replace(BYTE_ORDER_MARK, "");
    }

    private static String findAmountColumn(List<String> headers) {
        String signed = findColumn(headers, SIGNED_AMOUNT_HEADERS);
        return signed != null ? signed : findColumn(headers, AMOUNT_HEADERS);
    }

    private static String findColumn(List<String> headers, Pattern pattern) {
        return headers.stream()
                .filter(h -> pattern.matcher(h.trim()).matches())
                .findFirst()
                .orElse(null);
    }
}
