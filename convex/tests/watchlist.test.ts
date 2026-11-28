import { expect, test } from "bun:test";
import { api } from "../_generated/api";
import { raiseAlert, resolveAlert } from "../alerts";
import { expectCode, makeTest, setUp } from "./harness.setup";

const gate = {
  freqHz: 433.925e6,
  name: "Gate remote",
  notes: "north gate",
  rules: { heard: true, moved: true, silent: false },
  critical: true,
  home: { lat: 12.97, lng: 77.59 },
};

const entries = async (op: Awaited<ReturnType<typeof setUp>>) =>
  (await op.query(api.watchlist.list, {})).map((w) => [w.freqHz, w.name]);

test("adding a frequency already on the Watchlist is refused and leaves the entry as it was", async () => {
  const t = makeTest();
  const op = await setUp(t);
  await op.mutation(api.watchlist.upsert, gate);
  // 433.92 MHz snaps to the same Channel on the 12.5 kHz raster.
  await expectCode(
    op.mutation(api.watchlist.upsert, {
      freqHz: 433.92e6,
      name: "Test",
      notes: "",
      rules: { heard: true, moved: true, silent: true },
      critical: false,
      home: null,
      create: true,
    }),
    "NAME_TAKEN",
  );
  expect(await op.query(api.watchlist.list, {})).toMatchObject([gate]);
});

test("editing an entry after a raster change keeps it one entry on its own frequency", async () => {
  const t = makeTest();
  const op = await setUp(t);
  // An odd Channel at 12.5 kHz: off the 25 kHz raster.
  const odd = { ...gate, freqHz: 433.9125e6 };
  await op.mutation(api.watchlist.upsert, odd);
  const { v, values } = await op.query(api.orgConfig.current, {});
  await op.mutation(api.orgConfig.save, { expectedV: v, values: { ...values, rasterHz: 25_000 } });
  expect(await op.mutation(api.watchlist.upsert, { ...odd, name: "Gate radio" })).toBe(433.9125e6);
  expect(await entries(op)).toEqual([[433.9125e6, "Gate radio"]]);
});

test("each entry counts its own open alerts; the Emitter page lists that Emitter's alerts", async () => {
  const t = makeTest();
  const op = await setUp(t);
  await op.mutation(api.watchlist.upsert, gate);
  await op.mutation(api.watchlist.upsert, { ...gate, freqHz: 446e6, name: "Handheld" });
  const alert = (freqHz: number, type: "heard" | "moved" | "silent") =>
    t.run((ctx) =>
      raiseAlert(
        ctx,
        {
          subjectKey: `ch:${freqHz}`,
          type,
          kind: "event",
          severity: "warning",
          title: type,
          detail: "",
        },
        Date.now(),
      ),
    );
  await alert(gate.freqHz, "heard");
  await alert(gate.freqHz, "moved");
  await alert(446e6, "heard");
  await t.run((ctx) => resolveAlert(ctx, `ch:${gate.freqHz}`, "moved", Date.now()));
  expect((await op.query(api.watchlist.list, {})).map((w) => [w.name, w.openAlerts])).toEqual([
    ["Gate remote", 1],
    ["Handheld", 1],
  ]);
  const { alerts } = await op.query(api.emitters.detail, { freqHz: gate.freqHz });
  expect(alerts.map((a) => [a.type, a.state])).toEqual([
    ["heard", "open"],
    ["moved", "resolved"],
  ]);

  // Ten quiet spells later, the page still leads with what is open.
  for (let i = 0; i < 10; i++) {
    await alert(gate.freqHz, "silent");
    await t.run((ctx) => resolveAlert(ctx, `ch:${gate.freqHz}`, "silent", Date.now()));
  }
  await alert(gate.freqHz, "moved");
  const later = (await op.query(api.emitters.detail, { freqHz: gate.freqHz })).alerts;
  expect(later).toHaveLength(10);
  expect(
    later
      .slice(0, 2)
      .map((a) => [a.type, a.state])
      .sort(),
  ).toEqual([
    ["heard", "open"],
    ["moved", "open"],
  ]);
});
