package com.spendinganalyzer.service;

import com.spendinganalyzer.controller.TransactionController;
import com.spendinganalyzer.dto.CategoryTotal;
import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Undoing a delete brings back the refund pairs, transfer pairs and split repayments it removed. */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class UndoDeleteKeepsLinksTest {

    @Autowired private TransactionController api;
    @Autowired private ChangeLogService changeLog;
    @Autowired private TransactionRepository transactions;
    @Autowired private AccountRepository accounts;
    @Autowired private RefundMatchingService refunds;
    @Autowired private TransferMatchingService transfers;
    @Autowired private OwedService owed;
    @Autowired private RefundPairRepository refundPairs;
    @Autowired private TransferPairRepository transferPairs;
    @Autowired private SplitRepaymentRepository repayments;
    @Autowired private StatsService stats;
    @Autowired private NamedParameterJdbcTemplate jdbc;

    private long add(String date, String description, double amount, String type, String category, long accountId) {
        transactions.insertBatch(List.of(new ParsedTransaction(date, description, amount, type, category)),
                "undo-links-test", accountId);
        return jdbc.queryForObject("SELECT MAX(id) FROM transactions", new MapSqlParameterSource(), Long.class);
    }

    private long add(String date, String description, double amount, String type, String category) {
        return add(date, description, amount, type, category, Account.DEFAULT_ID);
    }

    private long latestEntry() {
        return changeLog.recent(1).get(0).id();
    }

    private double shopping() {
        return stats.computeCategoryTotals(Account.DEFAULT_ID, DateRange.ALL).stream()
                .filter(c -> c.category().equals("Shopping")).mapToDouble(CategoryTotal::total).sum();
    }

    private double outstanding(long chargeId) {
        return owed.list(null).splits().stream().filter(s -> s.transaction().id() == chargeId)
                .mapToDouble(s -> s.outstanding()).findFirst().orElse(0);
    }

    @Test
    @DisplayName("deleting a refund drops its pair; undoing the delete brings the pair back, and the purchase is netted again")
    void refundPair() {
        long jacket = add("2026-03-01", "OUTDOOR STORE", 250, "debit", "Shopping");
        long back = add("2026-03-20", "OUTDOOR STORE", 250, "credit", "Income");
        refunds.confirm(List.of(new RefundMatchingService.PairRef(jacket, back)));
        assertThat(shopping()).isZero();

        api.delete(back);
        assertThat(refundPairs.findAll()).isEmpty();
        assertThat(shopping()).isEqualTo(250.0);

        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(refundPairs.findAll()).singleElement()
                .satisfies(p -> assertThat(p.refundId()).isEqualTo(back));
        assertThat(shopping()).isZero();
    }

    @Test
    @DisplayName("deleting a split charge drops its repayments; undoing it brings them back, and the credit leaves income again")
    void splitRepayments() {
        long dinner = add("2026-05-01", "TRATTORIA", 90, "debit", "Dining & Coffee");
        transactions.updateSplit(dinner, 30.0, "Sam owes the rest");
        long zelle = add("2026-05-04", "ZELLE FROM SAM", 40, "credit", "Income");
        owed.record(dinner, null, zelle, null);
        owed.record(dinner, 5.0, null, "2026-05-06");
        assertThat(outstanding(dinner)).isEqualTo(15.0);
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isZero();

        api.delete(dinner);
        assertThat(repayments.findAll()).isEmpty();
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isEqualTo(40.0);

        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(repayments.findForTransactions(List.of(dinner))).hasSize(2);
        assertThat(outstanding(dinner)).isEqualTo(15.0);
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isZero();
    }

    @Test
    @DisplayName("a transfer pair comes back with the half that was deleted, and a bulk delete of both halves undoes as one")
    void transferPairs() {
        long savings = accounts.create("Savings", "savings", "USD").id();
        long out = add("2026-05-03", "TO SAVINGS", 300, "debit", "Other");
        long in = add("2026-05-03", "FROM CHECKING", 300, "credit", "Income", savings);
        assertThat(transfers.confirm(List.of(new TransferMatchingService.PairRef(out, in))).confirmed()).isEqualTo(1);

        api.delete(in);
        assertThat(transferPairs.findAll()).isEmpty();
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(transferPairs.confirmedTransactionIds()).containsExactlyInAnyOrder(out, in);

        api.bulkDelete(Map.of("ids", List.of(out, in)));
        assertThat(transferPairs.findAll()).isEmpty();
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(transferPairs.confirmedTransactionIds()).containsExactlyInAnyOrder(out, in);
    }

    @Test
    @DisplayName("a link isn't brought back while its other side is gone, or once its credit has been claimed by something else")
    void skipsWhatNoLongerFits() {
        long jacket = add("2026-03-01", "OUTDOOR STORE", 250, "debit", "Shopping");
        long back = add("2026-03-20", "OUTDOOR STORE", 250, "credit", "Income");
        refunds.confirm(List.of(new RefundMatchingService.PairRef(jacket, back)));
        api.delete(jacket);
        long purchaseDeleted = latestEntry();
        api.delete(back);
        changeLog.undo(purchaseDeleted).orElseThrow();
        assertThat(transactions.findById(jacket)).isPresent();
        assertThat(refundPairs.findAll()).isEmpty();                       // the refund is still deleted

        long dinner = add("2026-05-01", "TRATTORIA", 90, "debit", "Dining & Coffee");
        transactions.updateSplit(dinner, 30.0, "Sam owes the rest");
        long lunch = add("2026-05-02", "DELI", 80, "debit", "Dining & Coffee");
        transactions.updateSplit(lunch, 20.0, "Sam owes the rest");
        long zelle = add("2026-05-04", "ZELLE FROM SAM", 60, "credit", "Income");
        owed.record(dinner, null, zelle, null);
        api.delete(dinner);
        owed.record(lunch, null, zelle, null);                             // the same Zelle, now for lunch
        changeLog.undo(latestEntry()).orElseThrow();

        assertThat(transactions.findById(dinner)).isPresent();
        assertThat(repayments.findForTransactions(List.of(dinner))).isEmpty();
        assertThat(repayments.findForTransactions(List.of(lunch))).hasSize(1);
    }

    @Test
    @DisplayName("a delete recorded before links were kept still undoes, bringing back just the rows")
    void olderEntries() {
        long jacket = add("2026-03-01", "OUTDOOR STORE", 250, "debit", "Shopping");
        var before = transactions.findById(jacket).orElseThrow();
        api.delete(jacket);
        String oldShape = jdbc.queryForObject("SELECT payload FROM change_log WHERE id = :id",
                new MapSqlParameterSource("id", latestEntry()), String.class)
                .replaceAll(",\\\"links\\\":\\{.*\\}\\}$", "}");
        assertThat(oldShape).doesNotContain("\"links\"");
        jdbc.update("UPDATE change_log SET payload = :p WHERE id = :id",
                new MapSqlParameterSource("p", oldShape).addValue("id", latestEntry()));

        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(transactions.findById(jacket)).contains(before);
    }

    @Test
    @DisplayName("a refund or transfer isn't brought back once its credit has become a split repayment instead")
    void creditRepaidSinceStaysARepayment() {
        long dinner = add("2026-05-01", "TRATTORIA", 400, "debit", "Dining & Coffee");
        transactions.updateSplit(dinner, 50.0, "Sam owes the rest");          // 350 owed

        long jacket = add("2026-05-02", "OUTDOOR STORE", 250, "debit", "Shopping");
        long back = add("2026-05-20", "OUTDOOR STORE", 250, "credit", "Income");
        refunds.confirm(List.of(new RefundMatchingService.PairRef(jacket, back)));
        api.delete(jacket);
        owed.record(dinner, null, back, null);                                // the credit is now Sam's repayment
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(transactions.findById(jacket)).isPresent();
        assertThat(refundPairs.findAll()).isEmpty();

        long savings = accounts.create("Savings", "savings", "USD").id();
        long out = add("2026-05-03", "TO CHECKING", 100, "debit", "Other", savings);
        long in = add("2026-05-03", "FROM SAVINGS", 100, "credit", "Income");
        transfers.confirm(List.of(new TransferMatchingService.PairRef(out, in)));
        api.delete(out);
        owed.record(dinner, null, in, null);
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(transactions.findById(out)).isPresent();
        assertThat(transferPairs.findAll()).isEmpty();
    }

    @Test
    @DisplayName("a repayment isn't brought back if the charge has been paid back since -- it would repay more than was owed")
    void repaymentDoesNotOverpay() {
        long dinner = add("2026-05-01", "TRATTORIA", 90, "debit", "Dining & Coffee");
        transactions.updateSplit(dinner, 30.0, "Sam owes the rest");        // 60 owed
        long zelle = add("2026-05-04", "ZELLE FROM SAM", 40, "credit", "Income");
        owed.record(dinner, null, zelle, null);
        api.delete(zelle);
        owed.record(dinner, null, null, null);                              // the 60 marked paid back by hand

        changeLog.undo(latestEntry()).orElseThrow();

        assertThat(transactions.findById(zelle)).isPresent();
        assertThat(repayments.findForTransactions(List.of(dinner))).extracting("amount").containsExactly(60.0);
        assertThat(stats.computeIncomeTotal(Account.DEFAULT_ID, DateRange.ALL)).isEqualTo(40.0);
    }

    @Test
    @DisplayName("a refund isn't brought back if it would refund more than the purchase, or the purchase has been split since")
    void refundStillFits() {
        long jacket = add("2026-03-01", "OUTDOOR STORE", 250, "debit", "Shopping");
        long back = add("2026-03-20", "OUTDOOR STORE", 250, "credit", "Income");
        long other = add("2026-03-21", "OUTDOOR STORE", 250, "credit", "Income");
        refunds.confirm(List.of(new RefundMatchingService.PairRef(jacket, back)));
        api.delete(back);
        refunds.confirm(List.of(new RefundMatchingService.PairRef(jacket, other)));   // refunded in full again
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(refundPairs.findAll()).extracting("refundId").containsExactly(other);

        long dinner = add("2026-04-01", "TRATTORIA", 100, "debit", "Dining & Coffee");
        long part = add("2026-04-05", "TRATTORIA REFUND", 40, "credit", "Income");
        refunds.confirm(List.of(new RefundMatchingService.PairRef(dinner, part)));
        api.delete(part);
        transactions.updateSplit(dinner, 50.0, "Sam owes half");               // allowed: no refund paired now
        changeLog.undo(latestEntry()).orElseThrow();
        assertThat(refundPairs.findAll()).extracting("refundId").containsExactly(other);
    }
}
