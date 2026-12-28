package com.spendinganalyzer.service;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the dates in one CSV or Excel statement, as {@code YYYY-MM-DD}.
 *
 * <p>{@code 03/04/2026} is March 4 in the US and 3 April almost everywhere else, and one row can't
 * say which. The file usually can: a statement keeps to one order, so a single {@code 25/12/2026} in it
 * settles every other row. {@link #forFile} looks for one. A file without one -- a statement for the
 * first twelve days of a month -- goes by the currency of the account it's for; with dots
 * ({@code 3.4.2026}), which only day-first countries write, it's day first whatever the currency.
 *
 * <p>A date that doesn't exist (month 25, February 30) is never returned. One stored that way has no
 * month as far as SQLite is concerned, and breaks everything that works in months.
 */
final class StatementDates {

    /** A time after the date, as in {@code 25/12/2026 10:15}: allowed, and ignored. */
    private static final String TIME = "(?:[ T,]+\\d{1,2}:\\d{2}.*)?$";

    private static final Pattern YEAR_FIRST = Pattern.compile("^(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})(?!\\d).*$");
    private static final Pattern COMPACT = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})$");
    private static final Pattern NUMERIC = Pattern.compile("^(\\d{1,2})([-/.])(\\d{1,2})[-/.](\\d{4}|\\d{2})" + TIME);
    /** 25 Dec 2026, 25-Dec-26, 25 DECEMBER 2026. */
    private static final Pattern DAY_THEN_NAME =
            Pattern.compile("^(\\d{1,2})[-/ ]?([A-Za-z]{3,9})[.,]?[-/ ]?(\\d{4}|\\d{2})" + TIME);
    /** Dec 25, 2026; December 25 2026; Dec-25-2026. */
    private static final Pattern NAME_THEN_DAY =
            Pattern.compile("^([A-Za-z]{3,9})[.]?[-/ ]?(\\d{1,2})(?:, ?|[-/ ])(\\d{4}|\\d{2})" + TIME);

    /**
     * Matched by name rather than with a DateTimeFormatter, which goes by the machine's own language and
     * is particular about case: September is "Sept" to Java in British and Indian English, so
     * "5 Sep 2026" was skipped there, and "25 DEC 2026" everywhere.
     */
    private static final List<String> MONTHS = List.of("january", "february", "march", "april", "may", "june",
            "july", "august", "september", "october", "november", "december");

    /** The money of the few countries that write March 4 as 3/4. Everywhere else that's 3 April. */
    private static final Set<String> MONTH_FIRST_CURRENCIES = Set.of("USD", "CAD", "PHP");

    /** Null when the file doesn't show it (or contradicts itself). */
    private final Boolean dayFirst;
    /** What it is then. */
    private final boolean dayFirstByDefault;

    private StatementDates(Boolean dayFirst, boolean dayFirstByDefault) {
        this.dayFirst = dayFirst;
        this.dayFirstByDefault = dayFirstByDefault;
    }

    /** Works out the order from every date in the file, or failing that from the account's currency. */
    static StatementDates forFile(Collection<String> dates, String currency) {
        boolean anyDayFirst = false;
        boolean anyMonthFirst = false;
        for (String raw : dates) {
            Matcher m = NUMERIC.matcher(raw.trim());
            if (!m.matches()) continue;
            int first = Integer.parseInt(m.group(1));
            int second = Integer.parseInt(m.group(3));
            if (first > 12 && second <= 12) anyDayFirst = true;
            if (second > 12 && first <= 12) anyMonthFirst = true;
        }
        return new StatementDates(anyDayFirst == anyMonthFirst ? null : anyDayFirst,
                !MONTH_FIRST_CURRENCIES.contains(currency));
    }

    /** The date as {@code YYYY-MM-DD}, or null when there isn't a real one to read. */
    String parse(String raw) {
        String s = raw.trim();

        Matcher m = YEAR_FIRST.matcher(s);
        if (m.matches()) return date(m.group(1), m.group(2), m.group(3));

        m = COMPACT.matcher(s);
        if (m.matches()) return date(m.group(1), m.group(2), m.group(3));

        m = NUMERIC.matcher(s);
        if (m.matches()) {
            boolean dayComesFirst = dayFirst != null ? dayFirst : dayFirstByDefault || m.group(2).equals(".");
            return dayComesFirst
                    ? date(m.group(4), m.group(3), m.group(1))
                    : date(m.group(4), m.group(1), m.group(3));
        }

        m = DAY_THEN_NAME.matcher(s);
        if (m.matches()) return date(m.group(3), month(m.group(2)), m.group(1));

        m = NAME_THEN_DAY.matcher(s);
        if (m.matches()) return date(m.group(3), month(m.group(1)), m.group(2));

        return null;
    }

    /** The number of a month written out or cut short ("Dec", "Sept"); "0" for any other word. */
    private static String month(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        for (int i = 0; i < MONTHS.size(); i++) {
            if (MONTHS.get(i).startsWith(w)) return String.valueOf(i + 1);
        }
        return "0";
    }

    private static String date(String year, String month, String day) {
        int y = Integer.parseInt(year);
        // Two digits: this century, unless that's decades ahead of any statement.
        if (year.length() == 2) y += y < 70 ? 2000 : 1900;
        try {
            return LocalDate.of(y, Integer.parseInt(month), Integer.parseInt(day)).toString();
        } catch (DateTimeException e) {
            return null;
        }
    }
}
