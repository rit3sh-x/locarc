import { v } from "convex/values";
import type { Doc } from "./_generated/dataModel";
import { type MutationCtx, mutation } from "./_generated/server";
import { recordMeasurement } from "./calibration";
import { feedOf, updateFleet } from "./emitters";
import { recordError } from "./errors";

import { applyHealth, logEvent, rearmDeadMan } from "./health";
import { slices } from "./lib/config";
import { fail } from "./lib/errors";
import { distanceM } from "./lib/geo";
import { requireReceiver } from "./lib/guards";
import { type Book, THRESHOLDS } from "./lib/health";
import { heartbeatValidator, type PositionFix, positionFixValidator } from "./lib/heartbeat";
import {
  decodeReading,
  type EmitterRecord,
  MAX_EMITTERS,
  type ReadingPayload,
} from "./lib/readingCodec";
import { boundaryAt, closeDeadline, scanIndexAt } from "./lib/schedule";
import { ensureScan, inRun, isSlot } from "./runs";
import { closeScan } from "./scans";

export const MAX_SYNC_BYTES = 256 * 1024;
/** Readings with more clock doubt than this are excluded from Fixes. */
export const UNALIGNED_MS = 500;
/**
 * What a phone sends besides Reading payloads stays small: a heartbeat is about 1 KB, and a
 * day's outbox at the 5-minute cadence is 288 Readings. Anything bigger isn't from the app, and
 * its heartbeat would be re-read by every Operator tab.
 */
const MAX_HEARTBEAT_CHARS = 16_384;
const MAX_READINGS = 300;
const MAX_CALIBRATION = 10;
const MAX_FAULT_CODES = 32;
/**
 * A position every phone and the map can draw: finite and on Earth. A phone's values are relayed
 * to every other phone, so one bad fix must never reach them.
 */
export function validFix(p: PositionFix | null | undefined): p is PositionFix {
  return (
    !!p &&
    [p.lat, p.lng, p.accuracyM, p.at].every(Number.isFinite) &&
    Math.abs(p.lat) <= 90 &&
    Math.abs(p.lng) <= 180 &&
    p.accuracyM >= 0
  );
}

/** A pinned Receiver whose GPS stays > 100 m (beyond its accuracy) from the pin for 5 min. */

function trackDrift(
  book: Book,
  receiver: Doc<"receivers">,
  position: Doc<"receiverStatus">["position"],
  now: number,
): Book {
  const pin = receiver.config.position;
  // Live GPS has no pin to drift from.
  if (pin.mode !== "pinned") {
    return book.moved || book.driftSince !== null || book.driftMuted
      ? { ...book, moved: false, driftSince: null, driftMuted: false }
      : book;
  }
  if (!position) return book;
  const far = distanceM(position, pin) > THRESHOLDS.driftM + position.accuracyM;
  if (!far) return { ...book, driftSince: null, driftMuted: false };
  if (book.driftMuted) return book;
  const driftSince = book.driftSince ?? now;
  return { ...book, driftSince, moved: book.moved || now - driftSince >= THRESHOLDS.driftForMs };
}

const readingValidator = v.object({
  runId: v.id("runs"),
  k: v.number(),
  appVersion: v.string(),
  lnaDb: v.number(),
  vgaDb: v.number(),
  amp: v.boolean(),
  ppm: v.number(),
  /** Listened from the boundary; passes in the whole window and in the Fix window. */
  windowMs: v.number(),
  passes: v.number(),
  fixPasses: v.number(),
  /** Null for a full window; otherwise why it was cut short (a fault code, "paused", …). */
  stopReason: v.union(v.string(), v.null()),
  start: v.union(v.null(), positionFixValidator),
  end: v.union(v.null(), positionFixValidator),
  clockUncertaintyMs: v.number(),
  payload: v.bytes(),
});

const outcomeValidator = v.union(v.literal("stored"), v.literal("late"), v.literal("dropped"));

async function storeReading(
  ctx: MutationCtx,
  receiver: Doc<"receivers">,
  r: typeof readingValidator.type,
  now: number,
): Promise<{
  outcome: typeof outcomeValidator.type;
  run?: Doc<"runs">;
  payload?: ReadingPayload;
}> {
  // A Reading names a whole-numbered Scan slot; any other k would open a Scan of its own.
  if (!isSlot(r.k)) return { outcome: "dropped" };
  const numbers = [
    r.lnaDb,
    r.vgaDb,
    r.ppm,
    r.windowMs,
    r.passes,
    r.fixPasses,
    r.clockUncertaintyMs,
  ];
  if (!numbers.every(Number.isFinite)) return { outcome: "dropped" };
  // The app's version and stop reasons are short; longer text isn't from the app.
  if (r.appVersion.length > 40 || (r.stopReason?.length ?? 0) > 80) return { outcome: "dropped" };
  const run = await ctx.db.get("runs", r.runId);
  if (!run) return { outcome: "dropped" };
  // Only a payload the codec reads, no bigger than a phone sends, is kept: one unreadable
  // Reading would void its whole Scan, and oversized ones would stall the purge.
  let payload: ReadingPayload;
  try {
    payload = decodeReading(r.payload);
  } catch {
    return { outcome: "dropped" };
  }
  if (payload.emitters.length > MAX_EMITTERS || payload.slices.length > slices(run.plan).length) {
    return { outcome: "dropped" };
  }
  // A sync can beat the scheduler to a boundary, but only a slot still open for uploads is made
  // here: older ones were the scheduler's and may since have been purged.
  const mayCreate =
    run.endedAt === null &&
    r.k <= scanIndexAt(run.startedAt, run.periodMs, now) &&
    closeDeadline(boundaryAt(run.startedAt, run.periodMs, r.k), run.periodMs) > now &&
    inRun(run, r.k);
  const scan =
    (await ctx.db
      .query("scans")
      .withIndex("by_run_and_k", (q) => q.eq("run", run._id).eq("k", r.k))
      .unique()) ?? (mayCreate ? await ensureScan(ctx, run, r.k) : null);
  if (!scan || scan.state === "discarded") return { outcome: "dropped" };

  const existing = await ctx.db
    .query("readings")
    .withIndex("by_receiver_and_run_and_k", (q) =>
      q.eq("receiver", receiver._id).eq("run", run._id).eq("k", r.k),
    )
    .unique();
  if (existing) return { outcome: existing.late ? "late" : "stored" };

  const late = scan.state !== "collecting";
  const partial = r.stopReason !== null;
  await ctx.db.insert("readings", {
    receiver: receiver._id,
    run: run._id,
    scan: scan._id,
    k: r.k,
    appVersion: r.appVersion,
    lnaDb: r.lnaDb,
    vgaDb: r.vgaDb,
    amp: r.amp,
    ppm: r.ppm,
    windowMs: r.windowMs,
    passes: r.passes,
    fixPasses: r.fixPasses,
    stopReason: r.stopReason,
    start: validFix(r.start) ? r.start : null,
    end: validFix(r.end) ? r.end : null,
    clockUncertaintyMs: r.clockUncertaintyMs,
    late,
    // Clock doubt over 5% of the Fix window: its Fix power may not cover everyone's seconds.
    unaligned: r.clockUncertaintyMs > UNALIGNED_MS,
    partial,
    payload: r.payload,
  });
  if (late) {
    await ctx.db.patch("scans", scan._id, { late: scan.late + 1 });
    return { outcome: "late", payload };
  }
  const reportedBy = [...scan.reportedBy, receiver._id];
  await ctx.db.patch("scans", scan._id, {
    reportedBy,
    reported: scan.reported + 1,
    partial: scan.partial + (partial ? 1 : 0),
  });
  if (scan.expected.length > 0 && scan.expected.every((id) => reportedBy.includes(id))) {
    await closeScan(ctx, scan._id);
  }
  return { outcome: "stored", run, payload };
}

/** The phone's one write: Readings, position, heartbeat and acks, idempotent on resend. */
export const sync = mutation({
  args: {
    sentAt: v.number(),
    heartbeat: heartbeatValidator,
    position: v.optional(positionFixValidator),
    readings: v.optional(v.array(readingValidator)),
    ackSeq: v.optional(v.number()),
    /** The time of the newest Emitter board the phone holds. */
    boardSince: v.optional(v.number()),
    /** The time of the fleet positions the phone holds. */
    fleetSince: v.optional(v.number()),
    /** Crash stacks and Android exit reasons since the last sync. */
    errors: v.optional(
      v.array(
        v.object({
          kind: v.string(),
          message: v.string(),
          stack: v.union(v.string(), v.null()),
          context: v.string(),
        }),
      ),
    ),
    /** Reference-carrier measurements for calibration sessions (offset and ppm turned off). */
    calibration: v.optional(
      v.array(
        v.object({
          session: v.id("calibrationSessions"),
          powerDbm: v.number(),
          freqOffsetHz: v.number(),
        }),
      ),
    ),
  },
  returns: v.object({
    serverTime: v.number(),
    readings: v.array(v.object({ runId: v.id("runs"), k: v.number(), outcome: outcomeValidator })),
    /** The newest Emitter board, only when newer than the phone's (boardCodec). */
    board: v.union(
      v.null(),
      v.object({
        at: v.number(),
        rasterHz: v.number(),
        receivers: v.array(v.object({ id: v.id("receivers"), name: v.string() })),
        items: v.bytes(),
      }),
    ),
    /** The fleet's positions, only when one changed since the phone's copy. */
    fleet: v.union(
      v.null(),
      v.object({
        at: v.number(),
        items: v.array(
          v.object({
            receiver: v.id("receivers"),
            name: v.string(),
            lat: v.number(),
            lng: v.number(),
            accuracyM: v.number(),
            pinned: v.boolean(),
          }),
        ),
      }),
    ),
  }),
  handler: async (ctx, args) => {
    const receiver = await requireReceiver(ctx);
    const now = Date.now();
    const readings = args.readings ?? [];
    if (readings.reduce((n, r) => n + r.payload.byteLength, 0) > MAX_SYNC_BYTES) {
      fail("VALUE_OUT_OF_RANGE", "Send at most 256 KB of Readings per sync.");
    }
    if (
      readings.length > MAX_READINGS ||
      (args.calibration?.length ?? 0) > MAX_CALIBRATION ||
      Object.keys(args.heartbeat.hackrf.faults).length > MAX_FAULT_CODES ||
      JSON.stringify(args.heartbeat).length > MAX_HEARTBEAT_CHARS
    ) {
      fail("VALUE_OUT_OF_RANGE", "That sync is larger than a phone sends.");
    }

    const outcomes = [];
    const stored: { partial: boolean; clippedHz: number | null }[] = [];
    for (const r of readings) {
      const { outcome, run, payload } = await storeReading(ctx, receiver, r, now);
      outcomes.push({ runId: r.runId, k: r.k, outcome });
      // Only new on-time Readings feed health; resends and late ones were counted already.
      if (!run || !payload) continue;
      // Health tracks clipping per Reading: "gain too high at <the loudest clipped Emitter>",
      // the likeliest cause, not merely the lowest frequency in a clipped slice.
      const clippedEmitter = payload.emitters
        .filter((e) => e.clippedFix)
        .reduce<EmitterRecord | undefined>(
          (a, e) => (a && a.peakDbm >= e.peakDbm ? a : e),
          undefined,
        );
      const clippedSlice = payload.slices.findIndex((s) => s.clippedFix);
      const slice = clippedSlice >= 0 ? slices(run.plan)[clippedSlice] : undefined;
      const clippedHz = clippedEmitter
        ? clippedEmitter.strongestCh * run.plan.rasterHz
        : slice
          ? (slice.startHz + slice.endHz) / 2
          : null;
      // A window an Operator cut short (a pause, a calibration) says nothing about the Receiver.
      const commanded = r.stopReason === "paused" || r.stopReason === "calibrating";
      stored.push({ partial: r.stopReason !== null && !commanded, clippedHz });
    }

    const hb = args.heartbeat;

    // Cold doc: written only when something actually changed.
    const cold: Partial<Doc<"receivers">> = {};
    if (hb.hackrf.serial !== null && hb.hackrf.serial !== receiver.hackrfSerial) {
      cold.hackrfSerial = hb.hackrf.serial;
    }
    if (hb.appliedConfigV !== null && hb.appliedConfigV !== receiver.appliedV) {
      cold.appliedV = hb.appliedConfigV;
    }
    if (JSON.stringify(hb.rejectedConfig) !== JSON.stringify(receiver.rejected)) {
      cold.rejected = hb.rejectedConfig;
    }
    if (Object.keys(cold).length > 0) await ctx.db.patch("receivers", receiver._id, cold);

    const status = await ctx.db
      .query("receiverStatus")
      .withIndex("by_receiver", (q) => q.eq("receiver", receiver._id))
      .unique();
    if (status) {
      // A fix is stored no later than now: a time ahead (a phone's clock off, or on purpose) would
      // otherwise outrank every fix after it.
      const fix = validFix(args.position)
        ? { ...args.position, at: Math.min(args.position.at, now) }
        : null;
      // A stored fix that no longer passes (kept before these checks) gives way to the next one.
      const kept = validFix(status.position) && status.position.at <= now ? status.position : null;
      const position = fix && (!kept || fix.at >= kept.at) ? fix : kept;
      if (receiver.config.position.mode === "live" && position) {
        await updateFleet(ctx, receiver, { ...position, pinned: false }, now);
      } else if (receiver.config.position.mode === "live" && status.position) {
        // A stored fix that no longer passes leaves the phones' map until a good one arrives.
        await updateFleet(ctx, receiver, null, now);
      }
      let book: Book = { ...status.book };
      for (const r of stored) {
        book.recentPartial = [...book.recentPartial, r.partial].slice(-5);
        book.recentClipped = [...book.recentClipped, r.clippedHz !== null].slice(-3);
        if (r.clippedHz !== null) book.clippedHz = r.clippedHz;
        book.missed = 0;
      }
      if (hb.hackrf.ladder >= THRESHOLDS.ladderLevel) book.ladderAt = now;
      if ((hb.hackrf.faults.POWER_FLAPPING ?? 0) > 0) book.flappingAt = now;
      book = trackDrift(book, receiver, position, now);
      book = await rearmDeadMan(ctx, receiver._id, book);
      // Old firmware rides on every heartbeat while that HackRF is attached: logged when it appears.
      const standing = (status.snapshot?.hackrf.faults.FIRMWARE_UNSUPPORTED ?? 0) > 0;
      const faults = Object.entries(hb.hackrf.faults).filter(
        ([code, n]) =>
          Number.isFinite(n) && n > 0 && !(standing && code === "FIRMWARE_UNSUPPORTED"),
      );
      if (faults.length > 0) {
        const text = faults.map(([code, n]) => `${code} ×${n}`).join(", ");
        await logEvent(
          ctx,
          receiver._id,
          now,
          "fault",
          `${text} (ladder L${hb.hackrf.ladder})`,
          Object.fromEntries(faults),
        );
      }
      await applyHealth(ctx, { ...receiver, ...cold }, status, now, {
        lastSeenAt: now,
        appVersion: hb.appVersion,
        position,
        snapshot: hb,
        book,
      });
    }

    // A non-finite measurement would turn every participant's proposed offset into NaN.
    for (const m of args.calibration ?? []) {
      if (Number.isFinite(m.powerDbm) && Number.isFinite(m.freqOffsetHz)) {
        await recordMeasurement(ctx, receiver._id, m);
      }
    }
    for (const e of (args.errors ?? []).slice(0, 10)) {
      await recordError(
        ctx,
        {
          ...e,
          source: "android",
          version: hb.appVersion,
          context: `${receiver.name}: ${e.context}`,
          reporter: receiver._id,
        },
        now,
      );
    }

    if (args.ackSeq !== undefined) {
      const control = await ctx.db
        .query("receiverControl")
        .withIndex("by_receiver", (q) => q.eq("receiver", receiver._id))
        .unique();
      const ackSeq = args.ackSeq;
      if (control?.commands.some((c) => c.seq <= ackSeq)) {
        await ctx.db.patch("receiverControl", control._id, {
          commands: control.commands.filter((c) => c.seq > ackSeq),
        });
      }
    }

    // The field map's board and fleet ride back only when the phone's are out of date.
    const feed = await feedOf(ctx);
    const boardRef = feed?.board ?? null;
    const board =
      boardRef && boardRef.at > (args.boardSince ?? Number.NEGATIVE_INFINITY)
        ? await ctx.db.get("emitterBoards", boardRef.id)
        : null;
    const fleetNewer = feed !== null && feed.fleetChangedAt > (args.fleetSince ?? -1);
    return {
      serverTime: now,
      readings: outcomes,
      board: board && {
        at: board.at,
        rasterHz: board.rasterHz,
        receivers: board.receivers,
        items: board.items,
      },
      fleet: fleetNewer ? { at: feed.fleetChangedAt, items: feed.fleet } : null,
    };
  },
});
