package com.spendinganalyzer.service;

import com.spendinganalyzer.dto.CategoryComparison;
import com.spendinganalyzer.dto.CategoryMonthlySeries;
import com.spendinganalyzer.dto.CategoryTotal;
import com.spendinganalyzer.dto.DailyTotal;
import com.spendinganalyzer.dto.DateRange;
import com.spendinganalyzer.dto.MerchantTotal;
import com.spendinganalyzer.dto.MonthlyTotal;
import com.spendinganalyzer.dto.PeriodComparison;
import com.spendinganalyzer.model.Account;
import com.spendinganalyzer.repository.AccountRepository;
import com.spendinganalyzer.repository.MerchantNameRepository;
import com.spendinganalyzer.repository.RefundPairRepository;
import com.spendinganalyzer.repository.SplitRepaymentRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@Service
public class StatsService {

    /** A record starting within this many days of a month's start covers that month. */
    static final int START_SLACK_DAYS = 6;
    /** ...and one ending within this many days of a month's end: statements rarely close on the 31st. */
    static final int END_SLACK_DAYS = 3;

    private final NamedParameterJdbcTemplate jdbc;
    private final AccountRepository accountRepository;
    private final MerchantNameRepository merchantNames;

    public StatsService(NamedParameterJdbcTemplate jdbc, AccountRepository accountRepository,
                        MerchantNameRepository merchantNames) {
        this.jdbc = jdbc;
        this.accountRepository = accountRepository;
        this.merchantNames = merchantNames;
    }

    /**
     * Spend excludes anything flagged as income or transfer. The flags live on the
     * categories table rather than being hardcoded names, so a user-created category
     * such as "Moving money to savings" can be excluded from spend totals too.
     *
     * <p>Joins accounts so a currency filter can be applied without every call site needing to
     * know how; accounts are never hard-deleted out from under a transaction (deleting one
     * reassigns its transactions first), so the join is never lossy in practice.
     *
     * <p>A purchase refunded in full isn't spending at all, so it's left out entirely -- not a $0
     * row in a category's count or a merchant's average. One refunded in part stays, less the
     * refund ({@link #EFFECTIVE_AMOUNT}).
     */
    private static final String SPEND_FILTER = """
            FROM transactions t
            LEFT JOIN categories c ON c.name = t.category
            LEFT JOIN accounts a ON a.id = t.account_id
            WHERE t.type = 'debit'
              AND COALESCE(c.is_income, 0) = 0
              AND COALESCE(c.is_transfer, 0) = 0
            """ + "  AND " + RefundPairRepository.NOT_FULLY_REFUNDED + " ";

    /**
     * What actually counts as spent on a transaction — the split share when one is set, the
     * full amount otherwise. Every total this service computes (category totals, monthly
     * totals, the per-category series behind predictions) is built from this, not {@code
     * t.amount} directly, so a split is reflected everywhere "spend" is measured without each
     * call site needing its own COALESCE.
     *
     * <p>Less any confirmed refunds of it (V32), never below zero -- a split purchase refunded
     * in full would otherwise go negative. On a credit, less what of it is money paid back toward
     * splits (V33) -- the others' money, not income. Each subtraction is zero on the other kind.
     */
    private static final String EFFECTIVE_AMOUNT =
            "MAX(0, COALESCE(t.split_share, t.amount) - " + RefundPairRepository.REFUNDED_AMOUNT
                    + " - " + SplitRepaymentRepository.REPAID_AMOUNT + ")";

    /**
     * The mirror of {@link #SPEND_FILTER} for the credit side: deposits in income categories --
     * but not a confirmed refund, which is money back on a purchase rather than income, nor a credit
     * that's wholly money paid back toward split charges, which was never yours (V33). A credit only
     * partly so counts for the rest ({@link #EFFECTIVE_AMOUNT}).
     */
    private static final String INCOME_FILTER = """
            FROM transactions t
            LEFT JOIN categories c ON c.name = t.category
            LEFT JOIN accounts a ON a.id = t.account_id
            WHERE t.type = 'credit'
              AND COALESCE(c.is_income, 0) = 1
            """ + "  AND " + RefundPairRepository.NOT_A_REFUND + " AND " + SplitRepaymentRepository.NOT_FULLY_REPAID + " ";

    /** Account, currency and date-range predicates, appended to {@link #SPEND_FILTER}. */
    private static String filters(Long accountId, DateRange range, String currency) {
        StringBuilder sql = new StringBuilder();
        if (accountId != null) sql.append(" AND t.account_id = :accountId");
        if (currency != null) sql.append(" AND a.currency = :currency");
        if (range.from() != null) sql.append(" AND t.date >= :from");
        if (range.to() != null) sql.append(" AND t.date <= :to");
        return sql.toString();
    }

    private static MapSqlParameterSource params(Long accountId, DateRange range, String currency) {
        return new MapSqlParameterSource()
                .addValue("accountId", accountId)
                .addValue("currency", currency)
                .addValue("from", range.from())
                .addValue("to", range.to());
    }

    /**
     * The currency totals for this scope are denominated in, or null when {@code accountId} is
     * null and the accounts in the system don't all share one. Summing raw amounts across
     * different currencies would be meaningless, so callers use a null result to decide whether
     * a combined total can be shown at all, falling back to a per-currency breakdown instead.
     */
    public String resolveCurrency(Long accountId) {
        if (accountId != null) {
            return accountRepository.findById(accountId).map(Account::currency).orElse("USD");
        }
        List<String> currencies = accountRepository.distinctCurrencies();
        return currencies.size() == 1 ? currencies.get(0) : null;
    }

    /** Every currency in use, for building a per-currency breakdown when {@link #resolveCurrency} is null. */
    public List<String> currenciesInUse() {
        return accountRepository.distinctCurrencies();
    }

    public List<CategoryTotal> computeCategoryTotals(Long accountId, DateRange range) {
        return computeCategoryTotals(accountId, range, null);
    }

    public List<CategoryTotal> computeCategoryTotals(Long accountId, DateRange range, String currency) {
        String sql = "SELECT COALESCE(t.category, 'Uncategorized') AS category, "
                + "ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total, COUNT(*) AS count "
                + SPEND_FILTER + filters(accountId, range, currency)
                + " GROUP BY t.category ORDER BY total DESC";

        return jdbc.query(sql, params(accountId, range, currency), (rs, rowNum) ->
                new CategoryTotal(rs.getString("category"), rs.getDouble("total"), rs.getInt("count")));
    }

    /**
     * The active range against the period immediately before it, of the same length. Needs both
     * bounds set: an unbounded or half-open range has no defined length to mirror, and comparing
     * something arbitrary would be worse than not comparing at all.
     */
    public Optional<PeriodComparison> computeComparison(Long accountId, DateRange range) {
        return computeComparison(accountId, range, null);
    }

    /**
     * Same as {@link #computeComparison(Long, DateRange)}, except {@code explicitPreviousRange}
     * -- when given -- is compared against directly instead of being derived by mirroring
     * {@code range}'s length. Unlike the auto-derived case, a custom pair of ranges is not
     * required to share a length: "this March" against "last March" is a comparison worth making
     * even though a leap year makes them different lengths, and there is no length to defend
     * from a full-year filter against a full-year filter of a different actual year regardless.
     * Both ranges still need both bounds set -- the same "no arbitrary guessing" rule the
     * auto-derived case already applies to {@code range} alone.
     */
    public Optional<PeriodComparison> computeComparison(Long accountId, DateRange range, DateRange explicitPreviousRange) {
        if (range.from() == null || range.to() == null) {
            return Optional.empty();
        }

        DateRange previousRange;
        if (explicitPreviousRange != null) {
            if (explicitPreviousRange.from() == null || explicitPreviousRange.to() == null) {
                return Optional.empty();
            }
            previousRange = explicitPreviousRange;
        } else {
            LocalDate from = LocalDate.parse(range.from());
            LocalDate to = LocalDate.parse(range.to());
            long lengthInDays = ChronoUnit.DAYS.between(from, to) + 1;

            LocalDate previousTo = from.minusDays(1);
            LocalDate previousFrom = previousTo.minusDays(lengthInDays - 1);
            previousRange = new DateRange(previousFrom.toString(), previousTo.toString());
        }

        Map<String, Double> current = totalsByCategory(accountId, range);
        Map<String, Double> previous = totalsByCategory(accountId, previousRange);

        TreeSet<String> allCategories = new TreeSet<>();
        allCategories.addAll(current.keySet());
        allCategories.addAll(previous.keySet());

        List<CategoryComparison> categories = new ArrayList<>();
        for (String category : allCategories) {
            double currentTotal = current.getOrDefault(category, 0.0);
            double previousTotal = previous.getOrDefault(category, 0.0);
            categories.add(new CategoryComparison(category, currentTotal, previousTotal,
                    Money.round2(currentTotal - previousTotal), changePercent(currentTotal, previousTotal)));
        }
        // Biggest increase first, biggest decrease last -- the two ends of the list are what a
        // "what changed" view exists to show.
        categories.sort((a, b) -> Double.compare(b.changeAmount(), a.changeAmount()));

        double currentTotal = current.values().stream().mapToDouble(Double::doubleValue).sum();
        double previousTotal = previous.values().stream().mapToDouble(Double::doubleValue).sum();

        return Optional.of(new PeriodComparison(
                range, previousRange,
                Money.round2(currentTotal), Money.round2(previousTotal),
                Money.round2(currentTotal - previousTotal),
                changePercent(currentTotal, previousTotal),
                categories,
                explicitPreviousRange != null));
    }

    private Map<String, Double> totalsByCategory(Long accountId, DateRange range) {
        Map<String, Double> byCategory = new LinkedHashMap<>();
        for (CategoryTotal total : computeCategoryTotals(accountId, range)) {
            byCategory.put(total.category(), total.total());
        }
        return byCategory;
    }

    /** Null rather than an infinite or made-up percentage when there was nothing to grow from. */
    private static Double changePercent(double current, double previous) {
        if (previous == 0) return null;
        return Money.round2(((current - previous) / previous) * 100.0);
    }

    public List<MonthlyTotal> computeMonthlyTotals(Long accountId, DateRange range) {
        return computeMonthlyTotals(accountId, range, null);
    }

    /** One category's spend per calendar month -- months it had none are simply absent. */
    public List<MonthlyTotal> computeMonthlyTotalsForCategory(Long accountId, DateRange range, String category) {
        String sql = "SELECT strftime('%Y-%m', t.date) AS month, ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total "
                + SPEND_FILTER + filters(accountId, range, null) + " AND t.category = :category"
                + " GROUP BY month ORDER BY month";
        return jdbc.query(sql, params(accountId, range, null).addValue("category", category), (rs, rowNum) ->
                new MonthlyTotal(rs.getString("month"), rs.getDouble("total")));
    }

    public List<MonthlyTotal> computeMonthlyTotals(Long accountId, DateRange range, String currency) {
        String sql = "SELECT strftime('%Y-%m', t.date) AS month, ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total "
                + SPEND_FILTER + filters(accountId, range, currency)
                + " GROUP BY month ORDER BY month";

        return jdbc.query(sql, params(accountId, range, currency), (rs, rowNum) ->
                new MonthlyTotal(rs.getString("month"), rs.getDouble("total")));
    }

    public List<CategoryMonthlySeries> computeMonthlyCategorySeries(Long accountId, DateRange range) {
        record Row(String date, String category, double amount) {}

        String sql = "SELECT t.date, t.category, " + EFFECTIVE_AMOUNT + " AS amount "
                + SPEND_FILTER + " AND t.category IS NOT NULL" + filters(accountId, range, null);

        List<Row> rows = jdbc.query(sql, params(accountId, range, null), (rs, rowNum) ->
                new Row(rs.getString("date"), rs.getString("category"), rs.getDouble("amount")));

        Map<String, TreeMap<String, Double>> byCategory = new LinkedHashMap<>();
        for (Row row : rows) {
            String monthKey = row.date().substring(0, 7);
            byCategory
                    .computeIfAbsent(row.category(), k -> new TreeMap<>())
                    .merge(monthKey, row.amount(), Double::sum);
        }

        List<CategoryMonthlySeries> series = new ArrayList<>();
        for (var entry : byCategory.entrySet()) {
            TreeMap<String, Double> monthMap = entry.getValue();

            List<MonthlyTotal> months = new ArrayList<>();
            List<Double> totals = new ArrayList<>();
            for (var monthEntry : monthMap.entrySet()) {
                double rounded = Money.round2(monthEntry.getValue());
                months.add(new MonthlyTotal(monthEntry.getKey(), rounded));
                totals.add(rounded);
            }

            List<Double> last3 = totals.subList(Math.max(0, totals.size() - 3), totals.size());
            double movingAverage3mo = last3.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double overallTotal = totals.stream().mapToDouble(Double::doubleValue).sum();
            double lastMonthTotal = totals.isEmpty() ? 0 : totals.get(totals.size() - 1);

            series.add(new CategoryMonthlySeries(
                    entry.getKey(),
                    months,
                    Money.round2(linearRegressionNext(totals)),
                    Money.round2(movingAverage3mo),
                    Money.round2(overallTotal),
                    lastMonthTotal
            ));
        }

        series.sort((a, b) -> Double.compare(b.overallTotal(), a.overallTotal()));
        return series;
    }

    /**
     * Earliest and latest date of any transaction at all -- income and transfers too: how far the
     * record goes, and so what a day without spending means. {@link #availableRange} is spend only.
     */
    public DateRange recordRange(Long accountId) {
        return recordRange(accountId, null);
    }

    private DateRange recordRange(Long accountId, String currency) {
        String sql = "SELECT MIN(t.date) AS min_date, MAX(t.date) AS max_date FROM transactions t "
                + "LEFT JOIN accounts a ON a.id = t.account_id WHERE 1 = 1" + filters(accountId, DateRange.ALL, currency);
        return jdbc.query(sql, params(accountId, DateRange.ALL, currency), (rs, rowNum) ->
                        new DateRange(rs.getString("min_date"), rs.getString("max_date")))
                .stream().findFirst().orElse(DateRange.ALL);
    }

    /**
     * The "YYYY-MM" months only partly on record, judged from every transaction (income included):
     * the one the record ends in, when it ends more than {@link #END_SLACK_DAYS} days before that
     * month's end, and the one it starts in, when it starts more than {@link #START_SLACK_DAYS} days
     * in. A month like that can't stand as a whole month -- not the quietest, not compared with
     * another, not averaged into a forecast.
     *
     * @param currency only the accounts in this currency; null for every account
     */
    public Set<String> partialMonths(Long accountId, String currency) {
        DateRange onRecord = recordRange(accountId, currency);
        Set<String> partial = new HashSet<>();
        if (onRecord.to() != null) {
            LocalDate last = LocalDate.parse(onRecord.to());
            if (last.isBefore(YearMonth.from(last).atEndOfMonth().minusDays(END_SLACK_DAYS))) {
                partial.add(YearMonth.from(last).toString());
            }
        }
        if (onRecord.from() != null) {
            LocalDate first = LocalDate.parse(onRecord.from());
            if (first.getDayOfMonth() > START_SLACK_DAYS + 1) partial.add(YearMonth.from(first).toString());
        }
        return partial;
    }

    /**
     * Earliest and latest day with <em>spending</em>, which is what budgets and challenge ideas go by:
     * a month with only a paycheck in it so far isn't the one to measure them over. For what's on
     * record at all, see {@link #recordRange}.
     */
    public DateRange availableRange(Long accountId) {
        String sql = "SELECT MIN(t.date) AS min_date, MAX(t.date) AS max_date "
                + SPEND_FILTER + filters(accountId, DateRange.ALL, null);
        return jdbc.query(sql, params(accountId, DateRange.ALL, null), (rs, rowNum) ->
                        new DateRange(rs.getString("min_date"), rs.getString("max_date")))
                .stream().findFirst().orElse(DateRange.ALL);
    }

    /**
     * Total income received in a range — the credit-side mirror of a category total, but
     * summed across every income category at once since "how much came in" doesn't need a
     * per-category breakdown the way spend does. Uses {@link #EFFECTIVE_AMOUNT} too: a deposit
     * split with someone else counts only your share, same as a shared expense.
     */
    public double computeIncomeTotal(Long accountId, DateRange range) {
        String sql = "SELECT ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) " + INCOME_FILTER + filters(accountId, range, null);
        Double total = jdbc.queryForObject(sql, params(accountId, range, null), Double.class);
        return total != null ? total : 0.0;
    }

    /**
     * Income per income category, biggest first -- the credit-side mirror of {@link
     * #computeCategoryTotals}, for the money flow's sources.
     */
    public List<CategoryTotal> computeIncomeCategoryTotals(Long accountId, DateRange range, String currency) {
        String sql = "SELECT t.category AS category, ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total, COUNT(*) AS count "
                + INCOME_FILTER + filters(accountId, range, currency)
                + " GROUP BY t.category ORDER BY total DESC";

        return jdbc.query(sql, params(accountId, range, currency), (rs, rowNum) ->
                new CategoryTotal(rs.getString("category"), rs.getDouble("total"), rs.getInt("count")));
    }

    /**
     * Spend grouped by merchant, biggest total first. Grouped in Java rather than SQL because the
     * key is {@link MerchantNormalizer#normalize} of the description -- store numbers and order
     * references stripped -- which SQLite can't compute; a {@code GROUP BY description} would
     * split one supermarket into a row per branch. A merchant given a name is listed under it, and
     * merchants sharing a name are one row -- that's what merging them means.
     *
     * @return every merchant with spend in range, ties broken by name so the order is stable
     */
    public List<MerchantTotal> computeMerchantTotals(Long accountId, DateRange range, String currency) {
        return computeMerchantTotals(accountId, range, currency, null);
    }

    /** As above, limited to one category when {@code category} is non-null -- for a category's drill-down. */
    public List<MerchantTotal> computeMerchantTotals(Long accountId, DateRange range, String currency, String category) {
        record Row(String description, String date, String category, double amount) {}

        String sql = "SELECT t.description, t.date, COALESCE(t.category, 'Uncategorized') AS category, "
                + EFFECTIVE_AMOUNT + " AS amount "
                + SPEND_FILTER + filters(accountId, range, currency)
                + (category != null ? " AND t.category = :category" : "");
        List<Row> rows = jdbc.query(sql, params(accountId, range, currency).addValue("category", category), (rs, rowNum) ->
                new Row(rs.getString("description"), rs.getString("date"),
                        rs.getString("category"), rs.getDouble("amount")));

        class Acc {
            double total;
            int count;
            String first;
            String last;
            final Map<String, Double> byCategory = new HashMap<>();
            final Set<String> keys = new TreeSet<>();
        }
        MerchantNameRepository.Names names = merchantNames.load();
        Map<String, Acc> byMerchant = new HashMap<>();
        for (Row row : rows) {
            String key = MerchantNormalizer.normalize(row.description());
            Acc acc = byMerchant.computeIfAbsent(names.label(key), k -> new Acc());
            acc.keys.add(key);
            acc.total += row.amount();
            acc.count++;
            if (acc.first == null || row.date().compareTo(acc.first) < 0) acc.first = row.date();
            if (acc.last == null || row.date().compareTo(acc.last) > 0) acc.last = row.date();
            acc.byCategory.merge(row.category(), row.amount(), Double::sum);
        }

        List<MerchantTotal> totals = new ArrayList<>();
        for (var entry : byMerchant.entrySet()) {
            Acc acc = entry.getValue();
            String topCategory = acc.byCategory.entrySet().stream()
                    .max(Map.Entry.<String, Double>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                    .map(Map.Entry::getKey)
                    .orElse("Uncategorized");
            totals.add(new MerchantTotal(entry.getKey(), Money.round2(acc.total), acc.count,
                    Money.round2(acc.total / acc.count), acc.first, acc.last, topCategory,
                    List.copyOf(acc.keys), names.byKey().containsKey(acc.keys.iterator().next())));
        }
        totals.sort(Comparator.comparingDouble(MerchantTotal::total).reversed()
                .thenComparing(MerchantTotal::merchant));
        return totals;
    }

    /**
     * Spend per calendar day in range, only days that had any -- the client fills the gaps, since a
     * day with nothing is the overwhelmingly common case and not worth a row each. Same spend
     * definition as every other total here (SPEND_FILTER, EFFECTIVE_AMOUNT).
     */
    public List<DailyTotal> computeDailyTotals(Long accountId, DateRange range, String currency) {
        return computeDailyTotals(accountId, range, currency, null);
    }

    /** As above, limited to one category when {@code category} is non-null -- for a spending challenge. */
    public List<DailyTotal> computeDailyTotals(Long accountId, DateRange range, String currency, String category) {
        String sql = "SELECT t.date AS day, ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total, COUNT(*) AS count "
                + SPEND_FILTER + filters(accountId, range, currency)
                + (category != null ? " AND t.category = :category" : "")
                + " GROUP BY t.date ORDER BY t.date";
        return jdbc.query(sql, params(accountId, range, currency).addValue("category", category), (rs, rowNum) ->
                new DailyTotal(rs.getString("day"), rs.getDouble("total"), rs.getInt("count")));
    }

    /** Every calendar year with at least one transaction of any kind, oldest first. */
    public List<Integer> availableYears(Long accountId) {
        String sql = "SELECT DISTINCT CAST(strftime('%Y', t.date) AS INTEGER) AS year FROM transactions t"
                + (accountId != null ? " WHERE t.account_id = :accountId" : "")
                + " ORDER BY year";
        return jdbc.queryForList(sql, new MapSqlParameterSource("accountId", accountId), Integer.class);
    }

    /** The credit-side mirror of {@link #computeMonthlyTotals}: income received per calendar month. */
    public List<MonthlyTotal> computeMonthlyIncomeTotals(Long accountId, DateRange range, String currency) {
        String sql = "SELECT strftime('%Y-%m', t.date) AS month, ROUND(SUM(" + EFFECTIVE_AMOUNT + "), 2) AS total "
                + INCOME_FILTER + filters(accountId, range, currency)
                + " GROUP BY month ORDER BY month";

        return jdbc.query(sql, params(accountId, range, currency), (rs, rowNum) ->
                new MonthlyTotal(rs.getString("month"), rs.getDouble("total")));
    }

    /**
     * The newest date any income has landed on, for defaulting "which month" the same way
     * {@code BudgetService.resolveMonth} does for budgets — statements land well after the
     * fact, so today's calendar date is the wrong anchor.
     */
    public String latestIncomeDate(Long accountId) {
        String sql = "SELECT MAX(t.date) " + INCOME_FILTER + filters(accountId, DateRange.ALL, null);
        return jdbc.queryForObject(sql, params(accountId, DateRange.ALL, null), String.class);
    }

    /** Projects the next value of a series by least-squares fit. Package-private for testing. */
    static double linearRegressionNext(List<Double> points) {
        int n = points.size();
        if (n == 0) return 0;
        if (n == 1) return points.get(0);

        double meanX = (n - 1) / 2.0;
        double meanY = points.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        double num = 0;
        double den = 0;
        for (int i = 0; i < n; i++) {
            num += (i - meanX) * (points.get(i) - meanY);
            den += (i - meanX) * (i - meanX);
        }
        double slope = den == 0 ? 0 : num / den;
        double intercept = meanY - slope * meanX;
        return Math.max(0, intercept + slope * n);
    }

}
