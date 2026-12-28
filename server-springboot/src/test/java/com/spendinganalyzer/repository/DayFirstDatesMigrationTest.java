package com.spendinganalyzer.repository;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** V35: puts right the dates of statements that used to be read month first, and only those. */
class DayFirstDatesMigrationTest {

    @TempDir
    private Path folder;

    @Test
    @DisplayName("turns around an import that only makes sense day first; in any other, only a date that can't exist")
    void repairsOnlyWhatItCanTell() {
        String url = "jdbc:sqlite:" + folder.resolve("old.sqlite");
        migrate(url, "34");
        JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(url));
        add(db, "day first", "2026-25-12", "2026-03-12", "2026-12-12", "2027-31-01");
        add(db, "month first", "2026-12-25", "2026-12-03");
        add(db, "could be either", "2026-03-12", "2026-04-12");
        add(db, "partly corrected by hand", "2026-25-12", "2026-12-28", "2026-03-12");
        add(db, "nonsense", "2026-45-12", "2026-03-12");

        migrate(url, "35");

        assertThat(dates(db, "day first")).containsExactly("2026-12-25", "2026-12-03", "2026-12-12", "2027-01-31");
        assertThat(dates(db, "month first")).containsExactly("2026-12-25", "2026-12-03");
        assertThat(dates(db, "could be either")).containsExactly("2026-03-12", "2026-04-12");
        assertThat(dates(db, "partly corrected by hand")).containsExactly("2026-12-25", "2026-12-28", "2026-03-12");
        assertThat(dates(db, "nonsense")).containsExactly("2026-45-12", "2026-03-12");
    }

    private static void migrate(String url, String version) {
        Flyway.configure().dataSource(url, null, null).target(version).load().migrate();
    }

    private static void add(JdbcTemplate db, String batch, String... dates) {
        for (String date : dates) {
            db.update("INSERT INTO transactions (date, description, amount, type, upload_batch_id) VALUES (?, 'SHOP', 10, 'debit', ?)", date, batch);
        }
    }

    private static List<String> dates(JdbcTemplate db, String batch) {
        return db.queryForList("SELECT date FROM transactions WHERE upload_batch_id = ? ORDER BY id", String.class, batch);
    }
}
