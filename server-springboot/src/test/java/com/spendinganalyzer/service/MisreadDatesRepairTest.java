package com.spendinganalyzer.service;

import com.spendinganalyzer.controller.TransactionController;
import com.spendinganalyzer.dto.BackupData;
import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.model.ParsedTransaction;
import com.spendinganalyzer.model.SplitRepayment;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V35's repair of misread dates where rows have been edited, deleted, linked and backed up since they
 * were imported. What it does to an import on its own is in DayFirstDatesMigrationTest.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class MisreadDatesRepairTest {

    @Autowired private TransactionController api;
    @Autowired private TransactionRepository transactions;
    @Autowired private ChangeLogService changeLog;
    @Autowired private OwedService owed;
    @Autowired private SplitRepaymentRepository repayments;
    @Autowired private BackupService backup;
    @Autowired private JdbcTemplate jdbc;

    /** A row of one import, with its date as the old reader stored it: unchecked, and month first. */
    private long imported(String date, double amount, String type) {
        transactions.insertBatch(List.of(new ParsedTransaction(date, "SHOP " + date, amount, type, null)), "misread", Account.DEFAULT_ID);
        return jdbc.queryForObject("SELECT MAX(id) FROM transactions", Long.class);
    }

    private long imported(String date) {
        return imported(date, 30, "debit");
    }

    private String date(long id) {
        return transactions.findById(id).orElseThrow().date();
    }

    private long latestEntry() {
        return changeLog.recent(1).get(0).id();
    }

    @Test
    @DisplayName("undoing a delete from before the repair brings the rows back with the right dates")
    void undoneDelete() {
        imported("2026-25-12");
        long impossible = imported("2026-28-12");
        long couldBeEither = imported("2026-03-12");
        api.bulkDelete(Map.of("ids", List.of(impossible, couldBeEither)));

        transactions.repairMisreadDates();
        changeLog.undo(latestEntry()).orElseThrow();

        assertThat(date(impossible)).isEqualTo("2026-12-28");
        assertThat(date(couldBeEither)).isEqualTo("2026-12-03");
    }

    @Test
    @DisplayName("an edit from before the repair can still be undone, and the date stays right")
    void undoneEdit() {
        long id = imported("2026-25-12");
        api.update(id, Map.of("category", "Groceries"));

        transactions.repairMisreadDates();
        ChangeLogService.UndoResult result = changeLog.undo(latestEntry()).orElseThrow();

        assertThat(result.restored()).isEqualTo(1);
        assertThat(transactions.findById(id).orElseThrow().category()).isNull();
        assertThat(date(id)).isEqualTo("2026-12-25");
    }

    @Test
    @DisplayName("a date corrected by hand stays as it is, and the rest of its import is still put right")
    void correctedByHand() {
        long corrected = imported("2026-25-12");
        long correctedToo = imported("2026-04-12");
        long impossible = imported("2026-28-12");
        long couldBeEither = imported("2026-03-12");
        api.update(corrected, Map.of("date", "2026-12-25"));
        api.update(correctedToo, Map.of("date", "2026-12-04"));

        transactions.repairMisreadDates();

        assertThat(date(corrected)).isEqualTo("2026-12-25");
        assertThat(date(correctedToo)).isEqualTo("2026-12-04");
        assertThat(date(impossible)).isEqualTo("2026-12-28");
        assertThat(date(couldBeEither)).isEqualTo("2026-12-03");
    }

    @Test
    @DisplayName("a correction taken back again doesn't count as one")
    void correctionUndone() {
        long couldBeEither = imported("2026-04-12");
        imported("2026-28-12");
        api.update(couldBeEither, Map.of("date", "2026-12-24"));
        changeLog.undo(latestEntry()).orElseThrow();

        transactions.repairMisreadDates();

        assertThat(date(couldBeEither)).isEqualTo("2026-12-04");
    }

    @Test
    @DisplayName("undoing a correction doesn't bring an impossible date back")
    void undoneCorrection() {
        long id = imported("2026-25-12");
        api.update(id, Map.of("date", "2026-12-24"));

        transactions.repairMisreadDates();
        changeLog.undo(latestEntry()).orElseThrow();

        assertThat(date(id)).isEqualTo("2026-12-25");
    }

    @Test
    @DisplayName("rows deleted for looking broken still show how the rest of their import was read")
    void deletedRowsAreEvidence() {
        long broken = imported("2026-25-12");
        long left = imported("2026-03-12");
        api.delete(broken);

        transactions.repairMisreadDates();

        assertThat(date(left)).isEqualTo("2026-12-03");
    }

    @Test
    @DisplayName("money paid back takes the right date of the credit it came as")
    void repayment() {
        long dinner = imported("2026-25-12");
        long credit = imported("2026-28-12", 10, "credit");
        transactions.updateSplit(dinner, 10.0, "Sam owes the rest");
        owed.record(dinner, null, credit, null);
        long byHand = owed.record(dinner, null, null, "2026-12-30");

        transactions.repairMisreadDates();

        assertThat(repayments.findAll()).filteredOn(r -> r.id() != byHand)
                .extracting(SplitRepayment::repaidOn).containsExactly("2026-12-28");
        assertThat(repayments.findAll()).filteredOn(r -> r.id() == byHand)
                .extracting(SplitRepayment::repaidOn).containsExactly("2026-12-30");
    }

    @Test
    @DisplayName("a backup from before the repair is put right as it's restored")
    void restoredBackup() {
        long impossible = imported("2026-25-12");
        long couldBeEither = imported("2026-03-12");
        BackupData old = backup.export();

        backup.restore(old);

        assertThat(date(impossible)).isEqualTo("2026-12-25");
        assertThat(date(couldBeEither)).isEqualTo("2026-12-03");
    }

    @Test
    @DisplayName("run again, it changes nothing")
    void runTwice() {
        long impossible = imported("2026-25-12");
        long couldBeEither = imported("2026-03-12");
        api.update(couldBeEither, Map.of("category", "Groceries"));

        transactions.repairMisreadDates();
        transactions.repairMisreadDates();

        assertThat(date(impossible)).isEqualTo("2026-12-25");
        assertThat(date(couldBeEither)).isEqualTo("2026-12-03");
    }
}
