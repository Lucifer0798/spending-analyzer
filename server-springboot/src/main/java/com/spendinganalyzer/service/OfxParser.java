package com.spendinganalyzer.service;

import com.spendinganalyzer.model.ParsedTransaction;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads OFX statements -- what banks offer as "Quicken" (.qfx), "Microsoft Money" (.ofx) or
 * "QuickBooks Web Connect" (.qbo) downloads. Unlike a CSV there's nothing to guess: every
 * transaction has a posted date, a signed amount and the bank's own ID for it (FITID).
 *
 * <p>Two dialects exist: OFX 1.x is SGML, where a value's closing tag is optional
 * ({@code <NAME>COFFEE SHOP} then the next tag), and 2.x is XML. Rather than two parsers, this reads
 * each {@code <STMTTRN>} block and takes every {@code <TAG>value} pair in it up to the next
 * {@code <}, which is the same text in both. Aggregates ({@code <STMTTRN>...</STMTTRN>}) are closed
 * in both dialects, which is what makes the blocks findable.
 */
@Service
public class OfxParser {

    /**
     * What one statement holds, and the currency it states (null when it doesn't say).
     *
     * @param unreadable transactions left out for want of a usable date or amount
     */
    public record Statement(List<ParsedTransaction> transactions, String currency, int unreadable) {}

    private static final String OPEN = "<STMTTRN>";
    private static final String CLOSE = "</STMTTRN>";
    private static final Pattern FIELD = Pattern.compile("<([A-Za-z0-9.]+)>([^<]*)");
    private static final Pattern STATEMENT_START = Pattern.compile("<(?:CC)?STMTRS>", Pattern.CASE_INSENSITIVE);
    private static final Pattern CURRENCY = Pattern.compile("<CURDEF>\\s*([A-Za-z]{3})", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?)([0-9A-Fa-f]+);");

    public Statement parse(InputStream input) throws IOException {
        String text = StatementText.decode(input.readAllBytes());
        if (!text.toUpperCase(Locale.ROOT).contains("<OFX>")) {
            throw new FileParsingService.ParseException(
                    "This doesn't look like an OFX/QFX statement -- there's no <OFX> section in it.");
        }

        int statements = 0;
        Matcher starts = STATEMENT_START.matcher(text);
        while (starts.find()) statements++;
        if (statements > 1) {
            // Each account here has its own currency and its own duplicate checks, so one upload
            // can't sensibly land in several.
            throw new FileParsingService.ParseException("This file holds statements for " + statements
                    + " accounts. Download one account at a time and import each into its own account here.");
        }

        Matcher currency = CURRENCY.matcher(text);
        String currencyCode = currency.find() ? currency.group(1).toUpperCase(Locale.ROOT) : null;

        List<ParsedTransaction> transactions = new ArrayList<>();
        int unreadable = 0;
        for (String block : transactionBlocks(text)) {
            Map<String, String> fields = fields(block);
            ParsedTransaction t = toTransaction(fields);
            if (t != null) {
                transactions.add(t);
            } else {
                // A zero amount is a real, empty transaction, not one that couldn't be read.
                BigDecimal amount = amount(fields.get("TRNAMT"));
                if (amount == null || amount.signum() != 0) unreadable++;
            }
        }
        return new Statement(transactions, currencyCode, unreadable);
    }

    /**
     * The text of each {@code <STMTTRN>} block. Found with a single forward scan rather than a
     * {@code <STMTTRN>(.*?)</STMTTRN>} regex: on an upload with many opening tags and no closing one,
     * that regex re-scans to the end of the file from every opening tag -- quadratic time on input
     * anyone signed in can send. A block ends at its closing tag or, if a file leaves that out, at
     * the next opening one; an opening tag with neither after it is the end of the list.
     */
    static List<String> transactionBlocks(String text) {
        List<String> blocks = new ArrayList<>();
        // The closing tag found last time is reused until the scan passes it, and once there is
        // none left it's never searched for again -- so no stretch of text is scanned twice.
        int close = 0;
        int open = indexOfIgnoreCase(text, OPEN, 0);
        while (open >= 0) {
            int start = open + OPEN.length();
            if (close >= 0 && close < start) close = indexOfIgnoreCase(text, CLOSE, start);
            int next = indexOfIgnoreCase(text, OPEN, start);
            if (close < 0 && next < 0) break;
            int end = close < 0 ? next : next < 0 ? close : Math.min(close, next);
            blocks.add(text.substring(start, end));
            open = next;
        }
        return blocks;
    }

    /** Case-insensitive {@code indexOf} for an ASCII tag, without uppercasing a copy of the text. */
    private static int indexOfIgnoreCase(String text, String tag, int from) {
        for (int i = from, last = text.length() - tag.length(); i <= last; i++) {
            if (text.charAt(i) == '<' && text.regionMatches(true, i, tag, 0, tag.length())) return i;
        }
        return -1;
    }

    /** First value of each tag in the block -- a nested {@code <PAYEE><NAME>} can't override the row's own. */
    private static Map<String, String> fields(String block) {
        Map<String, String> fields = new HashMap<>();
        Matcher m = FIELD.matcher(block);
        while (m.find()) {
            String value = unescape(m.group(2)).trim();
            if (!value.isEmpty()) fields.putIfAbsent(m.group(1).toUpperCase(Locale.ROOT), value);
        }
        return fields;
    }

    /** Null for a row without a usable date or a non-zero amount -- skipped, as a bad CSV row is. */
    private static ParsedTransaction toTransaction(Map<String, String> f) {
        String date = date(f.getOrDefault("DTPOSTED", f.get("DTUSER")));
        BigDecimal amount = amount(f.get("TRNAMT"));
        if (date == null || amount == null || amount.signum() == 0) return null;

        String fitId = f.get("FITID");
        return new ParsedTransaction(
                date,
                description(f.get("NAME"), f.get("MEMO"), f.get("TRNTYPE")),
                amount.abs().doubleValue(),
                // The sign is authoritative; TRNTYPE ("POS", "XFER", "OTHER"...) varies by bank.
                amount.signum() < 0 ? "debit" : "credit",
                null,
                fitId);
    }

    /** {@code YYYYMMDD}, optionally followed by a time and a timezone -- only the calendar date is kept. */
    static String date(String value) {
        if (value == null || value.length() < 8) return null;
        String digits = value.substring(0, 8);
        try {
            return LocalDate.parse(digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8)).toString();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * OFX amounts are plain decimals with no thousands separators, but some European banks write the
     * decimal point as a comma -- so a single comma always is one here, even in "1,234". Banks that
     * group thousands anyway are read as any other statement's amounts are.
     */
    static BigDecimal amount(String value) {
        if (value == null) return null;
        int comma = value.indexOf(',');
        boolean decimalComma = comma >= 0 && comma == value.lastIndexOf(',') && value.indexOf('.') < 0;
        return StatementAmounts.ALONE.parse(decimalComma ? value.replace(',', '.') : value);
    }

    /**
     * NAME is the payee, often cut off at 32 characters; MEMO is where many banks put the rest. Both,
     * when they say different things -- what a CSV export of the same account usually shows -- but
     * never one repeated inside the other.
     */
    static String description(String name, String memo, String type) {
        String text;
        if (name != null && memo != null) {
            String n = name.toUpperCase(Locale.ROOT);
            String m = memo.toUpperCase(Locale.ROOT);
            text = n.contains(m) ? name : m.contains(n) ? memo : name + " - " + memo;
        } else if (name != null) {
            text = name;
        } else if (memo != null) {
            text = memo;
        } else {
            text = type != null ? type : "Transaction";
        }
        return text.replaceAll("\\s+", " ").trim();
    }

    /** The character an entity stands for -- or the entity as it's written, when there isn't one. */
    private static String character(Matcher entity) {
        try {
            int codePoint = Integer.parseInt(entity.group(2), entity.group(1).isEmpty() ? 10 : 16);
            return Character.isValidCodePoint(codePoint) ? Character.toString(codePoint) : entity.group();
        } catch (NumberFormatException e) {
            return entity.group(); // "&#ABC;": hex digits with no x to say so
        }
    }

    private static String unescape(String value) {
        Matcher m = NUMERIC_ENTITY.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(character(m)));
        }
        m.appendTail(sb);
        return sb.toString()
                .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&nbsp;", " ").replace("&amp;", "&");
    }
}
