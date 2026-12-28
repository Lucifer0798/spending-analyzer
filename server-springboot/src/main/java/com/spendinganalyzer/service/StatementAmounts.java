package com.spendinganalyzer.service;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the amounts in one statement, signed: money out is negative.
 *
 * <p>Banks write them many ways -- {@code -4.50}, {@code (99.99)}, {@code £12.50}, {@code ₹1,23,456.78},
 * {@code 12.50-}, {@code 12.50 DR}, {@code 1.234,56} -- and anything else comes back as null rather than
 * as a best guess: a misread amount is worse than a row that's left out and counted.
 *
 * <p><b>The decimal point.</b> With both a dot and a comma, it's whichever comes last. A comma alone is
 * one when it isn't followed by exactly three digits: {@code 12,50} is twelve and a half,
 * {@code 1,234} is over a thousand. A dot alone always is.
 *
 * <p><b>CR and DR.</b> Some card statements mark only the money coming in ("500.00 Cr") and leave
 * purchases bare. In a file like that -- credits marked, nothing marked as a debit and nothing negative
 * -- {@link #forFile} reads the bare amounts as money out.
 */
final class StatementAmounts {

    /** Amounts on their own, with no file around them to say what a bare one means: it's money in. */
    static final StatementAmounts ALONE = new StatementAmounts(false);

    private static final Set<String> DEBIT_MARKS = Set.of("D", "DR", "DB", "DBT", "DEBIT", "OUT");
    private static final Set<String> CREDIT_MARKS = Set.of("C", "CR", "CREDIT", "IN");

    /** Currency symbols, and every kind of space, including the no-break ones used between thousands. */
    private static final Pattern IGNORED = Pattern.compile("[\\p{Sc}\\s\\u00A0\\u2007\\u2009\\u202F]");
    /** The real minus sign and the dashes that stand in for it. */
    private static final Pattern MINUS_SIGNS = Pattern.compile("[\\u2212\\u2010-\\u2014]");
    /** What a spreadsheet writes for a large or tiny number: 1.23E+05. */
    private static final Pattern SCIENTIFIC = Pattern.compile("^[-+]?\\d+(?:\\.\\d+)?[eE][-+]?\\d{1,2}$");
    private static final Pattern NUMBER = Pattern.compile("\\d[\\d.,'\\u2019]*");
    /** Around the number: a sign, parentheses, a currency ("USD", "Rs.", "kr") or a CR/DR mark. */
    private static final Pattern SURROUNDINGS = Pattern.compile("[\\p{L}.()+-]*");
    /** Whole thousands: 1,234,567 -- or 1,23,456, as India groups them. */
    private static final Pattern THOUSANDS = Pattern.compile("^\\d{1,3}(?:[.,]\\d{2,3})*[.,]\\d{3}$");

    /** How an amount says which way the money went. */
    private enum Mark { NONE, DEBIT, CREDIT }

    private record Amount(BigDecimal size, Mark mark) {}

    private final boolean bareIsDebit;

    private StatementAmounts(boolean bareIsDebit) {
        this.bareIsDebit = bareIsDebit;
    }

    /** Works out from every amount in the file whether bare ones are money out -- see the class comment. */
    static StatementAmounts forFile(Collection<String> amounts) {
        boolean anyCredit = false;
        boolean anyDebit = false;
        for (String raw : amounts) {
            Amount amount = read(raw);
            if (amount == null) continue;
            if (amount.mark() == Mark.CREDIT) anyCredit = true;
            if (amount.mark() == Mark.DEBIT) anyDebit = true;
        }
        return new StatementAmounts(anyCredit && !anyDebit);
    }

    /** The amount, signed; null when it isn't one. */
    BigDecimal parse(String raw) {
        Amount amount = read(raw);
        if (amount == null) return null;
        boolean out = amount.mark() == Mark.DEBIT || (bareIsDebit && amount.mark() == Mark.NONE);
        return out ? amount.size().negate() : amount.size();
    }

    private static Amount read(String raw) {
        if (raw == null) return null;
        String s = MINUS_SIGNS.matcher(IGNORED.matcher(raw).replaceAll("")).replaceAll("-");

        if (SCIENTIFIC.matcher(s).matches()) {
            BigDecimal value = new BigDecimal(s);
            return new Amount(value.abs(), value.signum() < 0 ? Mark.DEBIT : Mark.NONE);
        }

        Matcher number = NUMBER.matcher(s);
        if (!number.find()) return null;
        int start = number.start();
        // ".50" -- but not the dot of "Rs.50".
        if (start > 0 && s.charAt(start - 1) == '.' && (start == 1 || !Character.isLetter(s.charAt(start - 2)))) start--;

        BigDecimal size = size(s.substring(start, number.end()));
        Mark mark = mark(s.substring(0, start), s.substring(number.end()));
        return size == null || mark == null ? null : new Amount(size, mark);
    }

    /** Which way it went, from what's around the number; null when that doesn't belong around an amount. */
    private static Mark mark(String before, String after) {
        if (!SURROUNDINGS.matcher(before).matches() || !SURROUNDINGS.matcher(after).matches()) return null;

        String around = before + after;
        long minuses = around.chars().filter(c -> c == '-').count();
        long pluses = around.chars().filter(c -> c == '+').count();
        if (minuses + pluses > 1) return null;

        // One pair of parentheses around the number, or none at all.
        boolean parenthesised = before.indexOf('(') >= 0 && after.indexOf(')') >= 0;
        long parentheses = around.chars().filter(c -> c == '(' || c == ')').count();
        if (parentheses != (parenthesised ? 2 : 0)) return null;

        String lead = letters(before);
        String tail = letters(after);
        // "C$12.50" is Canadian dollars, so a single letter in front is never a mark.
        boolean leadMarks = lead.length() > 1;
        boolean debit = DEBIT_MARKS.contains(tail) || (leadMarks && DEBIT_MARKS.contains(lead));
        boolean credit = CREDIT_MARKS.contains(tail) || (leadMarks && CREDIT_MARKS.contains(lead));
        // Anything else has to look like a currency: "Rs", "USD", "kr" -- not "1.2M" or "approx 12".
        if (!debit && !credit && (lead.length() > 3 || tail.length() > 3 || tail.length() == 1)) return null;

        if (minuses == 1 || parenthesised || debit) return Mark.DEBIT;
        return credit || pluses == 1 ? Mark.CREDIT : Mark.NONE;
    }

    private static String letters(String s) {
        return s.replaceAll("[^\\p{L}]", "").toUpperCase(Locale.ROOT);
    }

    /** {@code 1,234.56}, {@code 1.234,56}, {@code 1'234.50}, {@code 1,23,456}: digits and separators to a number. */
    private static BigDecimal size(String number) {
        String n = number.replace("'", "").replace("\u2019", "");
        while (n.endsWith(".") || n.endsWith(",")) n = n.substring(0, n.length() - 1);

        int dot = n.lastIndexOf('.');
        int comma = n.lastIndexOf(',');
        boolean oneDot = dot >= 0 && n.indexOf('.') == dot;
        boolean oneComma = comma >= 0 && n.indexOf(',') == comma;
        int decimals = n.length() - 1 - Math.max(dot, comma);

        int point;
        if (dot >= 0 && comma >= 0) {
            point = Math.max(dot, comma);
            if (!(point == dot ? oneDot : oneComma)) return null; // 1,234.56,78
        } else if (oneDot || (oneComma && (decimals < 3 || n.startsWith("0,")))) {
            point = Math.max(dot, comma);
        } else if ((dot < 0 && comma < 0) || THOUSANDS.matcher(n).matches()) {
            point = n.length();
        } else {
            return null; // 12.50.10, or 1,2345
        }

        String whole = n.substring(0, point).replace(",", "").replace(".", "");
        String fraction = point < n.length() ? n.substring(point + 1) : "";
        return new BigDecimal((whole.isEmpty() ? "0" : whole) + (fraction.isEmpty() ? "" : "." + fraction));
    }
}
