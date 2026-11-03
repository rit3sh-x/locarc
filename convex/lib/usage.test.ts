import { describe, expect, test } from "bun:test";
import { SWEEP_PRESETS } from "./config";
import {
  type ActualUsage,
  parseCurrentUsage,
  projectMonth,
  projectUsage,
  type UsageInput,
} from "./usage";

// Production's reply on 2026-11-03, trimmed to the metrics the meter reads.
const REPLY = {
  metrics: {
    actionComputeConvexGbHours: {
      unit: "GB-hours",
      usage: { current_day: 0, current_month: -0.0 },
    },
    dataEgressGb: {
      unit: "GB",
      usage: { current_day: 0.0488, current_month: 0.04879620298743248 },
    },
    databaseIoGb: {
      unit: "GB",
      usage: { current_day: 0.00015, current_month: 0.00019568763673305511 },
    },
    functionCalls: { unit: "calls", usage: { current_day: 205, current_month: 322 } },
  },
  seedStatus: "complete",
};

describe("get_current_usage", () => {
  test("GB figures become bytes; complete only once Convex's backfill is", () => {
    const u = parseCurrentUsage(REPLY, 1);
    expect(u).toEqual({
      at: 1,
      complete: true,
      calls: 322,
      ioBytes: 0.00019568763673305511 * 1e9,
      egressBytes: 0.04879620298743248 * 1e9,
    });
    expect(parseCurrentUsage({ ...REPLY, seedStatus: "partial" }, 1).complete).toBe(false);
  });
  test("a reply without a metric the meter needs is refused", () => {
    const { functionCalls: _, ...rest } = REPLY.metrics;
    expect(() => parseCurrentUsage({ metrics: rest }, 1)).toThrow("no functionCalls");
    expect(() => parseCurrentUsage(null, 1)).toThrow();
  });
});

describe("this month with Convex's figures", () => {
  const now = Date.UTC(2026, 10, 16); // halfway through November
  const input: UsageInput = {
    cadence: { kind: "steady", minutes: 15 },
    burstEndsAt: null,
    now,
    segments: [...SWEEP_PRESETS.bugBands.segments],
    receivers: 5,
    emitters: 200,
  };
  const actual: ActualUsage = {
    at: now,
    complete: true,
    calls: 20_000,
    ioBytes: 100e6,
    egressBytes: 50e6,
  };

  test("figures so far plus the projection for the rest of the month", () => {
    const u = projectUsage(input, actual);
    const rest = projectMonth({ ...input, spanMs: 15 * 86_400_000 });
    expect(u.calls).toBeCloseTo(20_000 + rest.calls);
    expect(u.ioBytes).toBeCloseTo(100e6 + rest.ioBytes);
    expect(u.egressBytes).toBe(50e6);
    expect(u.actual).toBe(actual);
    // Half a month left: about half of a whole month's projection on top.
    const month = projectMonth(input);
    expect(u.calls - 20_000).toBeGreaterThan(month.calls * 0.45);
    expect(u.calls - 20_000).toBeLessThan(month.calls * 0.55);
  });
  test("last month's figures are ignored", () => {
    const u = projectUsage(input, { ...actual, at: Date.UTC(2026, 9, 31, 23) });
    expect(u).toEqual(projectMonth(input));
    expect(u.actual).toBeNull();
    expect(u.egressBytes).toBeNull();
  });
  test("egress counts towards the warning", () => {
    expect(projectUsage(input, actual).warn).toBe(false);
    const u = projectUsage(input, { ...actual, egressBytes: 0.85e9 });
    expect(u.worst).toBeCloseTo(0.85);
    expect(u.warn).toBe(true);
  });
});
