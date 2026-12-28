import { useEffect, useState } from "react";
import { fetchRepayments, undoRepayments } from "../api";
import type { RecordedRepayment } from "../types";
import { currencyPrecise } from "../format";
import { dayMonthYear } from "../dates";

/** Collapsed past this many, so a long history doesn't swamp the Manage page. */
const PREVIEW = 5;

/**
 * Every payment recorded as money paid back on a split, with undo. The Dashboard's Owed card drops a
 * split once it's settled and can only undo what was just done there; this is where to find an older
 * one and take it back. A payment that covered several splits is one entry, undone whole.
 */
export function RepaymentsSection({ refreshKey, onChanged }: { refreshKey: unknown; onChanged: () => void }) {
  const [repayments, setRepayments] = useState<RecordedRepayment[] | null>(null);
  const [showAll, setShowAll] = useState(false);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const load = () => {
    fetchRepayments()
      .then((r) => setRepayments(r.repayments))
      .catch(() => setError("Couldn't load repayments."));
  };

  // Follows the page's reloads: undoing something in History, or a restore, changes this list too.
  useEffect(load, [refreshKey]);

  const undo = async (r: RecordedRepayment) => {
    setBusyId(r.ids[0]);
    setError(null);
    setNotice(null);
    try {
      await undoRepayments(r.ids);
      const owed = r.parts.filter((p) => p.charge.split_share !== null).map((p) => `"${p.charge.description}"`);
      setNotice(
        `Taken back${owed.length > 0 ? ` — owed again on ${owed.join(" and ")}` : ""}` +
          `${r.credit ? `, and "${r.credit.description}" counts as it's filed again` : ""}.`
      );
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Undo failed.");
    } finally {
      setBusyId(null);
    }
  };

  const shown = showAll ? repayments : repayments?.slice(0, PREVIEW);

  return (
    <section className="mt-10">
      <h2 className="text-sm font-semibold uppercase tracking-wide text-slate-500">Repayments</h2>
      <p className="mt-1 text-sm text-slate-600 dark:text-slate-400">
        Money paid back to you on split charges, recorded on the Dashboard's Owed to you card. Undo one recorded by
        mistake and the split is owed again.
      </p>

      {error && <p className="mt-2 text-sm text-red-600 dark:text-red-400">{error}</p>}
      {notice && <p className="mt-2 text-sm text-emerald-700 dark:text-emerald-400">{notice}</p>}

      {repayments !== null && repayments.length === 0 && (
        <p className="mt-3 text-sm text-slate-500">Nothing recorded yet.</p>
      )}
      {shown && shown.length > 0 && (
        <ul className="mt-3 divide-y divide-slate-100 overflow-hidden rounded-lg border border-slate-200 bg-white dark:divide-slate-800 dark:border-slate-800 dark:bg-slate-950">
          {shown.map((r) => {
            const cur = r.parts[0]?.charge.account_currency ?? r.credit?.account_currency ?? "USD";
            const amount = currencyPrecise(r.amount, cur);
            return (
              <li key={r.ids[0]} className="flex flex-wrap items-center justify-between gap-3 px-4 py-2.5">
                <div className="min-w-0 grow basis-48">
                  <p className="text-sm text-slate-900 dark:text-slate-100">
                    <span className="font-semibold tabular-nums">{amount}</span>
                    <span className="text-xs text-slate-500">
                      {" "}
                      · {dayMonthYear(r.repaidOn)} · {r.credit ? r.credit.description : "recorded by hand"}
                    </span>
                  </p>
                  <ul>
                    {r.parts.map((p) => (
                      <li key={p.charge.id} className="text-xs text-slate-600 dark:text-slate-400">
                        {r.parts.length > 1 && `${currencyPrecise(p.amount, cur)} `}toward {p.charge.description},{" "}
                        {dayMonthYear(p.charge.date)}
                        {p.charge.split_note && ` · ${p.charge.split_note}`}
                        {p.charge.split_share === null && " · no longer split, so it doesn't count"}
                      </li>
                    ))}
                  </ul>
                </div>
                <button
                  disabled={busyId !== null}
                  onClick={() => undo(r)}
                  aria-label={`Undo the ${amount} repayment of ${dayMonthYear(r.repaidOn)}`}
                  className="rounded px-2 py-1 text-xs text-slate-500 hover:bg-slate-100 hover:text-slate-800 disabled:opacity-40 dark:hover:bg-slate-800 dark:hover:text-slate-200"
                >
                  {busyId === r.ids[0] ? "Working…" : "Undo"}
                </button>
              </li>
            );
          })}
        </ul>
      )}
      {repayments && repayments.length > PREVIEW && (
        <button onClick={() => setShowAll((s) => !s)} className="mt-1 text-xs text-indigo-600 hover:underline dark:text-indigo-400">
          {showAll ? "Show fewer" : `Show all ${repayments.length}`}
        </button>
      )}
    </section>
  );
}
