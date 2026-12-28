import type { DateRangeValue } from "./types";
import { ALL_TIME } from "./types";
import { isoDate } from "./dates";

export type PresetId = "all" | "3m" | "6m" | "12m" | "year" | "custom";

export const PRESETS: { id: PresetId; label: string }[] = [
  { id: "all", label: "All time" },
  { id: "3m", label: "Last 3 months" },
  { id: "6m", label: "Last 6 months" },
  { id: "12m", label: "Last 12 months" },
  { id: "year", label: "This year" },
  { id: "custom", label: "Custom…" },
];

/**
 * Presets are anchored to the most recent transaction rather than today's date.
 * Statements are usually imported after the fact, so "last 3 months" measured from
 * today would show nothing at all for data that ends a few months back.
 */
export function rangeForPreset(preset: PresetId, anchorDate: string): DateRangeValue {
  const anchor = new Date(`${anchorDate}T00:00:00Z`);

  // Counted from the 1st: stepping back from the 31st lands on a day a shorter month doesn't have,
  // which JavaScript turns into the month after.
  const monthsBack = (months: number): DateRangeValue => ({
    from: isoDate(new Date(Date.UTC(anchor.getUTCFullYear(), anchor.getUTCMonth() - months + 1, 1))),
    to: anchorDate,
    preset,
  });

  switch (preset) {
    case "3m":
      return monthsBack(3);
    case "6m":
      return monthsBack(6);
    case "12m":
      return monthsBack(12);
    case "year":
      return { from: `${anchor.getUTCFullYear()}-01-01`, to: anchorDate, preset };
    default:
      return ALL_TIME;
  }
}

/**
 * The preset `value` is, counted back from `anchorDate`; "custom" when the dates aren't any of them. Two
 * can be the same dates -- in December, "This year" is also the last 12 months -- so the one that was
 * picked goes first.
 */
export function presetFor(value: DateRangeValue, anchorDate: string): PresetId {
  const isIt = (preset: PresetId) => {
    const range = rangeForPreset(preset, anchorDate);
    return range.from === value.from && range.to === value.to;
  };
  if (value.preset && isIt(value.preset)) return value.preset;
  return PRESETS.find((p) => p.id !== "custom" && isIt(p.id))?.id ?? "custom";
}

/**
 * `value` once the newest transaction has moved from one day to another -- a statement imported, the
 * last one deleted, another account picked. A preset follows it: "Last 3 months" left ending on the
 * old day would hide exactly the transactions just imported. Dates picked by hand stay as they are.
 */
export function followAnchor(value: DateRangeValue, from: string, to: string): DateRangeValue {
  const preset = presetFor(value, from);
  return from === to || preset === "custom" || preset === "all" ? value : rangeForPreset(preset, to);
}
