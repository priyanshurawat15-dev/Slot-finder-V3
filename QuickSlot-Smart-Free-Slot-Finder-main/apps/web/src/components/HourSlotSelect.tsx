import { SelectField } from "./SelectField";
import type { PeriodPreset } from "../lib/types";

interface HourSlotSelectProps {
  start: string;
  end: string;
  presets?: PeriodPreset[];
  onChange(start: string, end: string): void;
}

const DEFAULT_KNOWN_PRESETS: Record<string, string> = {
  "08:00-08:55": "08:00–08:55 (P1)",
  "08:55-09:50": "08:55–09:50 (P2)",
  "10:10-11:05": "10:10–11:05 (P3)",
  "11:05-12:00": "11:05–12:00 (P4)",
  "12:00-12:55": "12:00–12:55 (P5)",
  "12:55-13:50": "12:55–13:50 (P6)",
  "14:10-16:00": "14:10–16:00 (Lab Block)",
  "16:00-17:50": "16:00–17:50 (Evening Block)",
};

export function HourSlotSelect({
  start,
  end,
  presets,
  onChange,
}: HourSlotSelectProps) {
  const knownByKey: Record<string, string> = { ...DEFAULT_KNOWN_PRESETS };
  if (presets) {
    for (const p of presets) {
      knownByKey[`${p.start_time}-${p.end_time}`] =
        `${p.start_time}–${p.end_time} (${p.label})`;
    }
  }

  // 12 Standard hourly slots: 08:00-09:00 through 19:00-20:00
  const standardSlots = Array.from({ length: 12 }, (_, index) => {
    const hour = index + 8;
    const from = `${String(hour).padStart(2, "0")}:00`;
    const until = `${String(hour + 1).padStart(2, "0")}:00`;
    const key = `${from}-${until}`;
    return {
      value: key,
      label:
        knownByKey[key] ||
        `${String(hour).padStart(2, "0")}:00–${String(hour + 1).padStart(2, "0")}:00`,
    };
  });

  const options = [...standardSlots];
  if (presets) {
    for (const p of presets) {
      const key = `${p.start_time}-${p.end_time}`;
      if (!options.some((o) => o.value === key)) {
        options.unshift({
          value: key,
          label: `${p.start_time}–${p.end_time} (${p.label})`,
        });
      }
    }
  }

  const selectedKey = start && end ? `${start}-${end}` : "";
  const isPresent = options.some((slot) => slot.value === selectedKey);

  // If a custom slot is selected, add it so the dropdown is never blank
  if (selectedKey && !isPresent) {
    const presetLabel = knownByKey[selectedKey];
    const customLabel = presetLabel || `Custom: ${start}–${end}`;
    options.unshift({
      value: selectedKey,
      label: customLabel,
    });
  }

  return (
    <label>
      Time slot
      <SelectField
        aria-label="Time slot"
        required
        value={selectedKey}
        onValueChange={(value) => {
          const [from, until] = value.split("-");
          if (from && until) {
            onChange(from, until);
          }
        }}
        options={options}
      />
    </label>
  );
}
