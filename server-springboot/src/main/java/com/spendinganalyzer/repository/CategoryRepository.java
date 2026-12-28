package com.spendinganalyzer.repository;

import com.spendinganalyzer.model.Category;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public class CategoryRepository {

    /** A column that holds a category by name. */
    private record Reference(String table, String column) {}

    /**
     * All of them. Nothing in the schema ties these to the category, so a rename, a delete and an undo
     * each have to reach every one -- a table that starts naming categories belongs in this list.
     */
    private static final List<Reference> REFERENCES = List.of(
            new Reference("transactions", "category"),
            new Reference("merchant_categories", "category"),
            new Reference("budgets", "category"),
            new Reference("keyword_rules", "category"),
            new Reference("challenges", "category"),
            new Reference("filter_presets", "category"),
            new Reference("transfer_pairs", "debit_prev_category"),
            new Reference("transfer_pairs", "credit_prev_category"));

    private final NamedParameterJdbcTemplate jdbc;

    public CategoryRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<Category> ROW_MAPPER = (rs, rowNum) -> new Category(
            rs.getLong("id"),
            rs.getString("name"),
            rs.getInt("is_builtin") == 1,
            rs.getInt("is_income") == 1,
            rs.getInt("is_transfer") == 1,
            rs.getInt("sort_order"),
            rs.getString("group_name"),
            rs.getString("color")
    );

    public List<Category> findAll() {
        return jdbc.query("SELECT * FROM categories ORDER BY sort_order, name", ROW_MAPPER);
    }

    public List<String> findAllNames() {
        return jdbc.queryForList("SELECT name FROM categories ORDER BY sort_order, name", new MapSqlParameterSource(), String.class);
    }

    public Optional<Category> findById(long id) {
        return jdbc.query("SELECT * FROM categories WHERE id = :id",
                        new MapSqlParameterSource("id", id), ROW_MAPPER)
                .stream().findFirst();
    }

    public boolean exists(String name) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM categories WHERE name = :name",
                new MapSqlParameterSource("name", name), Integer.class);
        return n != null && n > 0;
    }

    public boolean nameExists(String name, Long excludingId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("name", name)
                .addValue("excludingId", excludingId == null ? -1L : excludingId);
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM categories WHERE name = :name COLLATE NOCASE AND id != :excludingId",
                params, Integer.class);
        return n != null && n > 0;
    }

    public Category create(String name, boolean isIncome, boolean isTransfer) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO categories (name, is_builtin, is_income, is_transfer, sort_order)
                VALUES (:name, 0, :isIncome, :isTransfer,
                        COALESCE((SELECT MAX(sort_order) FROM categories), 0) + 1)
                """,
                new MapSqlParameterSource()
                        .addValue("name", name)
                        .addValue("isIncome", isIncome ? 1 : 0)
                        .addValue("isTransfer", isTransfer ? 1 : 0), keys, new String[]{"id"});
        return findById(keys.getKey().longValue()).orElseThrow();
    }

    /**
     * Renames a category and cascades the new name everywhere it is stored ({@link #REFERENCES}), in
     * one transaction, or they'd fall out of sync: transactions would keep the old label, merchant
     * memory and keyword rules would re-apply a category that no longer exists on the next import,
     * and the budget would silently stop matching any spend.
     */
    @Transactional
    public void rename(long id, String oldName, String newName) {
        jdbc.update("UPDATE categories SET name = :newName WHERE id = :id",
                new MapSqlParameterSource().addValue("newName", newName).addValue("id", id));
        renameReferences(oldName, newName);
    }

    /** Points everything that names one category at another. */
    public void renameReferences(String oldName, String newName) {
        MapSqlParameterSource names = new MapSqlParameterSource().addValue("newName", newName).addValue("oldName", oldName);
        for (Reference r : REFERENCES) {
            jdbc.update("UPDATE " + r.table() + " SET " + r.column() + " = :newName WHERE " + r.column() + " = :oldName", names);
        }
    }

    /** Whether anything at all names this category. */
    public boolean inUse(String name) {
        return REFERENCES.stream().anyMatch(r -> Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM " + r.table() + " WHERE " + r.column() + " = :name)",
                new MapSqlParameterSource("name", name), Boolean.class)));
    }

    public boolean updateFlags(long id, Boolean isIncome, Boolean isTransfer) {
        List<String> sets = new java.util.ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource("id", id);
        if (isIncome != null) {
            sets.add("is_income = :isIncome");
            params.addValue("isIncome", isIncome ? 1 : 0);
        }
        if (isTransfer != null) {
            sets.add("is_transfer = :isTransfer");
            params.addValue("isTransfer", isTransfer ? 1 : 0);
        }
        if (sets.isEmpty()) return false;
        return jdbc.update("UPDATE categories SET " + String.join(", ", sets) + " WHERE id = :id", params) > 0;
    }

    /** {@code groupName} null (or blank, from the controller) clears the category's group. */
    public boolean updateGroup(long id, String groupName) {
        return jdbc.update("UPDATE categories SET group_name = :groupName WHERE id = :id",
                new MapSqlParameterSource().addValue("groupName", groupName).addValue("id", id)) > 0;
    }

    /** {@code color} null (or blank, from the controller) clears the category's color. */
    public boolean updateColor(long id, String color) {
        return jdbc.update("UPDATE categories SET color = :color WHERE id = :id",
                new MapSqlParameterSource().addValue("color", color).addValue("id", id)) > 0;
    }

    public int transactionCount(String categoryName) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE category = :name",
                new MapSqlParameterSource("name", categoryName), Integer.class);
        return n != null ? n : 0;
    }

    /**
     * Deletes a category and moves any transactions using it to {@code reassignTo}, so nothing
     * is left pointing at a category that no longer exists. Everything else that names it --
     * merchant memory, keyword rules, saved filters, the categories a transfer pairing would restore
     * on undo -- moves with them: left behind, it would re-apply the deleted category on the next
     * import (or on an undo), or filter by one with nothing in it.
     *
     * <p>The budget is dropped rather than moved: folding one category's target into another's
     * would quietly change a number the user set deliberately. A challenge goes the same way: one
     * about a category that's gone has nothing left to measure.
     */
    @Transactional
    public void deleteAndReassign(long id, String name, String reassignTo) {
        jdbc.update("DELETE FROM budgets WHERE category = :name", new MapSqlParameterSource("name", name));
        jdbc.update("DELETE FROM challenges WHERE category = :name", new MapSqlParameterSource("name", name));
        renameReferences(name, reassignTo);
        jdbc.update("DELETE FROM categories WHERE id = :id", new MapSqlParameterSource("id", id));
    }

    /**
     * Replaces every category with exactly what a backup holds, ids and sort order included —
     * a restore, not a merge. Covers the built-in categories too: if one was ever renamed or
     * re-flagged, the restore should bring that back rather than reseeding the untouched default.
     */
    public void restoreAll(List<Category> categoriesToRestore) {
        jdbc.getJdbcTemplate().execute("DELETE FROM categories");
        if (categoriesToRestore.isEmpty()) return;

        MapSqlParameterSource[] params = categoriesToRestore.stream()
                .map(c -> new MapSqlParameterSource()
                        .addValue("id", c.id())
                        .addValue("name", c.name())
                        .addValue("isBuiltin", c.isBuiltin() ? 1 : 0)
                        .addValue("isIncome", c.isIncome() ? 1 : 0)
                        .addValue("isTransfer", c.isTransfer() ? 1 : 0)
                        .addValue("sortOrder", c.sortOrder())
                        .addValue("groupName", c.groupName())
                        .addValue("color", c.color()))
                .toArray(MapSqlParameterSource[]::new);

        jdbc.batchUpdate("""
                INSERT INTO categories (id, name, is_builtin, is_income, is_transfer, sort_order, group_name, color)
                VALUES (:id, :name, :isBuiltin, :isIncome, :isTransfer, :sortOrder, :groupName, :color)
                """, params);
    }
}
