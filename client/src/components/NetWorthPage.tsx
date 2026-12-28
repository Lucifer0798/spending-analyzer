import { useEffect, useState } from "react";
import { CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from "recharts";
import {
  clearNetWorthTarget,
  deleteAccountBalance,
  exportUrl,
  fetchAccountBalances,
  fetchAccounts,
  fetchNetWorth,
  logAccountBalance,
  setNetWorthTarget,
} from "../api";
import type {
  Account,
  AccountBalance,
  CurrencyNetWorth,
  NetWorthAccount,
  NetWorthForecast,
  NetWorthResponse,
  NetWorthTargetProgress,
} from "../types";
import { accountTypeLabel, currency } from "../format";
import { ExportLink } from "./ExportLink";
import { CashFlowSection } from "./CashFlowSection";
import { dayMonthYear, todayIso } from "../dates";

const BLUE = "#2a78d6";
const MUTED = "#898781";
const GRID = "#e1e0d9";
const GOOD = "#0ca30c";
const SERIOUS = "#d03b3b";

const TONE_CLASS: Record<"positive" | "warning" | "neutral", string> = {
  positive: "text-emerald-600 dark:text-emerald-400",
  warning: "text-amber-600 dark:text-amber-400",
  neutral: "text-slate-500",
};

function ChartTooltip({
  active,
  payload,
  label,
  currencyCode,
}: {
  active?: boolean;
  payload?: { value: number }[];
  label?: string;
  currencyCode: string;
}) {
  if (!active || !payload?.length) return null;
  return (
    <div className="rounded-md border border-slate-200 bg-white px-3 py-2 text-xs shadow-md dark:border-slate-700 dark:bg-slate-900">
      <p className="font-medium text-slate-700 dark:text-slate-200">{label && dayMonthYear(label)}</p>
      <p className="text-slate-600 dark:text-slate-400">{currency(payload[0].value, 0, currencyCode)}</p>
    </div>
  );
}

function NetWorthChart({ data, currencyCode }: { data: { date: string; total: number }[]; currencyCode: string }) {
  if (data.length < 2) return null;
  return (
    <div className="mt-6 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <ResponsiveContainer width="100%" height={220}>
        <LineChart data={data}>
          <CartesianGrid stroke={GRID} vertical={false} />
          <XAxis dataKey="date" stroke={MUTED} fontSize={12} tickFormatter={dayMonthYear} tickLine={false} axisLine={{ stroke: GRID }} />
          <YAxis stroke={MUTED} fontSize={12} tickLine={false} axisLine={false} />
          <Tooltip content={<ChartTooltip currencyCode={currencyCode} />} />
          <Line type="monotone" dataKey="total" stroke={BLUE} strokeWidth={2} dot={{ r: 3, fill: BLUE }} />
        </LineChart>
      </ResponsiveContainer>
    </div>
  );
}

/**
 * A straight-line trend fit through the logged history, evaluated 1/3/6 months out, plus a
 * steadier 3-point moving average alongside it. Unlike a spend forecast, "increasing" is good
 * news here and "decreasing" isn't, so the color/arrow polarity is the opposite of Dashboard's
 * own trend styling for that reason -- not reused from there.
 */
function NetWorthForecastCard({ forecast, currencyCode }: { forecast: NetWorthForecast; currencyCode: string }) {
  const color = forecast.trend === "increasing" ? GOOD : forecast.trend === "decreasing" ? SERIOUS : MUTED;
  const arrow = forecast.trend === "increasing" ? "↑" : forecast.trend === "decreasing" ? "↓" : "→";

  return (
    <div className="mt-4 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <div className="flex items-center justify-between">
        <p className="text-xs font-medium uppercase tracking-wide text-slate-500">Projected, from the trend so far</p>
        <span className="text-sm font-semibold capitalize" style={{ color }}>
          {arrow} {forecast.trend}
        </span>
      </div>
      <div className="mt-3 grid grid-cols-3 gap-3 text-center">
        <div>
          <p className="text-xs text-slate-500">1 month</p>
          <p className="mt-1 text-sm font-semibold text-slate-800 dark:text-slate-200">
            {currency(forecast.in_1_month, 0, currencyCode)}
          </p>
        </div>
        <div>
          <p className="text-xs text-slate-500">3 months</p>
          <p className="mt-1 text-sm font-semibold text-slate-800 dark:text-slate-200">
            {currency(forecast.in_3_months, 0, currencyCode)}
          </p>
        </div>
        <div>
          <p className="text-xs text-slate-500">6 months</p>
          <p className="mt-1 text-sm font-semibold text-slate-800 dark:text-slate-200">
            {currency(forecast.in_6_months, 0, currencyCode)}
          </p>
        </div>
      </div>
      <p className="mt-3 text-xs text-slate-500">
        A straight line through your logged history — not a promise, just where it's pointed.
        Recent average: {currency(forecast.moving_average, 0, currencyCode)}.
      </p>
    </div>
  );
}

/**
 * Nothing to say once a target is achieved (its own badge covers that) -- mirrors the wording
 * {@code paceMessage} on the Goals page uses for the same three-way split, though there's no
 * $/month pace figure to quote here the way a goal's logged contributions give it.
 */
function targetMessage(target: NetWorthTargetProgress): { text: string; tone: "positive" | "warning" | "neutral" } | null {
  if (target.achieved) return null;

  if (!target.projected_date) {
    return { text: "The current trend isn't heading toward this target.", tone: "warning" };
  }

  const projected = dayMonthYear(target.projected_date);
  if (target.target_date) {
    const onTrack = target.projected_date <= target.target_date;
    return onTrack
      ? { text: `On track — projected to reach it around ${projected}`, tone: "positive" }
      : { text: `Behind pace — not projected until ${projected}`, tone: "warning" };
  }

  return { text: `At this rate, you'd reach it around ${projected}`, tone: "neutral" };
}

function NetWorthTargetCard({
  target,
  currencyCode,
  onChanged,
}: {
  target: NetWorthTargetProgress | null;
  currencyCode: string;
  onChanged: () => void;
}) {
  const [editing, setEditing] = useState(false);
  const [amount, setAmount] = useState(target ? String(target.target_amount) : "");
  const [date, setDate] = useState(target?.target_date ?? "");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const startEdit = () => {
    setAmount(target ? String(target.target_amount) : "");
    setDate(target?.target_date ?? "");
    setError(null);
    setEditing(true);
  };

  const submit = async () => {
    const parsed = Number(amount);
    if (!amount.trim() || !Number.isFinite(parsed) || parsed <= 0) return;

    setBusy(true);
    setError(null);
    try {
      await setNetWorthTarget(parsed, currencyCode, date || undefined);
      setEditing(false);
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to set target.");
    } finally {
      setBusy(false);
    }
  };

  const clear = async () => {
    if (!confirm("Clear this target?")) return;
    setError(null);
    try {
      await clearNetWorthTarget();
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Couldn't clear the target.");
    }
  };

  if (!target && !editing) {
    return (
      <div className="mt-4 rounded-lg border border-dashed border-slate-300 p-3 text-center dark:border-slate-700">
        <button onClick={startEdit} className="text-sm font-medium text-indigo-600 hover:underline dark:text-indigo-400">
          + Set a net worth target
        </button>
      </div>
    );
  }

  const message = target ? targetMessage(target) : null;

  return (
    <div className="mt-4 rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      {error && <p className="mb-2 text-xs text-red-600 dark:text-red-400">{error}</p>}
      {editing ? (
        <div className="flex flex-wrap items-center gap-2">
          <input
            type="number"
            min="0"
            step="100"
            value={amount}
            onChange={(e) => setAmount(e.target.value)}
            placeholder="Target amount"
            className="w-32 rounded border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
          />
          <input
            type="date"
            value={date}
            onChange={(e) => setDate(e.target.value)}
            className="rounded border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
          />
          <button
            disabled={busy || !amount.trim()}
            onClick={submit}
            className="rounded px-3 py-1 text-sm font-medium text-indigo-600 hover:bg-indigo-50 disabled:opacity-40 dark:text-indigo-400 dark:hover:bg-indigo-950/40"
          >
            Save
          </button>
          <button onClick={() => setEditing(false)} className="text-xs text-slate-500 hover:underline">
            Cancel
          </button>
        </div>
      ) : (
        target && (
          <>
            <div className="flex items-center justify-between">
              <p className="text-xs font-medium uppercase tracking-wide text-slate-500">
                Target: {currency(target.target_amount, 0, currencyCode)}
                {target.target_date && ` by ${dayMonthYear(target.target_date)}`}
              </p>
              {target.achieved && (
                <span className="rounded bg-emerald-100 px-1.5 py-0.5 text-[10px] font-medium uppercase text-emerald-800 dark:bg-emerald-950/50 dark:text-emerald-300">
                  Achieved
                </span>
              )}
            </div>
            {message && <p className={`mt-1 text-sm ${TONE_CLASS[message.tone]}`}>{message.text}</p>}
            <div className="mt-2 flex gap-3">
              <button onClick={startEdit} className="text-xs text-indigo-600 hover:underline dark:text-indigo-400">
                Edit
              </button>
              <button onClick={clear} className="text-xs text-slate-400 hover:text-red-600">
                Clear
              </button>
            </div>
          </>
        )
      )}
    </div>
  );
}

function BalanceHistory({
  accountId,
  currencyCode,
  refreshKey,
  onChanged,
}: {
  accountId: number;
  currencyCode: string;
  /** Changes whenever the page's figures were reloaded, so a balance just logged shows here as well. */
  refreshKey: unknown;
  onChanged: () => void;
}) {
  const [history, setHistory] = useState<AccountBalance[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    fetchAccountBalances(accountId).then(setHistory).catch(() => setHistory([]));
  }, [accountId, refreshKey]);

  if (!history) return <p className="mt-2 text-xs text-slate-500">Loading…</p>;
  if (history.length === 0) return <p className="mt-2 text-xs text-slate-500">Nothing logged yet.</p>;

  return (
    <ul className="mt-2 space-y-1">
      {error && <li className="text-xs text-red-600 dark:text-red-400">{error}</li>}
      {history.map((b) => (
        <li key={b.id} className="flex items-center justify-between gap-2 text-xs">
          <span className="text-slate-600 dark:text-slate-400">{dayMonthYear(b.date)}</span>
          <span className="flex items-center gap-2">
            <span className="text-slate-800 dark:text-slate-200">{currency(b.balance, 0, currencyCode)}</span>
            <button
              onClick={() =>
                deleteAccountBalance(accountId, b.id)
                  .then(() => {
                    setError(null);
                    setHistory((h) => h?.filter((x) => x.id !== b.id) ?? null);
                    onChanged();
                  })
                  .catch((e) => setError(e instanceof Error ? e.message : "Couldn't remove that entry."))
              }
              className="text-slate-400 hover:text-red-600"
              title="Remove this entry"
            >
              ×
            </button>
          </span>
        </li>
      ))}
    </ul>
  );
}

function AccountBalanceCard({
  account,
  netWorthAccount,
  onChanged,
}: {
  account: Account;
  netWorthAccount: NetWorthAccount | undefined;
  onChanged: () => void;
}) {
  const [showForm, setShowForm] = useState(false);
  const [showHistory, setShowHistory] = useState(false);
  const [amount, setAmount] = useState("");
  const [date, setDate] = useState(todayIso());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  // A credit card's balance is a bill, not a holding -- asking "how much do you owe" and
  // negating it ourselves means nobody has to remember to type a minus sign.
  const isCreditCard = account.type === "credit_card";

  const submit = async () => {
    const parsed = Number(amount);
    if (!amount.trim() || !Number.isFinite(parsed)) return;

    setBusy(true);
    setError(null);
    try {
      await logAccountBalance(account.id, date, isCreditCard ? -Math.abs(parsed) : parsed);
      setAmount("");
      setShowForm(false);
      setShowHistory(true);
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to log balance.");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
      <div className="flex items-start justify-between gap-2">
        <div>
          <h3 className="font-medium text-slate-800 dark:text-slate-200">{account.name}</h3>
          <p className="text-xs text-slate-500">{accountTypeLabel(account.type)}</p>
        </div>
        {netWorthAccount ? (
          <div className="text-right">
            <p className="font-semibold text-slate-800 dark:text-slate-200">
              {currency(netWorthAccount.balance, 0, account.currency)}
            </p>
            <p className="text-xs text-slate-500">as of {dayMonthYear(netWorthAccount.asOfDate)}</p>
          </div>
        ) : (
          <p className="text-xs text-slate-500">No balance logged</p>
        )}
      </div>

      <div className="mt-3 flex flex-wrap items-center gap-2">
        <button
          onClick={() => setShowForm((s) => !s)}
          className="rounded-md bg-indigo-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-indigo-700"
        >
          Log balance
        </button>
        <button
          onClick={() => setShowHistory((s) => !s)}
          className="rounded-md px-3 py-1.5 text-xs font-medium text-slate-600 hover:bg-slate-100 dark:text-slate-400 dark:hover:bg-slate-800"
        >
          {showHistory ? "Hide" : "Show"} history
        </button>
      </div>

      {showForm && (
        <div className="mt-3 rounded-md border border-dashed border-slate-300 p-3 dark:border-slate-700">
          {error && <p className="mb-2 text-xs text-red-600 dark:text-red-400">{error}</p>}
          <div className="flex flex-wrap items-center gap-2">
            <input
              type="date"
              value={date}
              onChange={(e) => setDate(e.target.value)}
              className="rounded border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
            />
            <input
              type="number"
              step="0.01"
              value={amount}
              onChange={(e) => setAmount(e.target.value)}
              placeholder={isCreditCard ? "Amount owed" : "Balance"}
              className="w-32 rounded border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
            />
            <button
              disabled={busy || !amount.trim()}
              onClick={submit}
              className="rounded px-3 py-1 text-sm font-medium text-indigo-600 hover:bg-indigo-50 disabled:opacity-40 dark:text-indigo-400 dark:hover:bg-indigo-950/40"
            >
              Save
            </button>
          </div>
          {isCreditCard && (
            <p className="mt-1 text-xs text-slate-500">
              Enter what you owe as a positive number — it's recorded as a negative balance.
            </p>
          )}
        </div>
      )}

      {showHistory && (
        <BalanceHistory
          accountId={account.id}
          currencyCode={account.currency}
          refreshKey={netWorthAccount}
          onChanged={onChanged}
        />
      )}
    </div>
  );
}

function CurrencySection({ data, onChanged }: { data: CurrencyNetWorth; onChanged: () => void }) {
  return (
    <div className="mb-8">
      <h2 className="mb-3 text-sm font-semibold uppercase tracking-wide text-slate-500">{data.currency}</h2>
      <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
        <p className="text-xs font-medium uppercase tracking-wide text-slate-500">Net worth</p>
        <p className="mt-1 text-2xl font-semibold text-slate-900 dark:text-slate-100">
          {currency(data.total, 0, data.currency)}
        </p>
      </div>
      <NetWorthChart data={data.history} currencyCode={data.currency} />
      {data.forecast && <NetWorthForecastCard forecast={data.forecast} currencyCode={data.currency} />}
      <NetWorthTargetCard target={data.target} currencyCode={data.currency} onChanged={onChanged} />
    </div>
  );
}

/** `showCashFlow` scrolls to the forecast once it loads -- read once at mount, like the other page hand-offs. */
export function NetWorthPage({ showCashFlow = false }: { showCashFlow?: boolean }) {
  const [netWorth, setNetWorth] = useState<NetWorthResponse | null>(null);
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [error, setError] = useState<string | null>(null);

  const load = () => {
    fetchNetWorth()
      .then(setNetWorth)
      .catch((e) => setError(e instanceof Error ? e.message : "Failed to load net worth."));
    fetchAccounts().then((r) => setAccounts(r.accounts)).catch(() => {});
  };

  useEffect(load, []);

  if (!netWorth) {
    return (
      <div className="px-4 py-10 text-center text-sm text-slate-500">
        {error ? (
          <>
            <p>Couldn't load your net worth: {error}</p>
            <button
              onClick={() => {
                setError(null);
                load();
              }}
              className="mt-3 rounded-md bg-indigo-600 px-4 py-2 text-sm font-medium text-white hover:bg-indigo-700"
            >
              Try again
            </button>
          </>
        ) : (
          "Loading…"
        )}
      </div>
    );
  }

  const mixedCurrencies = netWorth.currency === null;
  const netWorthAccounts = mixedCurrencies
    ? (netWorth.perCurrency ?? []).flatMap((c) => c.accounts)
    : netWorth.accounts;

  // Anything logged at all -- across currencies too -- means there's something to download.
  const hasHistory = netWorth.history.length > 0 || (netWorth.perCurrency ?? []).some((c) => c.history.length > 0);

  return (
    <div className="mx-auto max-w-4xl px-4 py-8">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h1 className="text-xl font-semibold text-slate-900 dark:text-slate-100">Net worth</h1>
        <div className="flex flex-wrap items-center gap-3">
          <ExportLink
            compact
            href={exportUrl("net-worth")}
            label="Export history CSV"
            disabled={!hasHistory}
            title="Log a balance first"
          />
          <ExportLink
            compact
            href={exportUrl("balances")}
            label="Export balances CSV"
            disabled={!hasHistory}
            title="Log a balance first"
          />
        </div>
      </div>
      <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">
        Log each account's balance whenever you check it — this app tracks categorized spending,
        not live balances, so there's no automatic way to know what an account currently holds.
        Archived accounts are left out.
      </p>

      {error && (
        <div className="mt-4 rounded-lg bg-red-50 p-3 text-sm text-red-700 dark:bg-red-950/40 dark:text-red-300">
          {error}
        </div>
      )}

      {netWorth.currency === null ? (
        <div className="mt-6">
          <p className="mb-6 rounded-lg bg-indigo-50 p-4 text-sm text-indigo-900 dark:bg-indigo-950/30 dark:text-indigo-200">
            These accounts use different currencies, so there's no single combined net worth —
            here's each currency's total on its own.
          </p>
          {(netWorth.perCurrency ?? []).map((c) => (
            <CurrencySection key={c.currency} data={c} onChanged={load} />
          ))}
        </div>
      ) : (
        <div className="mt-6">
          <div className="rounded-lg border border-slate-200 bg-white p-4 dark:border-slate-800 dark:bg-slate-900">
            <p className="text-xs font-medium uppercase tracking-wide text-slate-500">Net worth</p>
            <p className="mt-1 text-2xl font-semibold text-slate-900 dark:text-slate-100">
              {currency(netWorth.total, 0, netWorth.currency)}
            </p>
          </div>
          <NetWorthChart data={netWorth.history} currencyCode={netWorth.currency} />
          {netWorth.forecast && <NetWorthForecastCard forecast={netWorth.forecast} currencyCode={netWorth.currency} />}
          <NetWorthTargetCard target={netWorth.target} currencyCode={netWorth.currency} onChanged={load} />
        </div>
      )}

      {accounts.length === 0 ? (
        <p className="mt-8 rounded-lg bg-slate-50 p-6 text-center text-sm text-slate-500 dark:bg-slate-900">
          No accounts yet. Add one from Manage to start tracking its balance.
        </p>
      ) : (
        <div className="mt-8 grid grid-cols-1 gap-4 sm:grid-cols-2">
          {accounts.map((a) => (
            <AccountBalanceCard
              key={a.id}
              account={a}
              netWorthAccount={netWorthAccounts.find((nw) => nw.accountId === a.id)}
              onChanged={load}
            />
          ))}
        </div>
      )}

      {/* netWorth is refetched whenever a balance is logged or removed, so the forecast follows. */}
      <CashFlowSection refreshKey={netWorth} scrollIntoView={showCashFlow} />
    </div>
  );
}
