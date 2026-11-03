// Regression tests for the security audit's findings: each names the boundary it holds.
import { afterEach, beforeEach, describe, expect, jest, setSystemTime, test } from "bun:test";
import { healthyHeartbeat } from "@/scripts/sim/heartbeat";
import { api } from "../_generated/api";
import type { Id } from "../_generated/dataModel";
import { raiseAlert } from "../alerts";
import { createAuth } from "../auth";
import { recordError } from "../errors";
import {
  ORG_CONFIG_DEFAULTS,
  receiverConfigDefaults,
  validateOrgConfig,
  validateReceiverConfig,
} from "../lib/config";
import { base64url } from "../lib/crypto";
import { MAX_EMITTERS } from "../lib/readingCodec";
import {
  advance,
  asOperator,
  asReceiver,
  expectCode,
  makeTest,
  RECEIVER_ISSUER,
  setUp,
  type T,
  testReading,
} from "./harness.setup";

const START = Date.parse("2026-10-18T12:00:30Z");
const RUN0 = Date.parse("2026-10-18T12:01:00Z");
const here = { lat: 12.97, lng: 77.59, accuracyM: 5, at: START };

const realFetch = globalThis.fetch;
let pushed: string[] = [];
beforeEach(() => {
  jest.useFakeTimers();
  setSystemTime(new Date(START));
  pushed = [];
  globalThis.fetch = (async (url: string) => {
    pushed.push(url);
    return new Response(null, { status: 201 });
  }) as typeof fetch;
});
afterEach(() => {
  globalThis.fetch = realFetch;
  jest.useRealTimers();
  setSystemTime();
});

const tick = () => setSystemTime(new Date(Date.now() + 1000));

async function pairOne(t: T, name = "Lab") {
  const op = await setUp(t);
  const { receiverId, code } = await op.mutation(api.receivers.createPending, { name });
  await t.action(api.receiverAuth.pair, { code });
  return { op, receiverId };
}

/** Receivers paired with a position and a steady 5-minute Run at its first slot. */
async function running(t: T, names = ["A", "B", "C"]) {
  const op = await setUp(t);
  const ids: Id<"receivers">[] = [];
  for (const name of names) {
    const { receiverId, code } = await op.mutation(api.receivers.createPending, { name });
    await t.action(api.receiverAuth.pair, { code });
    await asReceiver(t, receiverId).mutation(api.sync.sync, {
      sentAt: Date.now(),
      heartbeat: healthyHeartbeat(),
      position: here,
    });
    ids.push(receiverId);
  }
  await op.mutation(api.runs.start, { cadence: { kind: "steady", minutes: 5 } });
  await advance(t, RUN0 - Date.now() + 1500);
  const runId = (await op.query(api.live.run, {})).run?._id as Id<"runs">;
  return { op, ids, runId };
}

const syncReadings = (t: T, id: Id<"receivers">, readings: ReturnType<typeof testReading>[]) =>
  asReceiver(t, id).mutation(api.sync.sync, {
    sentAt: Date.now(),
    heartbeat: healthyHeartbeat(),
    readings,
  });

const scanKeys = (t: T) =>
  t.run(async (ctx) => (await ctx.db.query("scans").collect()).map((s) => s.k));

async function browserKeys() {
  const pair = (await crypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, [
    "deriveBits",
  ])) as CryptoKeyPair;
  return {
    p256dh: base64url(new Uint8Array(await crypto.subtle.exportKey("raw", pair.publicKey))),
    auth: base64url(crypto.getRandomValues(new Uint8Array(16))),
  };
}

const signUp = (t: T, token: string, email: string, password = "password-123") =>
  t.run((ctx) =>
    createAuth(ctx).api.signUpEmail({
      body: { name: "Second Operator", email, password },
      headers: new Headers({ "x-invite-token": token }),
    }),
  );
const tokenOf = (link: string, kind: "invite" | "reset") => link.split(`/${kind}/`)[1] ?? "";

describe("Receiver tokens are bound to their pairing", () => {
  test("re-pair, and remove then re-pair, stop the old phone's token", async () => {
    const t = makeTest();
    const { op, receiverId } = await pairOne(t);
    const first = await t.run((ctx) => ctx.db.get("receivers", receiverId));
    const oldPhone = t.withIdentity({
      issuer: RECEIVER_ISSUER,
      subject: receiverId,
      pairedAt: first?.pairedAt ?? null,
    });
    expect(await oldPhone.query(api.control.mine, {})).not.toBeNull();

    tick();
    const { code } = await op.mutation(api.receivers.repair, { receiverId });
    await t.action(api.receiverAuth.pair, { code });
    await expectCode(oldPhone.query(api.control.mine, {}), "UNAUTHENTICATED");
    // The phone that holds the current pairing carries on.
    expect(await asReceiver(t, receiverId).query(api.control.mine, {})).not.toBeNull();

    await op.mutation(api.receivers.remove, { receiverId });
    tick();
    const again = await op.mutation(api.receivers.repair, { receiverId });
    await t.action(api.receiverAuth.pair, { code: again.code });
    await expectCode(oldPhone.query(api.control.mine, {}), "UNAUTHENTICATED");
    await expectCode(
      oldPhone.mutation(api.sync.sync, { sentAt: Date.now(), heartbeat: healthyHeartbeat() }),
      "UNAUTHENTICATED",
    );
  });
});

describe("sync refuses what the app never sends", () => {
  test("a Reading must name a whole Scan slot; -0 and fractions open no Scan", async () => {
    const t = makeTest();
    const { ids, runId } = await running(t);
    const before = await scanKeys(t);
    const reply = await syncReadings(t, ids[0] as Id<"receivers">, [
      testReading(runId, 0.5, { at: here }),
      testReading(runId, -0, { at: here }),
    ]);
    expect(reply.readings.map((r) => r.outcome)).toEqual(["dropped", "dropped"]);
    expect(await scanKeys(t)).toEqual(before);
  });

  test("a slot whose upload window has passed is never made again by a sync", async () => {
    const t = makeTest();
    const { ids, runId } = await running(t);
    await advance(t, 15 * 60_000);
    // As the daily purge does to old Scans.
    await t.run(async (ctx) => {
      const old = await ctx.db
        .query("scans")
        .withIndex("by_run_and_k", (q) => q.eq("run", runId).eq("k", 0))
        .unique();
      if (old) await ctx.db.delete("scans", old._id);
    });
    const reply = await syncReadings(t, ids[0] as Id<"receivers">, [
      testReading(runId, 0, { at: here }),
    ]);
    expect(reply.readings[0]?.outcome).toBe("dropped");
    expect(await scanKeys(t)).not.toContain(0);
  });

  test("unreadable payloads and more Emitters than the app keeps are dropped", async () => {
    const t = makeTest();
    const { ids, runId } = await running(t);
    const unreadable = { ...testReading(runId, 0, { at: here }), payload: Uint8Array.of(1).buffer };
    // The encoder refuses this many, so build the bytes a modified client would send:
    // version 1, no slices, MAX_EMITTERS + 1 zeroed records.
    const records = MAX_EMITTERS + 1;
    const bytes = new Uint8Array(5 + 15 * records);
    const header = new DataView(bytes.buffer);
    header.setUint8(0, 1);
    header.setUint16(3, records, true);
    const crowded = { ...testReading(runId, 0, { at: here }), payload: bytes.buffer };
    expect((await syncReadings(t, ids[0] as Id<"receivers">, [unreadable])).readings).toEqual([
      { runId, k: 0, outcome: "dropped" },
    ]);
    expect((await syncReadings(t, ids[1] as Id<"receivers">, [crowded])).readings).toEqual([
      { runId, k: 0, outcome: "dropped" },
    ]);
    expect(await t.run((ctx) => ctx.db.query("readings").collect())).toEqual([]);
  });

  test("a Reading's position off the globe is kept as no position", async () => {
    const t = makeTest();
    const { ids, runId } = await running(t);
    const reply = await syncReadings(t, ids[0] as Id<"receivers">, [
      testReading(runId, 0, { at: { ...here, lat: 100 } }),
    ]);
    expect(reply.readings[0]?.outcome).toBe("stored");
    const stored = await t.run((ctx) => ctx.db.query("readings").first());
    expect([stored?.start, stored?.end]).toEqual([null, null]);
  });

  test("a heartbeat bigger than the app sends is refused", async () => {
    const t = makeTest();
    const { receiverId } = await pairOne(t);
    await expectCode(
      asReceiver(t, receiverId).mutation(api.sync.sync, {
        sentAt: Date.now(),
        heartbeat: { ...healthyHeartbeat(), lastError: "x".repeat(20_000) },
      }),
      "VALUE_OUT_OF_RANGE",
    );
  });

  test("positions off the globe or non-finite never reach the fleet; future times are clamped", async () => {
    const t = makeTest();
    const { receiverId } = await pairOne(t);
    const rx = asReceiver(t, receiverId);
    const send = (position: typeof here) =>
      rx.mutation(api.sync.sync, { sentAt: Date.now(), heartbeat: healthyHeartbeat(), position });
    await send({ ...here, lat: 1000 });
    await send({ ...here, accuracyM: Number.NaN });
    const fleet = () =>
      t.run(async (ctx) => (await ctx.db.query("fieldFeed").first())?.fleet ?? []);
    expect(await fleet()).toEqual([]);

    await send({ ...here, at: 1e300 });
    const stored = await t.run((ctx) => ctx.db.query("receiverStatus").first());
    expect(stored?.position?.at).toBe(Date.now());
    // A later honest fix still replaces it.
    tick();
    await send({ ...here, lat: 12.98, at: Date.now() });
    expect((await fleet()).map((f) => f.lat)).toEqual([12.98]);
  });

  test("a fault code named after an Object member counts as a number", async () => {
    const t = makeTest();
    const { op, receiverId } = await pairOne(t);
    const hb = healthyHeartbeat();
    await asReceiver(t, receiverId).mutation(api.sync.sync, {
      sentAt: Date.now(),
      heartbeat: { ...hb, hackrf: { ...hb.hackrf, faults: { constructor: 1, TRANSFER_ERROR: 2 } } },
    });
    expect(
      await op.query(api.receivers.faultCounts, { receiverId, since: Date.now() - 3_600_000 }),
    ).toEqual({ constructor: 1, TRANSFER_ERROR: 2 });
  });

  test("NaN fails every Receiver config range", () => {
    const ok = receiverConfigDefaults("Lab");
    expect(validateReceiverConfig(ok)).toBeNull();
    expect(validateReceiverConfig({ ...ok, offsetDb: Number.NaN })).not.toBeNull();
    expect(validateReceiverConfig({ ...ok, ppm: Number.NaN })).not.toBeNull();
    expect(
      validateReceiverConfig({ ...ok, position: { mode: "pinned", lat: Number.NaN, lng: 77 } }),
    ).not.toBeNull();
    const org = ORG_CONFIG_DEFAULTS;
    expect(validateOrgConfig(org)).toBeNull();
    expect(
      validateOrgConfig({ ...org, environment: { ...org.environment, n: Number.NaN } }),
    ).not.toBeNull();
  });
});

describe("removing an Operator ends everything they held or handed out", () => {
  test("push subscriptions, invites they made, and reset links all go", async () => {
    const t = makeTest();
    const first = await setUp(t);
    const invite = tokenOf(
      await first.mutation(api.team.createInvite, { email: "mallory@example.com" }),
      "invite",
    );
    await signUp(t, invite, "mallory@example.com");
    const mallory = await asOperator(t, "mallory@example.com");
    await mallory.mutation(api.push.subscribe, {
      endpoint: "https://push.example/mallory",
      ...(await browserKeys()),
    });
    const alias = tokenOf(
      await mallory.mutation(api.team.createInvite, { email: "alias@example.com" }),
      "invite",
    );
    const firstId = (await first.query(api.team.list, {})).operators.find(
      (o) => o.email === "first@example.com",
    )?.id as Id<"operators">;
    const reset = tokenOf(
      await mallory.mutation(api.team.createResetLink, { operatorId: firstId }),
      "reset",
    );

    const malloryId = (await first.query(api.team.list, {})).operators.find(
      (o) => o.email === "mallory@example.com",
    )?.id as Id<"operators">;
    await first.mutation(api.team.removeOperator, { operatorId: malloryId });

    expect(await t.run((ctx) => ctx.db.query("pushSubscriptions").collect())).toEqual([]);
    expect(await t.query(api.team.invite, { token: alias })).toBeNull();
    await expect(
      t.run((ctx) =>
        createAuth(ctx).api.resetPassword({
          body: { token: reset, newPassword: "mallory-owns-1" },
        }),
      ),
    ).rejects.toThrow();

    await t.run((ctx) =>
      raiseAlert(
        ctx,
        {
          subjectKey: "rx:dummy",
          type: "offline",
          kind: "condition",
          severity: "critical",
          title: "Dummy Receiver: no contact",
          detail: "12 min",
        },
        Date.now(),
      ),
    );
    await advance(t, 0);
    expect(pushed).not.toContain("https://push.example/mallory");
  });

  test("a subscription left without its Operator gets no push", async () => {
    const t = makeTest();
    const first = await setUp(t);
    await first.mutation(api.push.subscribe, {
      endpoint: "https://push.example/orphan",
      ...(await browserKeys()),
    });
    // As a removal before this fix left them: the row outlives its Operator.
    await t.run(async (ctx) => {
      const sub = await ctx.db.query("pushSubscriptions").first();
      if (sub) await ctx.db.delete("operators", sub.operator);
    });
    await t.run((ctx) =>
      raiseAlert(
        ctx,
        {
          subjectKey: "rx:dummy",
          type: "offline",
          kind: "condition",
          severity: "critical",
          title: "Dummy Receiver: no contact",
          detail: "12 min",
        },
        Date.now(),
      ),
    );
    await advance(t, 0);
    expect(pushed).toEqual([]);
  });
});

describe("invites and password resets", () => {
  test("signing up spends every live invite for the address", async () => {
    const t = makeTest();
    const first = await setUp(t);
    const older = tokenOf(
      await first.mutation(api.team.createInvite, { email: "eve@example.com" }),
      "invite",
    );
    const newer = tokenOf(
      await first.mutation(api.team.createInvite, { email: "eve@example.com" }),
      "invite",
    );
    await signUp(t, older, "eve@example.com");
    expect(await t.query(api.team.invite, { token: older })).toBeNull();
    expect(await t.query(api.team.invite, { token: newer })).toBeNull();
  });

  test("a password reset signs out every session", async () => {
    const t = makeTest();
    const first = await setUp(t);
    const me = await t.run((ctx) => ctx.db.query("operators").first());
    if (!me) throw new Error("no Operator");
    const sessions = () =>
      t.run(async (ctx) => {
        const { internalAdapter } = await createAuth(ctx).$context;
        return (await internalAdapter.listSessions(me.userId)).length;
      });
    await t.run((ctx) =>
      createAuth(ctx).api.signInEmail({
        body: { email: "first@example.com", password: "password-123" },
      }),
    );
    expect(await sessions()).toBeGreaterThan(0);
    const reset = tokenOf(
      await first.mutation(api.team.createResetLink, { operatorId: me._id }),
      "reset",
    );
    await t.run((ctx) =>
      createAuth(ctx).api.resetPassword({
        body: { token: reset, newPassword: "recovered-pass-1" },
      }),
    );
    expect(await sessions()).toBe(0);
  });
});

describe("error groups", () => {
  test("each source has its own daily allowance, and each Receiver a share of android's", async () => {
    const t = makeTest();
    const { receiverId } = await pairOne(t);
    const outcomes = await t.run(async (ctx) => {
      const out: string[] = [];
      for (let i = 0; i < 12; i++) {
        out.push(
          await recordError(
            ctx,
            {
              source: "android",
              kind: `Junk${i}`,
              message: "m",
              stack: null,
              version: "v",
              context: "c",
              reporter: receiverId,
            },
            Date.now(),
          ),
        );
      }
      out.push(
        await recordError(
          ctx,
          { source: "web", kind: "Real", message: "m", stack: null, version: "v", context: "c" },
          Date.now(),
        ),
      );
      return out;
    });
    expect(outcomes.slice(0, 10).every((o) => o === "new")).toBe(true);
    expect(outcomes.slice(10, 12)).toEqual(["capped", "capped"]);
    expect(outcomes[12]).toBe("new");
  });
});
