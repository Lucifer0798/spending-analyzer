import { useState } from "react";
import type { DateBounds, DateRangeValue } from "../types";
import { PRESETS, presetFor, rangeForPreset, type PresetId } from "../datePresets";
import { todayIso } from "../dates";

interface Props {
  value: DateRangeValue;
  bounds: DateBounds | null;
  onChange: (range: DateRangeValue) => void;
}

export function DateRangePicker({ value, bounds, onChange }: Props) {
  // Only remembers "the user picked Custom… and hasn't typed dates yet". Everything else is
  // derived from `value`, so a range set from elsewhere -- clicking a day on the Dashboard's
  // calendar, say -- shows here as what it is instead of the picker still claiming "All time".
  const [customOpen, setCustomOpen] = useState(false);
  // Today, read once rather than on every render -- it's only the anchor until the data's own
  // latest date arrives, and a render has to give the same answer each time it runs.
  const [today] = useState(todayIso);

  const anchor = bounds?.latest ?? today;

  const preset: PresetId = customOpen ? "custom" : presetFor(value, anchor);
  const showCustom = preset === "custom";

  const handlePreset = (id: PresetId) => {
    if (id === "custom") {
      setCustomOpen(true);
      return;
    }
    setCustomOpen(false);
    onChange(rangeForPreset(id, anchor));
  };

  return (
    <div className="flex flex-wrap items-center gap-2">
      <select
        value={preset}
        onChange={(e) => handlePreset(e.target.value as PresetId)}
        className="rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm dark:border-slate-700 dark:bg-slate-900"
        title="Filter by date"
      >
        {PRESETS.map((p) => (
          <option key={p.id} value={p.id}>
            {p.label}
          </option>
        ))}
      </select>

      {showCustom && (
        <span className="flex items-center gap-1">
          <input
            type="date"
            value={value.from ?? ""}
            min={bounds?.earliest ?? undefined}
            max={bounds?.latest ?? undefined}
            onChange={(e) => onChange({ from: e.target.value || null, to: value.to })}
            className="rounded-md border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
          />
          <span className="text-xs text-slate-500">to</span>
          <input
            type="date"
            value={value.to ?? ""}
            min={value.from ?? bounds?.earliest ?? undefined}
            max={bounds?.latest ?? undefined}
            onChange={(e) => onChange({ from: value.from, to: e.target.value || null })}
            className="rounded-md border border-slate-300 bg-white px-2 py-1 text-sm dark:border-slate-700 dark:bg-slate-900"
          />
        </span>
      )}
    </div>
  );
}
