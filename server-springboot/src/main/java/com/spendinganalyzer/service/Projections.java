package com.spendinganalyzer.service;

import java.time.LocalDate;

/** Turns "this many days to go at this rate" into a date -- or into none, when it wouldn't mean anything. */
final class Projections {

    /** A century: past this a pace isn't getting there, whatever the arithmetic says. */
    private static final double FARTHEST_DAYS = 100 * 365.25;

    private Projections() {}

    /**
     * The date {@code days} after {@code today}, or null when that's over a century off. A dollar
     * saved toward ten thousand gave the year 35000, which nothing here can read back as a date.
     */
    static String dateAfter(LocalDate today, double days) {
        if (!(days >= 0 && days <= FARTHEST_DAYS)) return null;
        return today.plusDays(Math.round(days)).toString();
    }
}
