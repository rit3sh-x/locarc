import { useQuery } from "convex/react";
import { api } from "@/convex/_generated/api";
import { type OrgConfig, sameSegments } from "@/convex/lib/config";
import { projectUsage, type Usage } from "@/convex/lib/usage";
import { useBoard } from "./emitters";

/** This month's usage under `values` (the saved config, or a draft being edited). */
export function useUsage(values?: OrgConfig, opts: { running?: boolean } = {}): Usage | null {
  const live = useQuery(api.live.run);
  const receivers = useQuery(api.receivers.list);
  const config = useQuery(api.orgConfig.current);
  const actual = useQuery(api.usage.current);
  const board = useBoard();
  if (!live || !receivers || !config || board === undefined || actual === undefined) return null;
  const v = values ?? config.values;
  const running = opts.running ?? live.run !== null;
  return projectUsage(
    {
      cadence: running ? v.cadence : null,
      burstEndsAt: values ? null : (live.run?.burstEndsAt ?? null),
      now: Date.now(),
      segments: v.segments,
      receivers: receivers.filter((r) => r.status === "active").length,
      // Today's plan uses the latest board's count; a different draft plan is estimated by width.
      emitters:
        board.rows.length > 0 && sameSegments(v.segments, config.values.segments)
          ? board.rows.length
          : null,
    },
    actual,
  );
}

export const pct = (x: number) => `${Math.round(x * 100)}%`;
export const count = (n: number) =>
  n >= 1e6
    ? `${+(n / 1e6).toFixed(1)}M`
    : n >= 1000
      ? `${Math.round(n / 1000)}k`
      : `${Math.round(n)}`;
