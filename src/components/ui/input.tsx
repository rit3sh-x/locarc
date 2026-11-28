import { cn } from "cn";
import { type ComponentProps, useState } from "react";

export function Input({ className, ...props }: ComponentProps<"input">) {
  return (
    <input
      className={cn(
        "h-9 w-full rounded-md border border-line bg-surface px-2.5 text-ink placeholder:text-muted disabled:opacity-60",
        className,
      )}
      {...props}
    />
  );
}

/** An empty or half-typed field ("-") reports `empty`: 0, or null where the value may be blank. */
type Reported =
  | { empty?: number; onValue: (value: number) => void }
  | { empty: null; onValue: (value: number | null) => void };

type NumberInputProps = Omit<
  ComponentProps<"input">,
  "type" | "value" | "defaultValue" | "onChange"
> &
  Reported & {
    value: number | null;
    /**
     * Multiplies what is typed, to a whole number: 1e6 for a field in MHz that holds Hz
     * (2064.213 × 1e6 is 2064213000.0000002).
     */
    scale?: number;
  };

/**
 * A number field that keeps the text as typed. Fed the parsed number back on every keystroke,
 * React rewrites the field mid-entry: "433.0" becomes "433" (so 433.05 ends as 4335), and a lone
 * "-" becomes "0" (so -2.5 ends as 2.5). The text is replaced only when `value` changes to
 * something other than what was typed here: a reset, a preset, a click on the map.
 */
export function NumberInput({ value, scale = 1, empty = 0, onValue, ...props }: NumberInputProps) {
  const [typed, setTyped] = useState<{ text: string; value: number | null } | null>(null);
  const text =
    typed && Object.is(typed.value, value)
      ? typed.text
      : value === null
        ? ""
        : String(Number((value / scale).toPrecision(12)));
  return (
    <Input
      type="number"
      value={text}
      onChange={(e) => {
        const typedValue = Number(e.target.value) * scale;
        const next =
          e.target.value === "" ? empty : scale === 1 ? typedValue : Math.round(typedValue);
        setTyped({ text: e.target.value, value: next });
        (onValue as (value: number | null) => void)(next);
      }}
      {...props}
    />
  );
}

export function Label({ className, ...props }: ComponentProps<"label">) {
  // biome-ignore lint/a11y/noLabelWithoutControl: callers nest the control or pass htmlFor
  return <label className={cn("grid gap-1 text-sm font-medium", className)} {...props} />;
}
