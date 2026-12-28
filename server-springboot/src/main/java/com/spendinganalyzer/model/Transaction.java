package com.spendinganalyzer.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * @param splitShare what you're responsible for, out of {@code amount} -- null means the
 *                    transaction isn't split, so the full amount is your share.
 * @param splitNote   who the rest belongs to; null whenever {@code splitShare} is.
 * @param externalId  the bank's own ID for the transaction (an OFX FITID), when the file it came
 *                    from had one -- what lets a re-import recognise it exactly. Null otherwise.
 * @param note        a free-text note of your own; null for none. Null too in a backup from before
 *                    notes existed, which restores as no note.
 */
public record Transaction(
        long id,
        String date,
        String description,
        double amount,
        String type,
        String category,
        @JsonProperty("category_source") String categorySource,
        @JsonProperty("upload_batch_id") String uploadBatchId,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("account_id") long accountId,
        @JsonProperty("account_name") String accountName,
        @JsonProperty("account_currency") String accountCurrency,
        @JsonProperty("split_share") Double splitShare,
        @JsonProperty("split_note") String splitNote,
        @JsonProperty("external_id") String externalId,
        String note
) {
    public Transaction withCategory(String newCategory, String newSource) {
        return new Transaction(id, date, description, amount, type, newCategory, newSource, uploadBatchId, createdAt,
                accountId, accountName, accountCurrency, splitShare, splitNote, externalId, note);
    }

    public Transaction withAccount(Account account) {
        return new Transaction(id, date, description, amount, type, category, categorySource, uploadBatchId, createdAt,
                account.id(), account.name(), account.currency(), splitShare, splitNote, externalId, note);
    }
}
