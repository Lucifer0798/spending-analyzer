package com.spendinganalyzer.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** Reading a statement's dates: every common way of writing one, and never a date that doesn't exist. */
class StatementDatesTest {

    /** A date in a file that says nothing about its order, for an account in dollars. */
    private static String read(String date) {
        return read(date, "USD");
    }

    private static String read(String date, String currency) {
        return StatementDates.forFile(List.of(date), currency).parse(date);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "2026-12-25            | 2026-12-25",
            "2026/12/5             | 2026-12-05",
            "2026.12.25            | 2026-12-25",
            "2026-12-25T10:15:00Z  | 2026-12-25",
            "20261225              | 2026-12-25",
            "12/25/2026            | 2026-12-25",
            "1/2/26                | 2026-01-02",
            "12-25-2026            | 2026-12-25",
            "12/25/2026 10:15      | 2026-12-25",
            "25.12.2026            | 2026-12-25",
            "3.4.26                | 2026-04-03",
            "25 Dec 2026           | 2026-12-25",
            "25-Dec-26             | 2026-12-25",
            "25/DEC/2026           | 2026-12-25",
            "5 Sep 2026            | 2026-09-05",
            "5 Sept 2026           | 2026-09-05",
            "Dec 25, 2026          | 2026-12-25",
            "December 25 2026      | 2026-12-25",
            "May 4, 2026           | 2026-05-04",
            "1/5/99                | 1999-01-05",
    })
    @DisplayName("reads the ways statements write a date")
    void readsCommonForms(String written, String date) {
        assertThat(read(written)).isEqualTo(date);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"2026-13-45", "2026-02-30", "02/30/2026", "13/13/2026", "20261340", "31 Feb 2026",
            "25 Dez 2026", "not a date", "12/25", "46381", "", "Total 12/25/2026"})
    @DisplayName("never returns a date that doesn't exist")
    void refusesImpossibleDates(String written) {
        assertThat(read(written)).isNull();
    }

    @Test
    @DisplayName("one date that can only be day first settles the order of every other in the file")
    void dayFirstFile() {
        var dates = StatementDates.forFile(List.of("03/12/2026", "25/12/2026", "04-12-2026"), "USD");

        assertThat(dates.parse("03/12/2026")).isEqualTo("2026-12-03");
        assertThat(dates.parse("25/12/2026")).isEqualTo("2026-12-25");
        assertThat(dates.parse("04-12-2026")).isEqualTo("2026-12-04");
    }

    @Test
    @DisplayName("month first is settled the same way, even for dates written with dots")
    void monthFirstFile() {
        var dates = StatementDates.forFile(List.of("03.12.2026", "12.25.2026"), "EUR");

        assertThat(dates.parse("03.12.2026")).isEqualTo("2026-03-12");
        assertThat(dates.parse("12.25.2026")).isEqualTo("2026-12-25");
    }

    @Test
    @DisplayName("a file that doesn't show its order goes by the account's currency, as does one that says both")
    void undecidedFileGoesByCurrency() {
        for (String monthFirst : List.of("USD", "CAD", "PHP")) {
            assertThat(read("03/12/2026", monthFirst)).as(monthFirst).isEqualTo("2026-03-12");
        }
        for (String dayFirst : List.of("INR", "EUR", "GBP", "AUD")) {
            assertThat(read("03/12/2026", dayFirst)).as(dayFirst).isEqualTo("2026-12-03");
        }
        // Dots are day first whatever the currency; a year in front leaves nothing to decide.
        assertThat(read("03.12.2026", "USD")).isEqualTo("2026-12-03");
        assertThat(read("2026/03/12", "INR")).isEqualTo("2026-03-12");

        var contradictory = StatementDates.forFile(List.of("25/12/2026", "12/25/2026", "03/12/2026"), "USD");
        assertThat(contradictory.parse("03/12/2026")).isEqualTo("2026-03-12");
        assertThat(contradictory.parse("12/25/2026")).isEqualTo("2026-12-25");
        assertThat(contradictory.parse("25/12/2026")).isNull();
    }

    @Test
    @DisplayName("month names read the same whatever language the machine is set to")
    void ignoresTheMachinesLanguage() {
        Locale before = Locale.getDefault();
        try {
            for (Locale locale : List.of(Locale.GERMANY, Locale.of("tr", "TR"), Locale.of("en", "IN"))) {
                Locale.setDefault(locale);
                assertThat(read("5 Sep 2026")).as(locale.toString()).isEqualTo("2026-09-05");
                assertThat(read("DECEMBER 25, 2026")).as(locale.toString()).isEqualTo("2026-12-25");
                assertThat(read("9 APRIL 2026")).as(locale.toString()).isEqualTo("2026-04-09");
            }
        } finally {
            Locale.setDefault(before);
        }
    }
}
