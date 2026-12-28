package com.spendinganalyzer.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Reading a statement's amounts: the size, the sign, and refusing to guess at anything else. */
class StatementAmountsTest {

    /** Spaces and signs that look like ordinary ones; built from code points so the source shows them. */
    private static final char NO_BREAK_SPACE = (char) 0x00A0;
    private static final char NARROW_NO_BREAK_SPACE = (char) 0x202F;
    private static final char MINUS_SIGN = (char) 0x2212;

    private static Double read(String amount) {
        var value = StatementAmounts.ALONE.parse(amount);
        return value == null ? null : value.doubleValue();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "12.50          | 12.5",
            "-12.50         | -12.5",
            "- 12.50        | -12.5",
            "+12.50         | 12.5",
            "(12.50)        | -12.5",
            "12.50-         | -12.5",
            ".50            | 0.5",
            "12.            | 12",
            "1.5E+05        | 150000",
            // Currencies, before or after.
            "$12.50         | 12.5",
            "-$12.50        | -12.5",
            "$-12.50        | -12.5",
            "($12.50)       | -12.5",
            "£12.50         | 12.5",
            "£(12.50)       | -12.5",
            "12,50 €        | 12.5",
            "₹1,23,456.78   | 123456.78",
            "Rs. 500        | 500",
            "Rs.50          | 50",
            "USD 12.50      | 12.5",
            "-12.50 kr      | -12.5",
            "C$12.50        | 12.5",
            // Which way it went, in words.
            "12.50 DR       | -12.5",
            "12.50 Dr.      | -12.5",
            "12.50D         | -12.5",
            "12.50 CR       | 12.5",
            "DR 12.50       | -12.5",
            // Thousands and decimals.
            "1,234.56       | 1234.56",
            "1.234,56       | 1234.56",
            "1 234,56       | 1234.56",
            "'1''234.50'    | 1234.5",
            "1,234,567      | 1234567",
            "1.234.567      | 1234567",
            "1.234.567,89   | 1234567.89",
            "1,234          | 1234",
            "12,50          | 12.5",
            "12,5           | 12.5",
            "0,125          | 0.125",
            "1.234          | 1.234",
    })
    @DisplayName("reads the ways statements write an amount")
    void readsCommonForms(String written, double amount) {
        assertThat(read(written)).isEqualTo(amount);
    }

    @Test
    @DisplayName("reads no-break spaces between thousands, and a real minus sign")
    void readsUnusualCharacters() {
        assertThat(read("1" + NO_BREAK_SPACE + "234,56")).isEqualTo(1234.56);
        assertThat(read("1" + NARROW_NO_BREAK_SPACE + "234,56" + NO_BREAK_SPACE + "€")).isEqualTo(1234.56);
        assertThat(read(MINUS_SIGN + "12.50")).isEqualTo(-12.5);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"", " ", "-", "$", "NaN", "Infinity", "-Infinity", "0x1p3", "1.2M", "12.50 pending", "about 12",
            "12.50.10", "1,234.56,78", "1,2345", "--12.50", "+-12.50", "(12.50", "12.50)", "((12.50))", "12/50", "12.50 - 3"})
    @DisplayName("refuses what isn't plainly an amount")
    void refusesAnythingElse(String written) {
        assertThat(read(written)).isNull();
    }

    @Test
    @DisplayName("where only money coming in is marked, bare amounts are money out")
    void creditsMarkedOnly() {
        var amounts = StatementAmounts.forFile(List.of("120.00", "500.00 Cr", "35.50", "", "n/a"));

        assertThat(amounts.parse("120.00")).isEqualByComparingTo("-120.00");
        assertThat(amounts.parse("500.00 Cr")).isEqualByComparingTo("500.00");
    }

    @Test
    @DisplayName("a file that also marks money out, or marks nothing, leaves bare amounts as money in")
    void bareAmountsAreMoneyInOtherwise() {
        assertThat(StatementAmounts.forFile(List.of("120.00", "500.00 CR", "-35.50")).parse("120.00"))
                .isEqualByComparingTo("120.00");
        assertThat(StatementAmounts.forFile(List.of("120.00", "500.00 CR", "35.50 DR")).parse("120.00"))
                .isEqualByComparingTo("120.00");
        assertThat(StatementAmounts.forFile(List.of("120.00", "-35.50")).parse("120.00"))
                .isEqualByComparingTo("120.00");
    }
}
