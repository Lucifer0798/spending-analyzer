package com.spendinganalyzer.service;

import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.model.MerchantCategory;
import com.spendinganalyzer.model.Transaction;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.CategoryRepository;
import com.spendinganalyzer.repository.MerchantCategoryRepository;
import com.spendinganalyzer.repository.TransactionReceiptRepository;
import com.spendinganalyzer.repository.TransactionRepository;
import com.spendinganalyzer.model.RefundPair;
import com.spendinganalyzer.model.SplitRepayment;
import com.spendinganalyzer.model.TransferPair;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import com.spendinganalyzer.repository.TransferPairRepository;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Remembers recent changes so they can be undone: to transactions -- edits and recategorizing
 * (single and bulk), deletes, re-applying keyword rules, imports -- and to settings on the Manage
 * page -- categories, budgets, keyword rules, merchant memory and merchant names.
 *
 * <p>Undo never overwrites newer work. An edited row is put back only if it still looks exactly as
 * the change left it; anything changed since is skipped and counted. The same goes for merchant
 * memory: a correction's lesson is unlearned only while memory still holds what the correction
 * taught. A deleted row comes back with its original id (AUTOINCREMENT never reuses one), so its
 * tags -- which outlive the row -- reattach, and so do the refund, transfer and repayment links it was
 * in ({@link Links}); its receipt was deleted with it and doesn't. Undoing an import removes that
 * upload's rows.
 *
 * <p>Nor does it bring back a reference to something that's gone: a category deleted or renamed since
 * isn't put back on a row (a deleted row returns uncategorized instead, for the review queue to ask
 * about), and a row whose account was deleted returns to the default one, where the account's other
 * transactions went.
 *
 * <p>A settings change is recorded generically: before the action, {@link #watch} reads the rows it
 * may touch (whole rows, or just the columns it can change); after it, {@link #recordSettings} reads
 * them again and keeps each row that differs, as it was and as it ended up -- null for one created or
 * deleted. Undo follows the same never-overwrite rule: a row is put back only while it still matches
 * how the action left it. A category rename or delete is one such entry spanning every table the
 * rename cascades into.
 *
 * <p>Only the newest {@link #KEEP} entries are kept. Reset and backup restore clear the log: its
 * snapshots would describe a dataset that no longer exists.
 */
@Service
public class ChangeLogService {

    static final int KEEP = 200;

    private static final String CATEGORIES = "categories";

    /** One row: as it was, and as the change left it. {@code after} null means the change deleted it. */
    public record RowChange(Transaction before, Transaction after) {}

    /**
     * A merchant whose catch-all memory a correction set. {@code beforeCategory} null means there
     * was no catch-all rule; {@code afterCategory} is what the correction wrote (always as 'user').
     */
    public record MemoryChange(String merchantKey, String beforeCategory, String beforeSource, String afterCategory) {}

    /**
     * One row of a settings table: {@code before} null means the action created it, {@code after}
     * null that it deleted it. Holds the watched columns only, always including {@code key}.
     */
    public record TableChange(String table, String key, Map<String, Object> before, Map<String, Object> after) {}

    /**
     * What a delete took with it besides the rows: the refund pairs, transfer pairs and split
     * repayments they were part of, so undoing it can put those back too.
     */
    public record Links(List<RefundPair> refundPairs, List<TransferPair> transferPairs, List<SplitRepayment> splitRepayments) {
        static final Links NONE = new Links(List.of(), List.of(), List.of());
    }

    /**
     * {@code tables} is null in entries written before settings were recorded, and {@code links} in
     * entries written before deletes kept them -- those undo without bringing links back.
     */
    record Payload(List<RowChange> rows, List<MemoryChange> memory, String importBatchId, int receiptsLost,
                   List<TableChange> tables, Links links) {
        Payload(List<RowChange> rows, List<MemoryChange> memory, String importBatchId, int receiptsLost) {
            this(rows, memory, importBatchId, receiptsLost, List.of(), null);
        }

        Payload(List<RowChange> rows, List<MemoryChange> memory, String importBatchId, int receiptsLost,
                List<TableChange> tables) {
            this(rows, memory, importBatchId, receiptsLost, tables, null);
        }
    }

    /**
     * The tables a settings change may be recorded against, with their primary keys -- the only
     * table and column names that ever reach SQL here, so none can come from a request.
     */
    static final Map<String, String> KEYS = Map.of(
            CATEGORIES, "id",
            "challenges", "id",
            "transactions", "id",
            "budgets", "id",
            "keyword_rules", "id",
            "merchant_categories", "id",
            "filter_presets", "id",
            "transfer_pairs", "id",
            "merchant_names", "merchant_key",
            "merchant_suggestion_dismissals", "stem");

    /** The columns, in any of those tables, that hold a category by name. */
    private static final List<String> CATEGORY_COLUMNS = List.of("category", "debit_prev_category", "credit_prev_category");

    /** Columns that move on their own -- categorizing bumps a rule's hits -- so they don't count as "changed since". */
    private static final Set<String> VOLATILE = Set.of("hit_count");

    /**
     * Rows of one table an action may change, read before it runs. {@code where} picks them out
     * then, and is run again afterwards to catch rows the action created; rows it moved out of
     * {@code where} (a rename) are re-read by key.
     */
    public final class Watch {
        private final String table;
        private final String key;
        private final String columns;
        private final String where;
        private final Map<String, ?> params;
        private final Map<Object, Map<String, Object>> before;

        private Watch(String table, List<String> columns, String where, Map<String, ?> params) {
            this.table = table;
            this.key = KEYS.get(table);
            if (key == null) throw new IllegalArgumentException("Not a recorded table: " + table);
            this.columns = columns == null ? "*" : String.join(", ", columnsWithKey(key, columns));
            this.where = where;
            this.params = params;
            this.before = byKey(jdbc.queryForList("SELECT " + this.columns + " FROM " + table + " WHERE " + where,
                    new MapSqlParameterSource(params)));
        }

        private List<TableChange> changes() {
            Map<Object, Map<String, Object>> after = byKey(jdbc.queryForList(
                    "SELECT " + columns + " FROM " + table + " WHERE (" + where + ")"
                            + (before.isEmpty() ? "" : " OR " + key + " IN (:watchedKeys)"),
                    new MapSqlParameterSource(params).addValue("watchedKeys", new ArrayList<>(before.keySet()))));
            List<TableChange> changes = new ArrayList<>();
            before.forEach((k, row) -> {
                Map<String, Object> now = after.get(k);
                if (now == null || !sameRow(row, now, false)) changes.add(new TableChange(table, key, row, now));
            });
            after.forEach((k, row) -> {
                if (!before.containsKey(k)) changes.add(new TableChange(table, key, null, row));
            });
            return changes;
        }

        /** The rows as they were before the action -- for describing it. */
        public List<Map<String, Object>> before() {
            return List.copyOf(before.values());
        }

        private Map<Object, Map<String, Object>> byKey(List<Map<String, Object>> rows) {
            Map<Object, Map<String, Object>> map = new LinkedHashMap<>();
            for (Map<String, Object> row : rows) map.put(row.get(key), new LinkedHashMap<>(row));
            return map;
        }
    }

    private static List<String> columnsWithKey(String key, List<String> columns) {
        List<String> all = new ArrayList<>(List.of(key));
        for (String c : columns) if (!c.equals(key)) all.add(c);
        return all;
    }

    /** What the History list shows. */
    public record Entry(long id, String createdAt, String action, String summary, int rowCount, String undoneAt,
                        int receiptsLost) {}

    /**
     * @param restored         transactions put back as they were (or re-inserted, for a delete)
     * @param skipped          rows left as they are: changed again since, already gone, or belonging to
     *                         a category or account that is
     * @param removed          transactions an undone import took away
     * @param settingsRestored settings rows -- categories, budgets, rules, memory, names -- put back
     */
    public record UndoResult(int restored, int skipped, int removed, int settingsRestored) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionRepository transactions;
    private final MerchantCategoryRepository memory;
    private final TransactionReceiptRepository receipts;
    private final TransferPairRepository transferPairs;
    private final RefundPairRepository refundPairs;
    private final SplitRepaymentRepository splitRepayments;
    private final CategoryRepository categories;
    private final AccountRepository accounts;

    public ChangeLogService(NamedParameterJdbcTemplate jdbc, ObjectMapper json, TransactionRepository transactions,
                            MerchantCategoryRepository memory, TransactionReceiptRepository receipts,
                            TransferPairRepository transferPairs, RefundPairRepository refundPairs,
                            SplitRepaymentRepository splitRepayments, CategoryRepository categories,
                            AccountRepository accounts) {
        this.jdbc = jdbc;
        this.json = json;
        this.transactions = transactions;
        this.memory = memory;
        this.receipts = receipts;
        this.transferPairs = transferPairs;
        this.refundPairs = refundPairs;
        this.splitRepayments = splitRepayments;
        this.categories = categories;
        this.accounts = accounts;
    }

    // --- recording --------------------------------------------------------------------------

    /** What a merchant's catch-all memory holds now -- call before a correction overwrites it. */
    public MemoryChange memoryBefore(String merchantKey, String newCategory) {
        Optional<MerchantCategory> current = memory.findCatchAll(merchantKey);
        return new MemoryChange(merchantKey, current.map(MerchantCategory::category).orElse(null),
                current.map(MerchantCategory::source).orElse(null), newCategory);
    }

    /**
     * Rows changed in place. Rows that came out identical are left out; nothing changed means nothing
     * recorded. Returns the entry's id -- what an Undo next to the action calls -- or null for none.
     */
    public Long recordEdit(String action, String summary, List<Transaction> before, List<Transaction> after,
                           List<MemoryChange> memoryChanges) {
        Map<Long, Transaction> afterById = after.stream().collect(Collectors.toMap(Transaction::id, Function.identity()));
        List<RowChange> rows = new ArrayList<>();
        for (Transaction b : before) {
            Transaction a = afterById.get(b.id());
            if (a != null && !sameStored(a, b)) rows.add(new RowChange(b, a));
        }
        List<MemoryChange> realMemory = memoryChanges.stream()
                .filter(m -> !(m.afterCategory().equals(m.beforeCategory()) && MerchantCategory.SOURCE_USER.equals(m.beforeSource())))
                .toList();
        if (rows.isEmpty() && realMemory.isEmpty()) return null;
        return save(action, summary, rows.size(), new Payload(rows, realMemory, null, 0));
    }

    /**
     * As {@link #recordEdit}, for deleted rows -- with the refund pairs, transfer pairs and split
     * repayments they were in, which the caller deletes after this. Call it before those go.
     */
    public Long recordDelete(String summary, List<Transaction> deleted, int receiptsLost) {
        if (deleted.isEmpty()) return null;
        List<Long> ids = deleted.stream().map(Transaction::id).toList();
        Links links = new Links(refundPairs.findForTransactions(ids), transferPairs.findForTransactions(ids),
                splitRepayments.findTouching(ids));
        return save("delete", summary, deleted.size(),
                new Payload(deleted.stream().map(t -> new RowChange(t, null)).toList(), List.of(), null, receiptsLost,
                        List.of(), links));
    }

    /**
     * After an undone delete put its rows back: each link they were in, if both its transactions
     * exist again and neither has been claimed by something else since -- a credit that's become a
     * refund, a transfer half or another split's repayment stays as it now is (one claim per
     * transaction). Returns how many went back.
     */
    private int restoreLinks(Links links) {
        Set<Long> refunds = refundPairs.confirmedRefundIds();
        Set<Long> refundedPurchases = refundPairs.refundedCentsByPurchase().keySet();
        Set<Long> transferHalves = transferPairs.confirmedTransactionIds();
        Set<Long> repayments = splitRepayments.linkedRepaymentIds();
        int back = 0;
        for (RefundPair p : links.refundPairs()) {
            if (!exists(p.purchaseId()) || !exists(p.refundId())) continue;
            if (RefundPair.CONFIRMED.equals(p.status())
                    && (transferHalves.contains(p.purchaseId()) || transferHalves.contains(p.refundId())
                        || repayments.contains(p.refundId()) || !refundStillFits(p))) continue;
            if (refundPairs.restore(p)) back++;
        }
        for (TransferPair p : links.transferPairs()) {
            if (!exists(p.debitId()) || !exists(p.creditId())) continue;
            if (TransferPair.CONFIRMED.equals(p.status())
                    && (refunds.contains(p.creditId()) || refundedPurchases.contains(p.debitId())
                        || repayments.contains(p.creditId()))) continue;
            if (transferPairs.restore(p)) back++;
        }
        for (SplitRepayment r : links.splitRepayments()) {
            if (!exists(r.transactionId())) continue;
            if (r.repaymentId() != null) {
                if (!exists(r.repaymentId())) continue;
                boolean linkedElsewhere = splitRepayments.findTouching(List.of(r.repaymentId())).stream()
                        .anyMatch(other -> java.util.Objects.equals(other.repaymentId(), r.repaymentId())
                                && !links.splitRepayments().contains(other));
                if (linkedElsewhere || refunds.contains(r.repaymentId()) || transferHalves.contains(r.repaymentId())) continue;
            }
            if (!repaymentStillFits(r)) continue;
            if (splitRepayments.restore(r)) back++;
        }
        return back;
    }

    private static long cents(double amount) {
        return Math.round(amount * 100);
    }

    /**
     * A confirmed refund goes back only onto a purchase it still fits: not split since (a split
     * purchase can't have a refund, nor a refunded one be split), and not refunded so much since
     * that this one would take it past what it cost.
     */
    private boolean refundStillFits(RefundPair p) {
        Transaction purchase = transactions.findById(p.purchaseId()).orElseThrow();
        Transaction refund = transactions.findById(p.refundId()).orElseThrow();
        if (purchase.splitShare() != null) return false;
        Long refunded = refundPairs.refundedCentsByPurchase().get(p.purchaseId());
        return (refunded == null ? 0 : refunded) + cents(refund.amount()) <= cents(purchase.amount());
    }

    /**
     * A repayment goes back only if it doesn't repay more than the split charge owes -- it may have
     * been paid back some other way since. On a charge no longer split it counts for nothing, so
     * it can go back as it was.
     */
    private boolean repaymentStillFits(SplitRepayment r) {
        Transaction charge = transactions.findById(r.transactionId()).orElseThrow();
        if (charge.splitShare() == null) return true;
        long owed = cents(charge.amount()) - cents(charge.splitShare());
        Double repaid = splitRepayments.repaidByTransaction(List.of(r.transactionId())).get(r.transactionId());
        return (repaid == null ? 0 : cents(repaid)) + cents(r.amount()) <= owed;
    }

    private boolean exists(long transactionId) {
        return transactions.findById(transactionId).isPresent();
    }

    /** Reads the rows of {@code table} matching {@code where} -- whole rows -- before an action changes them. */
    public Watch watch(String table, String where, Map<String, ?> params) {
        return new Watch(table, null, where, params);
    }

    /** As above, reading only {@code columns} (plus the key) -- for a table the action only updates. */
    public Watch watch(String table, List<String> columns, String where, Map<String, ?> params) {
        return new Watch(table, columns, where, params);
    }

    /**
     * After the action: whatever the watched rows now differ by. Nothing changed means nothing
     * recorded. Returns the entry's id, or null for none -- as {@link #recordEdit}.
     */
    public Long recordSettings(String action, String summary, Watch... watches) {
        List<TableChange> changes = new ArrayList<>();
        for (Watch w : watches) changes.addAll(w.changes());
        if (changes.isEmpty()) return null;
        return save(action, summary, changes.size(), new Payload(List.of(), List.of(), null, 0, changes));
    }

    /** As {@link #recordEdit}, for an upload's batch. */
    public Long recordImport(String summary, String batchId, int count) {
        if (count == 0) return null;
        return save("import", summary, count, new Payload(List.of(), List.of(), batchId, 0));
    }

    private long save(String action, String summary, int rowCount, Payload payload) {
        // The key this insert was given, not the newest one in the table: that can belong to another
        // request by now, and an Undo would take back somebody else's change.
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update("INSERT INTO change_log (action, summary, row_count, payload) VALUES (:action, :summary, :rows, :payload)",
                new MapSqlParameterSource().addValue("action", action).addValue("summary", summary)
                        .addValue("rows", rowCount).addValue("payload", json.writeValueAsString(payload)),
                keys, new String[]{"id"});
        jdbc.update("DELETE FROM change_log WHERE id NOT IN (SELECT id FROM change_log ORDER BY id DESC LIMIT :keep)",
                new MapSqlParameterSource("keep", KEEP));
        return keys.getKey().longValue();
    }

    // --- reading and undoing ----------------------------------------------------------------

    public List<Entry> recent(int limit) {
        return jdbc.query("SELECT id, created_at, action, summary, row_count, payload, undone_at FROM change_log ORDER BY id DESC LIMIT :limit",
                new MapSqlParameterSource("limit", limit),
                (rs, n) -> new Entry(rs.getLong("id"), rs.getString("created_at"), rs.getString("action"),
                        rs.getString("summary"), rs.getInt("row_count"), rs.getString("undone_at"),
                        json.readValue(rs.getString("payload"), Payload.class).receiptsLost()));
    }

    /**
     * Undoes one entry. Empty for an unknown id.
     *
     * @throws IllegalStateException when it has already been undone
     */
    @Transactional
    public Optional<UndoResult> undo(long id) {
        List<Map<String, Object>> found = jdbc.queryForList("SELECT payload, undone_at FROM change_log WHERE id = :id",
                new MapSqlParameterSource("id", id));
        if (found.isEmpty()) return Optional.empty();
        if (found.get(0).get("undone_at") != null) throw new IllegalStateException("That change has already been undone.");
        Payload payload = json.readValue((String) found.get(0).get("payload"), Payload.class);

        int restored = 0;
        int skipped = 0;
        int removed = 0;
        int settingsRestored = 0;

        // Last change first, so a row an action touched twice unwinds in order -- but categories before
        // everything else, which goes by their names.
        List<TableChange> tables = new ArrayList<>(payload.tables() == null ? List.of() : payload.tables());
        Collections.reverse(tables);
        List<TableChange> categoryChanges = tables.stream().filter(c -> c.table().equals(CATEGORIES)).toList();
        tables.removeAll(categoryChanges);
        List<TableChange> renamesUndone = new ArrayList<>();
        boolean renameStands = false;
        for (TableChange change : categoryChanges) {
            // One added is taken away again only while nothing uses it.
            boolean usedSince = change.before() == null && categories.inUse(name(change.after()));
            boolean putBack = !usedSince && putBack(change);
            if (putBack) settingsRestored++;
            else skipped++;
            if (isRename(change)) {
                if (putBack) renamesUndone.add(change);
                else renameStands = true;
            }
        }
        Set<String> categoryNames = new HashSet<>(categories.findAllNames());

        for (RowChange change : payload.rows()) {
            Optional<Transaction> current = transactions.findById(change.before().id());
            Transaction before = change.before();
            boolean categoryGone = before.category() != null && !categoryNames.contains(before.category());
            Transaction back;
            if (change.after() == null) {
                // A delete: put it back, unless something now has that id (it can't, but don't clobber it).
                back = current.isPresent() ? null
                        : inAnExistingAccount(categoryGone ? before.withCategory(null, null) : before);
                if (back != null) transactions.insertWithId(back);
            } else if (current.isPresent() && sameStored(current.get(), change.after())) {
                // The rest of the edit can still be undone; if the category was all of it, nothing can.
                back = categoryGone ? before.withCategory(change.after().category(), change.after().categorySource()) : before;
                if (sameStored(back, change.after())) back = null;
                else transactions.overwrite(back);
            } else {
                back = null;
            }
            if (back != null) restored++;
            else skipped++;
        }

        for (MemoryChange m : payload.memory()) {
            Optional<MerchantCategory> current = memory.findCatchAll(m.merchantKey());
            boolean stillOurs = current.isPresent() && m.afterCategory().equals(current.get().category())
                    && MerchantCategory.SOURCE_USER.equals(current.get().source());
            if (!stillOurs) continue;
            if (m.beforeCategory() == null || !categoryNames.contains(m.beforeCategory())) memory.deleteCatchAll(m.merchantKey());
            else memory.setCatchAll(m.merchantKey(), m.beforeCategory(), m.beforeSource());
        }

        // Links last: they need both of their transactions back first.
        if (payload.links() != null) restoreLinks(payload.links());

        for (TableChange change : tables) {
            // While a rename stands, what it renamed stays with it.
            if (renameStands || namesMissingCategory(change, categoryNames) || !putBack(change)) skipped++;
            else if (change.table().equals("transactions")) restored++;
            else settingsRestored++;
        }
        // Whatever has been filed under the new name since is about the same category, so it follows.
        for (TableChange rename : renamesUndone) categories.renameReferences(name(rename.after()), name(rename.before()));

        if (payload.importBatchId() != null) {
            List<Long> ids = transactions.idsInBatch(payload.importBatchId());
            removed = transactions.deleteBulk(ids);
            receipts.deleteBulk(ids);
            transferPairs.deleteForTransactions(ids);
            refundPairs.deleteForTransactions(ids);
            splitRepayments.deleteForTransactions(ids);
        }

        jdbc.update("UPDATE change_log SET undone_at = datetime('now') WHERE id = :id", new MapSqlParameterSource("id", id));
        return Optional.of(new UndoResult(restored, skipped, removed, settingsRestored));
    }

    private static String name(Map<String, Object> category) {
        return (String) category.get("name");
    }

    private static boolean isRename(TableChange c) {
        return c.before() != null && c.after() != null && !Objects.equals(name(c.before()), name(c.after()));
    }

    /** Whether putting this row back would point it at a category that's been deleted or renamed since. */
    private static boolean namesMissingCategory(TableChange c, Set<String> categoryNames) {
        return c.before() != null && CATEGORY_COLUMNS.stream().map(c.before()::get)
                .anyMatch(category -> category != null && !categoryNames.contains(category));
    }

    /**
     * The row in an account that exists: its own or, if that was deleted since, the default one -- where
     * deleting an account moves its transactions. Null when that's in another currency.
     */
    private Transaction inAnExistingAccount(Transaction t) {
        if (accounts.existsById(t.accountId())) return t;
        return accounts.findById(Account.DEFAULT_ID)
                .filter(a -> a.currency().equals(t.accountCurrency()))
                .map(t::withAccount).orElse(null);
    }

    /** Puts one settings row back as it was, if it's still as the change left it. False when it isn't. */
    private boolean putBack(TableChange c) {
        if (!c.key().equals(KEYS.get(c.table()))) {
            throw new IllegalStateException("Unexpected table or key in a history entry: " + c.table());
        }
        Map<String, Object> reference = c.after() != null ? c.after() : c.before();
        Object keyValue = reference.get(c.key());
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT " + String.join(", ", reference.keySet()) + " FROM " + c.table() + " WHERE " + c.key() + " = :k",
                new MapSqlParameterSource("k", keyValue));
        Map<String, Object> current = found.isEmpty() ? null : found.get(0);

        try {
            return putBack(c, current, keyValue);
        } catch (DataAccessException e) {
            // Something since took what this row needs to be unique -- a new category with the old
            // name, a budget made again for it. That's newer work, so it stays. Any other failure
            // is a real error and still fails the undo.
            if (!isConstraintViolation(e)) throw e;
            return false;
        }
    }

    /** SQLite reports a constraint as error 19, which Spring doesn't always translate to its own type. */
    private static boolean isConstraintViolation(DataAccessException e) {
        return e instanceof DataIntegrityViolationException
                || (e.getMostSpecificCause() instanceof SQLException sql && sql.getErrorCode() == SQLITE_CONSTRAINT);
    }

    private static final int SQLITE_CONSTRAINT = 19;

    private boolean putBack(TableChange c, Map<String, Object> current, Object keyValue) {
        if (c.after() == null) {
            // Deleted: bring it back under its old key, unless something has that key now.
            if (current != null) return false;
            insertRow(c.table(), c.before());
            return true;
        }
        if (current == null || !sameRow(current, c.after(), true)) return false;
        if (c.before() == null) {
            jdbc.update("DELETE FROM " + c.table() + " WHERE " + c.key() + " = :k", new MapSqlParameterSource("k", keyValue));
        } else {
            List<String> sets = new ArrayList<>();
            MapSqlParameterSource params = new MapSqlParameterSource("k", keyValue);
            int i = 0;
            for (var e : c.before().entrySet()) {
                if (e.getKey().equals(c.key())) continue;
                sets.add(e.getKey() + " = :v" + i);
                params.addValue("v" + i++, e.getValue());
            }
            jdbc.update("UPDATE " + c.table() + " SET " + String.join(", ", sets) + " WHERE " + c.key() + " = :k", params);
        }
        return true;
    }

    private void insertRow(String table, Map<String, Object> row) {
        List<String> names = new ArrayList<>(row.keySet());
        MapSqlParameterSource params = new MapSqlParameterSource();
        for (int i = 0; i < names.size(); i++) params.addValue("v" + i, row.get(names.get(i)));
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", names) + ") VALUES ("
                + String.join(", ", IntStream.range(0, names.size()).mapToObj(i -> ":v" + i).toList()) + ")", params);
    }

    /**
     * Same values column by column. Numbers compare by value -- JSON brings a stored 3 back as an
     * int or a long -- and {@code ignoreVolatile} skips columns that move on their own.
     */
    private static boolean sameRow(Map<String, Object> a, Map<String, Object> b, boolean ignoreVolatile) {
        for (String column : b.keySet()) {
            if (ignoreVolatile && VOLATILE.contains(column)) continue;
            Object x = a.get(column);
            Object y = b.get(column);
            if (x instanceof Number m && y instanceof Number n) {
                if (Double.compare(m.doubleValue(), n.doubleValue()) != 0) return false;
            } else if (!Objects.equals(x, y)) {
                return false;
            }
        }
        return true;
    }

    public void clear() {
        jdbc.getJdbcTemplate().execute("DELETE FROM change_log");
    }

    /** Equal in every stored column -- the joined account name and currency don't count. */
    private static boolean sameStored(Transaction a, Transaction b) {
        return a.id() == b.id()
                && Objects.equals(a.date(), b.date())
                && Objects.equals(a.description(), b.description())
                && a.amount() == b.amount()
                && Objects.equals(a.type(), b.type())
                && Objects.equals(a.category(), b.category())
                && Objects.equals(a.categorySource(), b.categorySource())
                && a.accountId() == b.accountId()
                && Objects.equals(a.splitShare(), b.splitShare())
                && Objects.equals(a.splitNote(), b.splitNote())
                && Objects.equals(a.note(), b.note());
    }
}
