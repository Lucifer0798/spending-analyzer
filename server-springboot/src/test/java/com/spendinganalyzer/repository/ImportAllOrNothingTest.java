package com.spendinganalyzer.repository;

import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.model.ParsedTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Not {@code @Transactional}, unlike most tests here: inside a test's own transaction, a batch that
 * commits row by row looks the same as one that doesn't.
 */
@SpringBootTest
@ActiveProfiles("test")
class ImportAllOrNothingTest {

    @Autowired
    private TransactionRepository transactions;

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM transactions WHERE upload_batch_id = 'all-or-nothing'");
    }

    @Test
    @DisplayName("an import that fails partway leaves none of its rows behind")
    void failedImportLeavesNothing() {
        var rows = List.of(
                new ParsedTransaction("2026-05-01", "GOOD ROW", 4.50, "debit", null),
                new ParsedTransaction("2026-05-02", "NEITHER WAY", 5.50, "sideways", null));

        assertThatThrownBy(() -> transactions.insertBatch(rows, "all-or-nothing", Account.DEFAULT_ID));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE upload_batch_id = 'all-or-nothing'",
                Integer.class)).isZero();
    }
}
