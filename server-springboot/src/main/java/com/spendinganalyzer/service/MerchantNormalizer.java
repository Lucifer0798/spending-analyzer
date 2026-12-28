package com.spendinganalyzer.service;

import java.util.Locale;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/**
 * Reduces a raw statement description to a stable merchant label.
 *
 * <p>Shared by recurring detection and merchant memory on purpose. Both answer the same
 * underlying question — "are these the same merchant?" — and if they normalised
 * differently, a merchant could be one series to one feature and several to the other.
 *
 * <p>Store numbers, terminal ids, and order references vary per visit
 * ("WHOLE FOODS MARKET #123", "AMAZON.COM*AB123") and are stripped, so every visit to a
 * merchant collapses onto one label.
 */
public final class MerchantNormalizer {

    private static final Pattern STORE_SUFFIX = Pattern.compile("[*#]\\s*[A-Z0-9-]+\\s*$");
    private static final Pattern LONG_DIGIT_RUN = Pattern.compile("\\b\\d{4,}\\b");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s{2,}");

    private MerchantNormalizer() {}

    public static String normalize(String description) {
        String s = description.toUpperCase(Locale.ROOT).trim();
        s = STORE_SUFFIX.matcher(s).replaceAll("");
        s = LONG_DIGIT_RUN.matcher(s).replaceAll("");
        s = withoutTrailingNumber(s);
        s = withoutTrailingMarks(s);
        s = MULTI_SPACE.matcher(s).replaceAll(" ").trim();
        // Never reduce a description to nothing: a purely numeric merchant would otherwise
        // normalise to an empty key and collide with every other such merchant.
        return s.isEmpty() ? description.trim().toUpperCase(Locale.ROOT) : s;
    }

    /*
     * The next two scan back from the end instead of using a regex. "\s+\d{3,}\s*$" retries a long run
     * of spaces from each of its characters, so one description with 40,000 of them took seconds.
     */

    /** Drops a last word of three or more digits, with the space before it: "STARBUCKS STORE 452". */
    private static String withoutTrailingNumber(String s) {
        int end = skipBack(s, s.length(), MerchantNormalizer::isSpace);
        int digits = skipBack(s, end, c -> c >= '0' && c <= '9');
        int name = skipBack(s, digits, MerchantNormalizer::isSpace);
        return end - digits >= 3 && name < digits ? s.substring(0, name) : s;
    }

    /** Drops a run of * and # left at the end: "CORNER SHOP ##". */
    private static String withoutTrailingMarks(String s) {
        int end = skipBack(s, s.length(), MerchantNormalizer::isSpace);
        int marks = skipBack(s, end, c -> c == '*' || c == '#');
        return marks < end ? s.substring(0, marks) : s;
    }

    /** Where the run of matching characters that ends at {@code end} begins. */
    private static int skipBack(String s, int end, IntPredicate matches) {
        int i = end;
        while (i > 0 && matches.test(s.charAt(i - 1))) i--;
        return i;
    }

    /** What \s matches in a regex. */
    private static boolean isSpace(int c) {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }
}
