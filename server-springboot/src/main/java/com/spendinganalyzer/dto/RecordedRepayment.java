package com.spendinganalyzer.dto;

import com.spendinganalyzer.model.Transaction;

import java.util.List;

/**
 * One payment recorded as money paid back, for the list it can be undone from. A credit that covered
 * several splits is one of these with several parts -- it was one payment, and undoing only some of
 * it would leave the credit part used, unable to be recorded again.
 *
 * @param ids      the {@code split_repayments} rows it's made of -- send them all to undo it
 * @param repaidOn when it was paid
 * @param amount   the parts added up
 * @param credit   the transaction it arrived as; null when recorded by hand
 */
public record RecordedRepayment(List<Long> ids, String repaidOn, double amount, Transaction credit, List<Part> parts) {

    /** What went toward one charge. A charge no longer split keeps its part, which then counts for nothing. */
    public record Part(double amount, Transaction charge) {}
}
