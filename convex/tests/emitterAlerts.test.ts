import { afterEach, beforeEach, expect, jest, setSystemTime, test } from "bun:test";
import { healthyHeartbeat } from "@/scripts/sim/heartbeat";
import { api, internal } from "../_generated/api";
import type { Id } from "../_generated/dataModel";
import { decodeBoard, encodeBoard } from "../lib/boardCodec";
import { distanceM, type LatLng } from "../lib/geo";
import { receivedPowerDbm } from "../lib/propagation";
import type { EmitterRecord } from "../lib/readingCodec";
import {
  advance,
  asReceiver,
  expectCode,
  makeTest,
  setUp,
  type T,
  testReading,
  testRecord,
} from "./harness.setup";

const START = Date.parse("2026-10-18T12:00:30Z");
const RX: LatLng[] = [
  { lat: 12.9774, lng: 77.5878 },
  { lat: 12.9791, lng: 77.6024 },
  { lat: 12.9653, lng: 77.6037 },
  { lat: 12.9649, lng: 77.586 },
];
const TX = { lat: 12.9705, lng: 77.596, freqHz: 433.925e6 };
const WIFI = 2437e6;
const DAY = 86_400_000;

beforeEach(() => {
  jest.useFakeTimers();
  setSystemTime(new Date(START));
});
afterEach(() => {
  jest.useRealTimers();
  setSystemTime();
});

const power = (i: number, tx: LatLng = TX, rx: LatLng[] = RX) =>
  receivedPowerDbm({
    ptDbm: 30,
    n: 3.5,
    distanceM: distanceM(rx[i] as LatLng, tx),
    sigmaDb: 0,
    rand: Math.random,
  });

/** The gate radio, as Receiver i hears it. */
const gate = (i: number) => [testRecord(TX.freqHz, power(i))];

/** Wi-Fi whose strongest Channel wanders inside its 20 MHz from Scan to Scan. */
const wifi = (i: number, k: number) => {
  const ch = Math.round(WIFI / 12_500);
  return [
    testRecord(WIFI, power(i) + 10, {
      firstCh: ch - 800,
      widthCh: 1600,
      strongestCh: ch - 600 + ((k * 397) % 1200),
    }),
  ];
};

async function world(t: T, rx: LatLng[] = RX) {
  const op = await setUp(t);
  const ids: Id<"receivers">[] = [];
  for (const [i, at] of rx.entries()) {
    const { receiverId, code } = await op.mutation(api.receivers.createPending, { name: `R${i}` });
    await t.action(api.receiverAuth.pair, { code });
    await asReceiver(t, receiverId).mutation(api.sync.sync, {
      sentAt: Date.now(),
      heartbeat: healthyHeartbeat({ appliedConfigV: 1 }),
      position: { ...at, accuracyM: 5, at: Date.now() },
    });
    ids.push(receiverId);
  }
  await op.mutation(api.runs.start, { cadence: { kind: "oneMinute", hours: 4, revertMinutes: 5 } });
  await advance(t, 30_000);
  /** One Scan: every Receiver reports what it heard (all report, so it closes at once). */
  const scan = async (k: number, heard: (i: number) => EmitterRecord[]) => {
    const runId = (await op.query(api.live.run, {})).run?._id as Id<"runs">;
    await advance(t, 1500);
    for (const [i, id] of ids.entries()) {
      const at = { ...(rx[i] as LatLng), accuracyM: 5, at: Date.now() };
      await asReceiver(t, id).mutation(api.sync.sync, {
        sentAt: Date.now(),
        heartbeat: healthyHeartbeat({ appliedConfigV: 1 }),
        readings: [testReading(runId, k, { at, emitters: heard(i) })],
      });
    }
    await advance(t, 60_000 - 1500);
  };
  return { op, scan };
}

const nothing = () => [];

const open = async (op: Awaited<ReturnType<typeof world>>["op"]) =>
  (await op.query(api.alerts.open, {})).open.map((a) => [a.type, a.subjectKey, a.count]);

const fixKinds = (t: T, freqHz: number) =>
  t.run(async (ctx) =>
    (await ctx.db.query("fixes").collect()).filter((f) => f.freqHz === freqHz).map((f) => f.kind),
  );

test("an Emitter heard while learning is known, not New", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await scan(0, gate);
  expect(await open(op)).toEqual([]);
  await t.mutation(internal.tests.seed.backdateLearning, {});
  await scan(1, gate);
  expect(await open(op)).toEqual([]);
});

test("after learning, a new Emitter raises New once; naming it acknowledges", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await t.mutation(internal.tests.seed.backdateLearning, {});
  await scan(0, nothing);
  await scan(1, gate);
  await scan(2, gate);
  expect(await open(op)).toEqual([["new", "ch:433925000", 1]]);

  await op.mutation(api.watchlist.upsert, {
    freqHz: 433.925e6,
    name: "Gate radio",
    notes: "",
    rules: { heard: true, moved: true, silent: true },
    critical: false,
    home: null,
  });
  expect(await open(op)).toEqual([]);
  expect((await op.query(api.alerts.open, {})).acknowledged[0]).toMatchObject({
    type: "new",
    ackBy: "First Operator",
  });
  await scan(3, gate);
  expect(await open(op)).toEqual([]);
});

test("a wide Emitter keeps its name while its strongest Channel wanders: one New, one name", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await t.mutation(internal.tests.seed.backdateLearning, {});
  for (let k = 0; k < 4; k++) await scan(k, (i) => wifi(i, k));
  const alerts = await open(op);
  expect(alerts).toHaveLength(1);
  const name = Number(String(alerts[0]?.[1]).slice(3));
  const board = await op.query(api.emitters.board, {});
  expect(decodeBoard(board?.items ?? new ArrayBuffer(0)).map((i) => i.ch * 12_500)).toEqual([name]);
});

const WIFI_CH = Math.round(WIFI / 12_500);
const news = async (op: Awaited<ReturnType<typeof world>>["op"]) =>
  (await open(op)).filter(([type]) => type === "new").length;

test("a wide Emitter keeps its name in a span that already holds many older names", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await t.mutation(internal.tests.seed.backdateLearning, {});
  // Twelve narrow Emitters at the low end of the Wi-Fi's 20 MHz, last located 8 days ago.
  await scan(0, (i) =>
    Array.from({ length: 12 }, (_, j) => testRecord((WIFI_CH - 800 + 10 * j) * 12_500, power(i))),
  );
  for (let k = 1; k <= 3; k++) await scan(k, nothing);
  await t.run(async (ctx) => {
    for (const a of await ctx.db.query("emitterActivity").collect())
      await ctx.db.patch("emitterActivity", a._id, { lastLocatedAt: a.lastLocatedAt - 8 * DAY });
  });
  expect(await news(op)).toBe(12);

  await scan(4, (i) => wifi(i, 4));
  expect(await news(op)).toBe(13);
  const name = decodeBoard((await op.query(api.emitters.board, {}))?.items ?? new ArrayBuffer(0))
    .filter((i) => i.widthCh > 1)
    .map((i) => i.ch);
  // Back after leaving the board, strongest on another Channel: the same Emitter, not a New one.
  for (let k = 5; k <= 7; k++) await scan(k, nothing);
  await scan(8, (i) => wifi(i, 8));
  expect(await news(op)).toBe(13);
  expect(
    decodeBoard((await op.query(api.emitters.board, {}))?.items ?? new ArrayBuffer(0))
      .filter((i) => i.widthCh > 1)
      .map((i) => i.ch),
  ).toEqual(name);
});

test("a watched wide Emitter finds its own activity however many names sort before it", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await op.mutation(api.watchlist.upsert, {
    freqHz: WIFI,
    name: "Site Wi-Fi",
    notes: "",
    rules: { heard: true, moved: false, silent: false },
    critical: false,
    home: null,
  });
  await scan(0, (i) => wifi(i, 0));
  expect(await open(op)).toEqual([["heard", `ch:${WIFI}`, 1]]);
  await t.run(async (ctx) => {
    const own = await ctx.db.query("emitterActivity").first();
    if (!own) throw new Error("no activity");
    const { _id, _creationTime, ...row } = own;
    for (let j = 0; j < 600; j++)
      await ctx.db.insert("emitterActivity", { ...row, freqHz: (WIFI_CH - 800 + j) * 12_500 });
  });
  // Back after 4 minutes: under the 30 minutes Heard waits for, and not "the first time".
  for (let k = 1; k <= 3; k++) await scan(k, nothing);
  await scan(4, (i) => wifi(i, 4));
  expect(await open(op)).toEqual([["heard", `ch:${WIFI}`, 1]]);
});

test("change-only storage: a steady Emitter stores its first Fix, then one slim Fix an hour", async () => {
  const t = makeTest();
  const { scan } = await world(t);
  for (let k = 0; k < 5; k++) await scan(k, gate);
  expect(await fixKinds(t, TX.freqHz)).toEqual(["change"]);
  // 55 more Scans: past the hour since the stored Fix.
  for (let k = 5; k < 61; k++) await scan(k, gate);
  expect(await fixKinds(t, TX.freqHz)).toEqual(["change", "hourly"]);
}, 60_000);

test("a watched Emitter: Heard when it appears; Silent after 3 Scans, resolved when located", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await t.mutation(internal.tests.seed.backdateLearning, {});
  await op.mutation(api.watchlist.upsert, {
    freqHz: 433.925e6,
    name: "Gate radio",
    notes: "",
    rules: { heard: true, moved: false, silent: true },
    critical: true,
    home: null,
  });
  await scan(0, gate);
  expect(await open(op)).toEqual([["heard", "ch:433925000", 1]]);
  await op.mutation(api.alerts.ackAll, {});
  for (let k = 1; k <= 2; k++) await scan(k, nothing);
  expect((await op.query(api.alerts.open, {})).open.some((a) => a.type === "silent")).toBe(false);
  await scan(3, nothing);
  const silent = (await op.query(api.alerts.open, {})).open.find((a) => a.type === "silent");
  expect(silent).toMatchObject({
    severity: "critical",
    kind: "condition",
    title: "Gate radio (433.9250 MHz) silent",
  });
  await scan(4, gate);
  const now = (await op.query(api.alerts.open, {})).open;
  expect(now.some((a) => a.type === "silent")).toBe(false);
  // Back after 3 Scans (4 minutes) is under the 30-minute Heard threshold.
  expect(now.some((a) => a.type === "heard")).toBe(false);
});

/** Nine Receivers on a 3 km grid: Fixes tight enough for a 2.3 km move to stand out. */
const GRID: LatLng[] = Array.from({ length: 9 }, (_, i) => ({
  lat: 12.96 + Math.floor(i / 3) * 0.0135,
  lng: 77.58 + (i % 3) * 0.0135,
}));
const radioAt = (tx: LatLng) => (i: number) => [testRecord(TX.freqHz, power(i, tx, GRID))];
const usual = radioAt({ lat: 12.966, lng: 77.586 });
const away = radioAt({ lat: 12.981, lng: 77.601 });

/** A Watchlist entry as the website adds it: Moved on, no usual position. */
async function watchedOnGrid(t: T) {
  const w = await world(t, GRID);
  await w.op.mutation(api.watchlist.upsert, {
    freqHz: TX.freqHz,
    name: "Gate radio",
    notes: "",
    rules: { heard: false, moved: true, silent: false },
    critical: false,
    home: null,
  });
  for (let k = 0; k < 4; k++) await w.scan(k, usual);
  return w;
}

test("Moved without a usual position: 2 Scans in a row away from where its Fixes were", async () => {
  const t = makeTest();
  const { op, scan } = await watchedOnGrid(t);
  await scan(4, away);
  expect(await fixKinds(t, TX.freqHz)).toEqual(["change", "change"]);
  expect(await open(op)).toEqual([]);
  await scan(5, away);
  expect(await open(op)).toEqual([["moved", "ch:433925000", 1]]);
  // Measured from where it was before both Scans, not from a median the move itself shifted.
  const title = (await op.query(api.alerts.open, {})).open[0]?.title ?? "";
  expect(Number(/moved (\d+) m/.exec(title)?.[1])).toBeGreaterThan(2000);
});

test("Moved without a usual position survives a missed Scan right after the move", async () => {
  const t = makeTest();
  const { op, scan } = await watchedOnGrid(t);
  await scan(4, away);
  await scan(5, nothing);
  await scan(6, away);
  expect(await open(op)).toEqual([]);
  await scan(7, away);
  expect(await open(op)).toEqual([["moved", "ch:433925000", 1]]);
});

test("Silent resolves when its rule is switched off or its entry is removed", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  const entry = {
    freqHz: 433.925e6,
    name: "Gate radio",
    notes: "",
    rules: { heard: false, moved: false, silent: true },
    critical: false,
    home: null,
  };
  const silent = async () =>
    (await op.query(api.alerts.open, {})).open.filter((a) => a.type === "silent").length;
  await op.mutation(api.watchlist.upsert, entry);
  for (let k = 0; k <= 2; k++) await scan(k, nothing);
  expect(await silent()).toBe(1);
  await op.mutation(api.watchlist.upsert, { ...entry, rules: { ...entry.rules, silent: false } });
  expect(await silent()).toBe(0);

  await op.mutation(api.watchlist.upsert, entry);
  await scan(3, nothing);
  expect(await silent()).toBe(1);
  await op.mutation(api.watchlist.remove, { freqHz: entry.freqHz });
  expect(await silent()).toBe(0);
  await scan(4, nothing);
  expect(await silent()).toBe(0);
});

test("a Scan that localized while its entry was removed raises no Silent", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await scan(0, nothing);
  // The localization read the Watchlist before the removal and writes after it.
  const scanId = await t.run(async (ctx) => {
    const s = await ctx.db.query("scans").first();
    if (!s) throw new Error("no Scan");
    await ctx.db.patch("scans", s._id, { state: "localizing" });
    return s._id;
  });
  await t.mutation(internal.scans.applyLocalization, {
    scanId,
    reason: null,
    heard: 0,
    located: 0,
    board: { receivers: [], items: encodeBoard([]).buffer, rasterHz: 12_500 },
    fixes: [],
    left: [],
    alerts: [
      {
        subjectKey: "ch:433925000",
        type: "silent",
        kind: "condition",
        severity: "warning",
        title: "Gate radio (433.9250 MHz) silent",
        detail: "Not located for 3 Scans",
      },
    ],
    resolveSilent: [],
    movedCandidates: [],
    samples: [],
  });
  expect(await open(op)).toEqual([]);
});

/** Switches the raster to 25 kHz, which opens a new Run at the next whole minute. */
async function coarsen(t: T, op: Awaited<ReturnType<typeof world>>["op"]) {
  const { v, values } = await op.query(api.orgConfig.current, {});
  await op.mutation(api.orgConfig.save, { expectedV: v, values: { ...values, rasterHz: 25_000 } });
  await advance(t, 60_000);
}

const latestBoard = async (op: Awaited<ReturnType<typeof world>>["op"]) => {
  const board = await op.query(api.emitters.board, {});
  return decodeBoard(board?.items ?? new ArrayBuffer(0)).map((i) => [i.ch, i.missed]);
};

test("after a raster change, a watched Emitter off the new raster stays one Emitter", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  // Channel 34713 at 12.5 kHz; at 25 kHz the low edge of Channel 17357.
  const odd = 433.9125e6;
  await op.mutation(api.watchlist.upsert, {
    freqHz: odd,
    name: "Gate radio",
    notes: "",
    rules: { heard: false, moved: false, silent: false },
    critical: false,
    home: null,
  });
  await coarsen(t, op);
  const heard = (i: number) => [testRecord(odd, power(i), { firstCh: 17357, strongestCh: 17357 })];
  for (let k = 0; k < 3; k++) await scan(k, heard);
  expect(await fixKinds(t, odd)).toEqual(["change"]);
  expect(await latestBoard(op)).toEqual([[17357, 0]]);
  // The website reads that Channel's row by the entry's frequency, where its Fixes are.
  expect((await op.query(api.emitters.board, {}))?.named).toEqual([{ ch: 17357, freqHz: odd }]);
  // Leaving the board records when it was last located, under its own name.
  const run = (await op.query(api.live.run, {})).run;
  for (let k = 3; k < 6; k++) await scan(k, nothing);
  expect((await op.query(api.watchlist.list, {}))[0]?.lastLocatedAt).toBe(
    (run?.startedAt ?? 0) + 2 * 60_000,
  );
});

test("the first Scan after a raster change doesn't read the old board in the new raster", async () => {
  const t = makeTest();
  const { op, scan } = await world(t);
  await scan(0, gate);
  expect(await latestBoard(op)).toEqual([[34714, 0]]);
  await coarsen(t, op);
  // Channel 34714 read at 25 kHz would be 867.85 MHz, carried for two Scans.
  await scan(0, nothing);
  expect((await op.query(api.emitters.board, {}))?.rasterHz).toBe(25_000);
  expect(await latestBoard(op)).toEqual([]);
});

test("the learning seed refuses outside test mode", async () => {
  const t = makeTest();
  await setUp(t);
  process.env.IS_TEST = "";
  try {
    await expectCode(t.mutation(internal.tests.seed.backdateLearning, {}), "NOT_TEST_MODE");
  } finally {
    process.env.IS_TEST = "1";
  }
});
