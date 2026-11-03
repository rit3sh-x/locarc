import { cn } from "cn";
import { FREE_PLAN } from "@/convex/lib/usage";
import { clock } from "../lib/time";
import { count, pct, useUsage } from "../lib/usage";
import { Popover, PopoverContent, PopoverTrigger } from "./ui/popover";

const bytes = (b: number) => (b >= 1e6 ? `${Math.round(b / 1e6)} MB` : `${Math.round(b / 1e3)} KB`);
/** This month against the Free plan, from Convex's figures when it has them; warns at 80%. */
export function UsageMeter() {
  const usage = useUsage();
  if (!usage) return null;
  const { actual } = usage;
  const rows = [
    {
      label: "Function calls",
      value: `${count(usage.calls)} of ${count(FREE_PLAN.calls)}`,
      soFar: actual && `${count(actual.calls)} so far`,
      pct: usage.pct.calls,
    },
    {
      label: "Database I/O",
      value: `${bytes(usage.ioBytes)} of 1 GB`,
      soFar: actual && `${bytes(actual.ioBytes)} so far`,
      pct: usage.pct.io,
    },
    ...(actual
      ? [
          {
            label: "Data egress",
            value: `${bytes(actual.egressBytes)} of 1 GB`,
            soFar: "so far, mostly APK downloads",
            pct: usage.pct.egress,
          },
        ]
      : []),
    {
      label: "Storage",
      value: `${bytes(usage.storageBytes)} of 0.5 GB`,
      soFar: actual && "estimated",
      pct: usage.pct.storage,
    },
  ];
  return (
    <Popover>
      <PopoverTrigger
        aria-label={`Projected usage ${pct(usage.worst)} of the Free plan`}
        data-testid="usage-meter"
        className={cn(
          "hidden h-8 items-center gap-1.5 rounded-md border px-2.5 text-sm hover:bg-surface-2 sm:flex",
          usage.warn ? "border-warn/50 text-warn" : "border-line",
        )}
      >
        Usage <span className="num">{pct(usage.worst)}</span>
      </PopoverTrigger>
      <PopoverContent align="end">
        <div className="grid gap-3">
          <p className="font-medium">This month, projected</p>
          {rows.map((r) => (
            <div key={r.label} className="grid gap-1">
              <div className="flex justify-between text-sm">
                <span>{r.label}</span>
                <span className="num">{r.value}</span>
              </div>
              <div className="h-1.5 rounded bg-surface-2">
                <div
                  className={cn("h-full rounded", r.pct >= 0.8 ? "bg-warn" : "bg-accent")}
                  style={{ width: `${Math.min(100, r.pct * 100)}%` }}
                />
              </div>
              {r.soFar && <span className="text-xs text-muted">{r.soFar}</span>}
            </div>
          ))}
          <p className="text-xs text-muted">
            {actual
              ? `Convex's figures at ${clock(actual.at)}, plus a projection to month end from cadence and Receivers.${actual.complete ? "" : " Convex is still totalling this month, so they may be low."}`
              : "An estimate from cadence, Receivers and Fixes. The Convex dashboard has the exact figures."}
          </p>
        </div>
      </PopoverContent>
    </Popover>
  );
}
