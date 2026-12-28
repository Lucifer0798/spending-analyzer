import { useEffect, useRef, useState } from "react";
import {
  Bar,
  BarChart,
  CartesianGrid,
  Cell,
  Line,
  LineChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { exportUrl, fetchCategories, fetchPredictions, fetchSummary, refreshPredictions } from "../api";
import type { CategoryTotal, DateRangeValue, MonthlyTotal, PredictionsPayload, SummaryResponse } from "../types";
import { currency } from "../format";
import { ExportLink } from "./ExportLink";
import { AnomaliesCard } from "./AnomaliesCard";
import { BudgetsCard } from "./BudgetsCard";
import { ChallengesCard } from "./ChallengesCard";
import { MonthlySummaryCard } from "./MonthlySummaryCard";
import { BudgetVsIncomeCard } from "./BudgetVsIncomeCard";
import { ComparisonCard } from "./ComparisonCard";
import { TopMerchantsCard } from "./TopMerchantsCard";
import { MoneyFlowCard } from "./MoneyFlowCard";
import { OwedCard } from "./OwedCard";
import { SpendingCalendar } from "./SpendingCalendar";

interface Props {
  accountId: number | null;
  range: DateRangeValue;
  onOpenMerchant: (merchant: string) => void;
  onOpenDay: (date: string) => void;
  onOpenCategory: (category: string) => void;
  /** Scroll to the Challenges card -- read once at mount (an alert opened the Dashboard). */
  showChallenges?: boolean;
  /** Scroll to the Owed to you card -- read once at mount (an owed alert opened the Dashboard). */
  showOwed?: boolean;
  /** Narrows the shared date filter (the monthly summary's "Look at October"). */
  onOpenRange: (range: DateRangeValue) => void;
}

const BLUE = "#2a78d6";
const MUTED = "#898781";
const GRID = "#e1e0d9";

const STATUS = {
  good: "#0ca30c",
  warning: "#fab219",
  serious: "#ec835a",
  critical: "#d03b3b",
};

function trendColor(trend: string) {
  if (trend === "decreasing") return STATUS.good;
  if (trend === "increasing") return STATUS.serious;
  return MUTED;
}

function trendArrow(trend: string) {
  if (trend === "decreasing") return "↓";
  if (trend === "increasing") return "↑";
  return "→";
}

function StatTile({ label, value, sub }: { label: string; value: string; sub?: string }) {
  return (
    <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <p className="text-xs font-medium uppercase tracking-wide text-slate-500">{label}</p>
      <p className="mt-1 text-2xl font-semibold text-slate-900 dark:text-slate-100">{value}</p>
      {sub && <p className="mt-1 text-xs text-slate-500">{sub}</p>}
    </div>
  );
}

function ChartTooltip({
  active,
  payload,
  label,
  currencyCode = "USD",
}: {
  active?: boolean;
  payload?: { value: number; name: string }[];
  label?: string;
  currencyCode?: string;
}) {
  if (!active || !payload?.length) return null;
  return (
    <div className="rounded-md border border-slate-200 bg-white px-3 py-2 text-xs shadow-md dark:border-slate-700 dark:bg-slate-900">
      <p className="font-medium text-slate-700 dark:text-slate-200">{label}</p>
      {payload.map((p, i) => (
        <p key={i} className="text-slate-600 dark:text-slate-400">
          {p.name}: {currency(p.value, 0, currencyCode)}
        </p>
      ))}
    </div>
  );
}

/** The monthly trend line, reused for the single combined view and for each currency's own slice. */
function MonthlyTrendChart({
  data,
  currencyCode,
  exportHref,
}: {
  data: MonthlyTotal[];
  currencyCode: string;
  exportHref?: string;
}) {
  return (
    <div className="mt-8 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <div className="mb-3 flex items-center justify-between">
        <h2 className="text-sm font-semibold text-slate-700 dark:text-slate-300">Monthly spend trend</h2>
        {exportHref && <ExportLink compact href={exportHref} label="Export CSV" />}
      </div>
      <ResponsiveContainer width="100%" height={240}>
        <LineChart data={data}>
          <CartesianGrid stroke={GRID} vertical={false} />
          <XAxis dataKey="month" stroke={MUTED} fontSize={12} tickLine={false} axisLine={{ stroke: GRID }} />
          <YAxis stroke={MUTED} fontSize={12} tickLine={false} axisLine={false} tickFormatter={(v) => `${v}`} />
          <Tooltip content={<ChartTooltip currencyCode={currencyCode} />} />
          <Line type="monotone" dataKey="total" name="Spend" stroke={BLUE} strokeWidth={2} dot={{ r: 4, fill: BLUE }} />
        </LineChart>
      </ResponsiveContainer>
    </div>
  );
}

/** The top-12 category bar chart, reused for the single combined view, each currency's own
 *  slice, and the group rollup below it (same shape, coarser rows). */
function CategoryBarChart({
  title = "Spending by category",
  data,
  currencyCode,
  exportHref,
  exportTitle,
  colorByCategory = {},
  onSelect,
}: {
  title?: string;
  data: CategoryTotal[];
  currencyCode: string;
  exportHref?: string;
  exportTitle?: string;
  /** A category (or group) with no entry here just renders in the chart's default blue. */
  colorByCategory?: Record<string, string>;
  /** Makes each bar open that category's page. Left off for group rollups -- a group isn't a
   *  category -- and never offered for "Uncategorized", which isn't one either. */
  onSelect?: (category: string) => void;
}) {
  // Income and transfers are already excluded server-side via category flags,
  // which also covers user-created categories marked as such.
  const bars = [...data].sort((a, b) => b.total - a.total).slice(0, 12);

  return (
    <div className="mt-8 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <div className="mb-3 flex items-center justify-between">
        <h2 className="text-sm font-semibold text-slate-700 dark:text-slate-300">{title}</h2>
        {exportHref && <ExportLink compact href={exportHref} label="Export CSV" title={exportTitle} />}
      </div>
      <ResponsiveContainer width="100%" height={Math.max(240, bars.length * 32)}>
        <BarChart data={bars} layout="vertical" margin={{ left: 24 }}>
          <CartesianGrid stroke={GRID} horizontal={false} />
          <XAxis type="number" stroke={MUTED} fontSize={12} tickLine={false} axisLine={{ stroke: GRID }} />
          <YAxis type="category" dataKey="category" stroke={MUTED} fontSize={12} width={130} tickLine={false} axisLine={false} />
          <Tooltip content={<ChartTooltip currencyCode={currencyCode} />} />
          <Bar dataKey="total" name="Spend" radius={[0, 4, 4, 0]}>
            {bars.map((b) => {
              const selectable = onSelect && b.category !== "Uncategorized";
              return (
                <Cell
                  key={b.category}
                  fill={colorByCategory[b.category] ?? BLUE}
                  cursor={selectable ? "pointer" : undefined}
                  onClick={selectable ? () => onSelect(b.category) : undefined}
                />
              );
            })}
          </Bar>
        </BarChart>
      </ResponsiveContainer>
      {onSelect && (
        // The chart isn't keyboard-reachable, so the same drill-down is a plain select too.
        <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-xs text-slate-500">
          <span>Click a bar to see that category up close.</span>
          <select
            value=""
            onChange={(e) => e.target.value && onSelect(e.target.value)}
            aria-label="View a category in detail"
            className="rounded border border-slate-300 bg-white px-2 py-1 text-xs dark:border-slate-700 dark:bg-slate-900"
          >
            <option value="">View a category…</option>
            {bars
              .filter((b) => b.category !== "Uncategorized")
              .map((b) => (
                <option key={b.category} value={b.category}>{b.category}</option>
              ))}
          </select>
        </div>
      )}
    </div>
  );
}

/** Rolls category totals up to their group, falling back to a category's own name when it has
 *  none -- same convention the backend's CSV export uses, so both agree on what "grouped" means. */
function groupTotals(categoryTotals: CategoryTotal[], groupByCategory: Record<string, string>): CategoryTotal[] {
  const byGroup = new Map<string, { total: number; count: number }>();
  for (const c of categoryTotals) {
    const group = groupByCategory[c.category] ?? c.category;
    const existing = byGroup.get(group) ?? { total: 0, count: 0 };
    byGroup.set(group, { total: existing.total + c.total, count: existing.count + c.count });
  }
  return Array.from(byGroup, ([category, v]) => ({ category, total: v.total, count: v.count }));
}

export function Dashboard({ accountId, range, onOpenMerchant, onOpenDay, onOpenCategory, showChallenges = false, showOwed = false, onOpenRange }: Props) {
  const [summary, setSummary] = useState<SummaryResponse | null>(null);
  const [predictions, setPredictions] = useState<PredictionsPayload | null>(null);
  const [generatedAt, setGeneratedAt] = useState<string | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  // Why there's no summary to show; the reload count is what "Try again" changes.
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloads, setReloads] = useState(0);
  // Category -> group name, only for categories that actually have one set. Categories don't
  // depend on the account or date filter, so this loads once rather than alongside the summary.
  const [groupByCategory, setGroupByCategory] = useState<Record<string, string>>({});
  // Category -> its chosen color, only for categories that have one set -- anything absent here
  // falls back to the chart's own default color, so this is unchanged for anyone not using it.
  const [colorByCategory, setColorByCategory] = useState<Record<string, string>>({});

  useEffect(() => {
    fetchCategories()
      .then((r) => {
        const groups: Record<string, string> = {};
        const colors: Record<string, string> = {};
        for (const c of r.detailed) {
          if (c.group_name) groups[c.name] = c.group_name;
          if (c.color) colors[c.name] = c.color;
        }
        setGroupByCategory(groups);
        setColorByCategory(colors);
      })
      .catch(() => {}); // Only groups and colors: the charts do without.
  }, []);

  useEffect(() => {
    // Clearing stale data before refetching from the API is synchronizing with an external
    // system, not a value that could instead be derived during render.
    // oxlint-disable-next-line react/set-state-in-effect
    setSummary(null);
    setLoadError(null);
    // An answer for the filters before these can still be on its way, and land after this one's.
    let current = true;
    fetchSummary(accountId, range)
      .then((s) => current && setSummary(s))
      .catch((e) => current && setLoadError(e instanceof Error ? e.message : "The server didn't answer."));
    return () => {
      current = false;
    };
  }, [accountId, range, reloads]);

  // Which account is on screen, for a forecast that arrives after switching to another.
  const shownAccount = useRef(accountId);

  useEffect(() => {
    // The forecast is cached per account, so switching accounts can show a stale one from the
    // previous account for a moment unless it's cleared first — the same reason the summary
    // effect above resets before refetching.
    // oxlint-disable-next-line react/set-state-in-effect
    setPredictions(null);
    setGeneratedAt(null);
    setError(null);
    shownAccount.current = accountId;
    fetchPredictions(accountId)
      .then((r) => {
        if (shownAccount.current !== accountId) return;
        setPredictions(r.predictions);
        setGeneratedAt(r.generatedAt);
      })
      .catch(() => {}); // Reads as "not generated yet", with the button to do it.
  }, [accountId]);

  const handleRefresh = async () => {
    setRefreshing(true);
    setError(null);
    try {
      const r = await refreshPredictions(accountId);
      if (shownAccount.current !== accountId) return;
      setPredictions(r.predictions);
      setGeneratedAt(r.generatedAt);
    } catch (err) {
      if (shownAccount.current !== accountId) return;
      setError(err instanceof Error ? err.message : "Failed to generate predictions.");
    } finally {
      setRefreshing(false);
    }
  };

  if (!summary && loadError) {
    return (
      <div className="px-4 py-10 text-center text-sm text-slate-500">
        <p>Couldn't load the dashboard: {loadError}</p>
        <button
          onClick={() => setReloads((n) => n + 1)}
          className="mt-3 rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700"
        >
          Try again
        </button>
      </div>
    );
  }

  if (!summary) {
    return <div className="px-4 py-10 text-center text-sm text-slate-500">Loading dashboard…</div>;
  }

  const mixedCurrencies = summary.currency === null;
  const hasData = mixedCurrencies
    ? (summary.perCurrency?.length ?? 0) > 0
    : summary.monthlyTotals.length > 0;

  if (!hasData) {
    const filtered = accountId !== null || range.from !== null || range.to !== null;
    return (
      <div className="mx-auto max-w-5xl px-4 py-8">
        <h1 className="mb-6 text-xl font-semibold text-slate-900 dark:text-slate-100">Dashboard</h1>
        <p className="rounded-lg bg-slate-50 p-6 text-center text-sm text-slate-500 dark:bg-slate-900">
          {filtered
            ? "No categorized spending for this account and date range."
            : "No categorized spending yet. Upload a statement to get started."}
        </p>
        {/* These two ignore the filters, and the header's alerts open them -- so they still show
            here, or an owed or challenge alert would open onto nothing. */}
        <OwedCard focus={showOwed} />
        <ChallengesCard accountId={accountId} focus={showChallenges} />
      </div>
    );
  }

  if (summary.currency === null) {
    return (
      <div className="mx-auto max-w-5xl px-4 py-8">
        <h1 className="mb-2 text-xl font-semibold text-slate-900 dark:text-slate-100">Dashboard</h1>
        <p className="mb-6 rounded-lg bg-indigo-50 p-4 text-sm text-indigo-900 dark:bg-indigo-950/30 dark:text-indigo-200">
          These accounts use different currencies, so there's no single combined total — here's
          each currency's spending on its own. Budgets and forecasts need a single account
          selected above.
        </p>

        {summary.perCurrency!.map((breakdown) => {
          const total = breakdown.categoryTotals.reduce((a, b) => a + b.total, 0);
          return (
            <div key={breakdown.currency} className="mb-10">
              <h2 className="mb-3 text-sm font-semibold uppercase tracking-wide text-slate-500">
                {breakdown.currency}
              </h2>
              <StatTile label="Total spend" value={currency(total, 0, breakdown.currency)} />
              <MonthlyTrendChart data={breakdown.monthlyTotals} currencyCode={breakdown.currency} />
              <CategoryBarChart
                data={breakdown.categoryTotals}
                currencyCode={breakdown.currency}
                colorByCategory={colorByCategory}
              />
              {Object.keys(groupByCategory).length > 0 && (
                <CategoryBarChart
                  title="Spending by category group"
                  data={groupTotals(breakdown.categoryTotals, groupByCategory)}
                  currencyCode={breakdown.currency}
                />
              )}
            </div>
          );
        })}

        {/* These are about whatever they're about, not the accounts selected -- and the header's
            alerts open them, so they have to be here too. */}
        <OwedCard focus={showOwed} />
        <ChallengesCard accountId={accountId} focus={showChallenges} />
      </div>
    );
  }

  const cur = summary.currency;
  const totalSpend = summary.monthlyTotals.reduce((a, b) => a + b.total, 0);
  const currentMonth = summary.monthlyTotals[summary.monthlyTotals.length - 1];
  const predictedTotal = predictions?.predictions.reduce((a, b) => a + b.predicted_next_month, 0) ?? null;

  return (
    <div className="mx-auto max-w-5xl px-4 py-8">
      <div className="mb-6 flex items-center justify-between">
        <h1 className="text-xl font-semibold text-slate-900 dark:text-slate-100">Dashboard</h1>
        <button
          onClick={handleRefresh}
          disabled={refreshing}
          className="rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700 disabled:opacity-50"
        >
          {refreshing ? "Generating…" : "Generate predictions"}
        </button>
      </div>

      {/* Renders nothing without spend last month, or once dismissed until the next month ends. */}
      <MonthlySummaryCard accountId={accountId} onOpenRange={onOpenRange} />

      <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
        <StatTile
          label="Total spend"
          value={currency(totalSpend, 0, cur)}
          sub={`${summary.monthlyTotals.length} ${summary.monthlyTotals.length === 1 ? "month" : "months"} of data`}
        />
        <StatTile
          label="Last month"
          value={currency(currentMonth.total, 0, cur)}
          sub={currentMonth.month}
        />
        <StatTile
          label="Predicted next month"
          value={predictedTotal !== null ? currency(predictedTotal, 0, cur) : "—"}
          // Always says "full history" — the forecast doesn't move when the date filter
          // does, and the tile should never look like it silently disagrees with it.
          sub={generatedAt ? `as of ${new Date(generatedAt).toLocaleDateString()} · full history` : "not generated yet"}
        />
      </div>

      {/* Renders nothing unless something is flagged, so the dashboard is unchanged for
          anyone with nothing unusual to see. */}
      <AnomaliesCard accountId={accountId} range={range} />

      {/* Split charges with money still to come back, whatever the date range or account -- a debt
          doesn't stop being owed because it's outside what's on screen. Renders nothing when none. */}
      <OwedCard focus={showOwed} />

      {/* Renders nothing for "all time" or a half-open filter -- there's no defined-length
          period to compare against. */}
      <ComparisonCard accountId={accountId} range={range} />

      {/* Shows every challenge whatever the filters -- each carries its own dates and account. */}
      <ChallengesCard accountId={accountId} focus={showChallenges} />

      {/* Renders nothing until at least one budget is set, so the dashboard is unchanged
          for anyone not using them. */}
      <BudgetsCard accountId={accountId} range={range} colorByCategory={colorByCategory} />

      {/* Renders nothing until there's a monthly budget total to compare against. */}
      <BudgetVsIncomeCard accountId={accountId} range={range} />

      {/* Renders nothing without spend in range, or across mixed currencies. */}
      <TopMerchantsCard accountId={accountId} range={range} onOpenMerchant={onOpenMerchant} />

      {/* Same: nothing without spend in range, or across mixed currencies. */}
      <SpendingCalendar accountId={accountId} range={range} onOpenDay={onOpenDay} />

      <MonthlyTrendChart
        data={summary.monthlyTotals}
        currencyCode={cur}
        exportHref={exportUrl("monthly", { accountId, range })}
      />

      <CategoryBarChart
        data={summary.categoryTotals}
        currencyCode={cur}
        exportHref={exportUrl("categories", { accountId, range })}
        exportTitle="Download every category, not just the top 12 shown"
        colorByCategory={colorByCategory}
        onSelect={onOpenCategory}
      />

      {/* Renders nothing until at least one category has a group set, so the dashboard is
          unchanged for anyone not using them. */}
      {Object.keys(groupByCategory).length > 0 && (
        <CategoryBarChart
          title="Spending by category group"
          data={groupTotals(summary.categoryTotals, groupByCategory)}
          currencyCode={cur}
        />
      )}

      {/* Nothing without income or spending in range. */}
      <MoneyFlowCard accountId={accountId} range={range} colorByCategory={colorByCategory} />

      {error && (
        <div className="mt-6 rounded-lg bg-red-50 p-4 text-sm text-red-700 dark:bg-red-950/40 dark:text-red-300">
          {error}
        </div>
      )}

      {predictions && (
        <>
          <div className="mt-8 rounded-lg bg-indigo-50 p-4 text-sm text-indigo-900 dark:bg-indigo-950/30 dark:text-indigo-200">
            {predictions.summary}
          </div>

          <div className="mt-8">
            <div className="mb-1 flex items-center justify-between">
              <h2 className="text-sm font-semibold text-slate-700 dark:text-slate-300">Next month predictions</h2>
              {/* No filters on this one — there is a single forecast, built from full history. */}
              <ExportLink compact href={exportUrl("predictions", { accountId })} label="Export CSV" />
            </div>
            <p className="mb-3 text-xs text-slate-500">
              Built from this account's full history, not the date range selected above.
            </p>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              {predictions.predictions.map((p) => (
                <div key={p.category} className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-medium text-slate-800 dark:text-slate-200">{p.category}</span>
                    <span className="text-sm font-semibold" style={{ color: trendColor(p.trend) }}>
                      {trendArrow(p.trend)} {currency(p.predicted_next_month, 0, cur)}
                    </span>
                  </div>
                  <p className="mt-1 text-xs text-slate-500">{p.rationale}</p>
                </div>
              ))}
            </div>
          </div>

          <div className="mt-8">
            <div className="mb-3 flex items-center justify-between">
              <h2 className="text-sm font-semibold text-slate-700 dark:text-slate-300">Where you could cut back</h2>
              <ExportLink compact href={exportUrl("recommendations", { accountId })} label="Export CSV" />
            </div>
            <div className="space-y-3">
              {predictions.recommendations.map((r, i) => (
                <div key={i} className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-medium text-slate-800 dark:text-slate-200">{r.category}</span>
                    <span className="text-sm font-semibold" style={{ color: STATUS.good }}>
                      save ~{currency(r.potential_monthly_savings, 0, cur)}/mo
                    </span>
                  </div>
                  <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">{r.insight}</p>
                  <p className="mt-1 text-sm font-medium text-slate-700 dark:text-slate-300">→ {r.suggested_action}</p>
                </div>
              ))}
            </div>
          </div>
        </>
      )}

      {!predictions && (
        <p className="mt-8 text-center text-sm text-slate-500">
          Click "Generate predictions" for a spending forecast and savings suggestions, worked out from your history.
        </p>
      )}
    </div>
  );
}
