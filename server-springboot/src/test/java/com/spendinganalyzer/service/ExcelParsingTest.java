package com.spendinganalyzer.service;

import com.spendinganalyzer.model.ParsedTransaction;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.poifs.crypt.EncryptionInfo;
import org.apache.poi.poifs.crypt.EncryptionMode;
import org.apache.poi.poifs.crypt.Encryptor;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Excel statements, built in memory the way a bank's export lays them out: real date cells, numbers
 * with formats, the odd formula. Every case runs as .xlsx and as legacy .xls, which go through
 * different halves of Apache POI -- these are what an upgrade of it has to keep passing.
 */
class ExcelParsingTest {

    private final FileParsingService parser = new FileParsingService();

    private static Workbook workbook(String format) {
        return format.equals("xlsx") ? new XSSFWorkbook() : new HSSFWorkbook();
    }

    private static byte[] bytes(Workbook wb) throws IOException {
        try (wb; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static Date date(int year, int month, int day) {
        return Date.from(LocalDate.of(year, month, day).atStartOfDay().toInstant(ZoneOffset.UTC));
    }

    private List<ParsedTransaction> parse(byte[] file) throws IOException {
        return parser.parseExcel(new ByteArrayInputStream(file));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"xlsx", "xls"})
    @DisplayName("date cells, formatted and negative amounts, a formula, a text date, and a blank row")
    void typicalStatement(String format) throws IOException {
        Workbook wb = workbook(format);
        CreationHelper helper = wb.getCreationHelper();
        CellStyle dateStyle = wb.createCellStyle();
        dateStyle.setDataFormat(helper.createDataFormat().getFormat("dd/mm/yyyy"));
        CellStyle moneyStyle = wb.createCellStyle();
        moneyStyle.setDataFormat(helper.createDataFormat().getFormat("#,##0.00"));

        Sheet sheet = wb.createSheet("Statement");
        Row header = sheet.createRow(0);
        header.createCell(0).setCellValue("Date");
        header.createCell(1).setCellValue("Description");
        header.createCell(2).setCellValue("Amount");

        Row r1 = sheet.createRow(1);
        r1.createCell(0).setCellValue(date(2026, 5, 1));
        r1.getCell(0).setCellStyle(dateStyle);
        r1.createCell(1).setCellValue("COFFEE SHOP");
        r1.createCell(2).setCellValue(-4.5);

        Row r2 = sheet.createRow(2);
        r2.createCell(0).setCellValue(date(2026, 5, 2));
        r2.getCell(0).setCellStyle(dateStyle);
        r2.createCell(1).setCellValue("SALARY");
        r2.createCell(2).setCellValue(2400);
        r2.getCell(2).setCellStyle(moneyStyle);   // shows as 2,400.00

        Row r3 = sheet.createRow(3);
        r3.createCell(0).setCellValue("2026-05-03");   // a date typed as text
        r3.createCell(1).setCellValue("SPLIT BILL");
        r3.createCell(2).setCellFormula("-10-2.5");

        // Row 4 left out entirely; row 5 follows the gap.
        Row r5 = sheet.createRow(5);
        r5.createCell(0).setCellValue(date(2026, 5, 31));
        r5.getCell(0).setCellStyle(dateStyle);
        r5.createCell(1).setCellValue("  RENT  ");
        r5.createCell(2).setCellValue(-1234.56);
        r5.getCell(2).setCellStyle(moneyStyle);   // shows as -1,234.56

        assertThat(parse(bytes(wb))).containsExactly(
                new ParsedTransaction("2026-05-01", "COFFEE SHOP", 4.5, "debit", null),
                new ParsedTransaction("2026-05-02", "SALARY", 2400.0, "credit", null),
                new ParsedTransaction("2026-05-03", "SPLIT BILL", 12.5, "debit", null),
                new ParsedTransaction("2026-05-31", "RENT", 1234.56, "debit", null));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"xlsx", "xls"})
    @DisplayName("separate debit and credit columns, a category column, and a blank trailing header")
    void debitCreditColumns(String format) throws IOException {
        Workbook wb = workbook(format);
        CellStyle dateStyle = wb.createCellStyle();
        dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("yyyy-mm-dd"));

        Sheet sheet = wb.createSheet();
        Row header = sheet.createRow(0);
        String[] names = {"Posted Date", "Payee", "Withdrawal", "Deposit", "Category", ""};
        for (int i = 0; i < names.length; i++) header.createCell(i).setCellValue(names[i]);

        Row out = sheet.createRow(1);
        out.createCell(0).setCellValue(date(2026, 6, 10));
        out.getCell(0).setCellStyle(dateStyle);
        out.createCell(1).setCellValue("GROCER");
        out.createCell(2).setCellValue(82.15);
        out.createCell(4).setCellValue("Groceries");

        Row in = sheet.createRow(2);
        in.createCell(0).setCellValue(date(2026, 6, 11));
        in.getCell(0).setCellStyle(dateStyle);
        in.createCell(1).setCellValue("REFUND");
        in.createCell(3).setCellValue(15);
        in.createCell(5).setCellValue("ignored -- no header");

        assertThat(parse(bytes(wb))).containsExactly(
                new ParsedTransaction("2026-06-10", "GROCER", 82.15, "debit", "Groceries"),
                new ParsedTransaction("2026-06-11", "REFUND", 15.0, "credit", null));
    }

    /** One row per amount: the number in the cell, shown with that format. */
    private List<Double> signedAmounts(String format, Object[]... amounts) throws IOException {
        Workbook wb = workbook(format);
        CreationHelper helper = wb.getCreationHelper();
        Sheet sheet = wb.createSheet("Statement");
        Row header = sheet.createRow(0);
        header.createCell(0).setCellValue("Date");
        header.createCell(1).setCellValue("Description");
        header.createCell(2).setCellValue("Amount");
        for (int i = 0; i < amounts.length; i++) {
            CellStyle style = wb.createCellStyle();
            style.setDataFormat(helper.createDataFormat().getFormat((String) amounts[i][1]));
            Row row = sheet.createRow(i + 1);
            row.createCell(0).setCellValue("2026-05-01");
            row.createCell(1).setCellValue("ROW " + i);
            row.createCell(2).setCellValue((double) amounts[i][0]);
            row.getCell(2).setCellStyle(style);
        }
        return parse(bytes(wb)).stream().map(t -> "debit".equals(t.type()) ? -t.amount() : t.amount()).toList();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"xlsx", "xls"})
    @DisplayName("reads the number in the cell, not the rounded or decorated way it's shown")
    void readsNumbersNotTheirFormat(String format) throws IOException {
        assertThat(signedAmounts(format,
                new Object[]{-12.5, "0"},
                new Object[]{-1234.56, "#,##0"},
                new Object[]{-0.4, "0"},
                new Object[]{-1234.56, "0.00E+00"},
                new Object[]{-1234.5, "#,##0.00 \"kr\""},
                new Object[]{-99.99, "\"Rs. \"#,##0.00;(\"Rs. \"#,##0.00)"},
                new Object[]{-12.5, "0.00;[Red]0.00"},
                new Object[]{0.1 + 0.2, "0.00"}))
                .containsExactly(-12.5, -1234.56, -0.4, -1234.56, -1234.5, -99.99, -12.5, 0.3);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"xlsx", "xls"})
    @DisplayName("a DR or CR in the cell's format still says which way the money went")
    void directionFromTheFormat(String format) throws IOException {
        assertThat(signedAmounts(format,
                new Object[]{12.5, "0.00\" DR\""},
                new Object[]{500.0, "0.00\" CR\""}))
                .containsExactly(-12.5, 500.0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"xlsx", "xls"})
    @DisplayName("a date worked out by a formula is read as a date, saved with its result or without")
    void dateFromFormula(String format) throws IOException {
        for (boolean savedWithResults : List.of(true, false)) dateFromFormula(format, savedWithResults);
    }

    private void dateFromFormula(String format, boolean savedWithResults) throws IOException {
        Workbook wb = workbook(format);
        CreationHelper helper = wb.getCreationHelper();
        CellStyle dateStyle = wb.createCellStyle();
        dateStyle.setDataFormat(helper.createDataFormat().getFormat("dd/mm/yy"));
        Sheet sheet = wb.createSheet("Statement");
        Row header = sheet.createRow(0);
        header.createCell(0).setCellValue("Date");
        header.createCell(1).setCellValue("Description");
        header.createCell(2).setCellValue("Amount");
        Row row = sheet.createRow(1);
        row.createCell(0).setCellFormula("DATE(2026,12,3)");
        row.getCell(0).setCellStyle(dateStyle);
        row.createCell(1).setCellValue("EARLY DECEMBER");
        row.createCell(2).setCellFormula("-10-2.5");
        // Excel saves each formula with its result; other programs often leave that to whoever opens it.
        if (savedWithResults) helper.createFormulaEvaluator().evaluateAll();

        assertThat(parse(bytes(wb))).containsExactly(
                new ParsedTransaction("2026-12-03", "EARLY DECEMBER", 12.5, "debit", null));
    }

    @Test
    @DisplayName("a password-protected workbook, and a file that isn't one, are refused in plain words")
    void refusesWhatItCannotOpen() throws Exception {
        ByteArrayOutputStream locked = new ByteArrayOutputStream();
        try (POIFSFileSystem fs = new POIFSFileSystem()) {
            Encryptor encryptor = new EncryptionInfo(EncryptionMode.agile).getEncryptor();
            encryptor.confirmPassword("example");
            try (Workbook wb = workbook("xlsx"); OutputStream out = encryptor.getDataStream(fs)) {
                wb.createSheet("Statement");
                wb.write(out);
            }
            fs.writeFilesystem(locked);
        }
        assertThatThrownBy(() -> parse(locked.toByteArray()))
                .isInstanceOf(FileParsingService.ParseException.class).hasMessageContaining("password");

        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(zip)) {
            out.putNextEntry(new ZipEntry("notes.txt"));
            out.write("not a workbook".getBytes(StandardCharsets.UTF_8));
        }
        // What an old .doc or .msg looks like inside: the same container as .xls, without a workbook in it.
        ByteArrayOutputStream document = new ByteArrayOutputStream();
        try (POIFSFileSystem fs = new POIFSFileSystem()) {
            fs.createDocument(new ByteArrayInputStream(new byte[]{1, 2, 3}), "WordDocument");
            fs.writeFilesystem(document);
        }
        for (byte[] file : List.of(zip.toByteArray(), document.toByteArray(), "<html><table></table></html>".getBytes(StandardCharsets.UTF_8),
                "Date\tAmount\n".getBytes(StandardCharsets.UTF_8))) {
            assertThatThrownBy(() -> parse(file))
                    .isInstanceOf(FileParsingService.ParseException.class).hasMessageContaining("Excel workbook");
        }
    }
}
