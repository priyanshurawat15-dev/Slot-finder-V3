import { useState } from "react";
import { SelectField } from "./SelectField";
import type { PeriodPreset } from "../lib/types";

interface HourSlotSelectProps {
  start: string;
  end: string;
  presets?: PeriodPreset[];
  onChange(start: string, end: string): void;
}

export const STANDARD_PERIOD_PRESETS: PeriodPreset[] = [
  { label: "P1", start_time: "08:00", end_time: "08:55" },
  { label: "P2", start_time: "08:55", end_time: "09:50" },
  { label: "P3", start_time: "10:10", end_time: "11:05" },
  { label: "P4", start_time: "11:05", end_time: "12:00" },
  { label: "P5", start_time: "12:00", end_time: "12:55" },
  { label: "P6", start_time: "12:55", end_time: "13:50" },
  { label: "P7", start_time: "14:10", end_time: "15:05" },
  { label: "P8", start_time: "15:05", end_time: "16:00" },
  { label: "P9", start_time: "16:00", end_time: "16:55" },
  { label: "P10", start_time: "16:55", end_time: "17:50" },
];

export function HourSlotSelect({
  start,
  end,
  presets,
  onChange,
}: HourSlotSelectProps) {
  const effectivePresets =
    presets && presets.length > 0 ? presets : STANDARD_PERIOD_PRESETS;
  const seen = new Set<string>();
  const presetOptions = effectivePresets
    .filter((p) => {
      const key = `${p.start_time}-${p.end_time}`;
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    })
    .map((p) => ({
      value: `${p.start_time}-${p.end_time}`,
      label: `${p.start_time}–${p.end_time} (${p.label})`,
    }));

  const selectedKey = start && end ? `${start}-${end}` : "";
  const isPreset = presetOptions.some((slot) => slot.value === selectedKey);
  const [customMode, setCustomMode] = useState(Boolean(selectedKey && !isPreset));
  const showCustom = customMode || Boolean(selectedKey && !isPreset);

  const options = [
    ...presetOptions,
    { value: "__CUSTOM__", label: "Custom time range…" },
  ];

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: "0.4rem" }}>
      <label>
        Time slot
        <SelectField
          aria-label="Time slot"
          required
          value={showCustom ? "__CUSTOM__" : selectedKey}
          onValueChange={(value) => {
            if (value === "__CUSTOM__") {
              setCustomMode(true);
              return;
            }
            setCustomMode(false);
            const [from, until] = value.split("-");
            if (from && until) {
              onChange(from, until);
            }
          }}
          options={options}
        />
      </label>
      {showCustom && (
        <div style={{ display: "flex", gap: "0.5rem", flexWrap: "wrap" }}>
          <label style={{ fontSize: "12px", flex: "1 1 6rem" }}>
            From
            <input
              aria-label="Custom start time"
              type="time"
              required
              value={start}
              onChange={(e) => onChange(e.target.value, end)}
            />
          </label>
          <label style={{ fontSize: "12px", flex: "1 1 6rem" }}>
            Until
            <input
              aria-label="Custom end time"
              type="time"
              required
              value={end}
              onChange={(e) => onChange(start, e.target.value)}
            />
          </label>
        </div>
      )}
    </div>
  );
}
