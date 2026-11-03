import { afterEach, beforeEach, expect, test } from "bun:test";
import { api, internal } from "../_generated/api";
import { expectCode, makeTest, setUp } from "./harness.setup";

const realFetch = globalThis.fetch;
let calls: { url: string; auth: string }[] = [];
let status = 200;
let functionCalls = 322;

beforeEach(() => {
  calls = [];
  status = 200;
  functionCalls = 322;
  globalThis.fetch = (async (url: string, init: RequestInit) => {
    calls.push({ url, auth: (init.headers as Record<string, string>).Authorization ?? "" });
    const metric = (n: number) => ({ unit: "GB", usage: { current_day: 0, current_month: n } });
    return Response.json(
      {
        metrics: {
          functionCalls: { unit: "calls", usage: { current_day: 0, current_month: functionCalls } },
          databaseIoGb: metric(0.0002),
          dataEgressGb: metric(0.05),
        },
        seedStatus: "complete",
      },
      { status },
    );
  }) as typeof fetch;
});
afterEach(() => {
  globalThis.fetch = realFetch;
  delete process.env.USAGE_READ_KEY;
});

test("without USAGE_READ_KEY nothing is fetched and the meter keeps the projection", async () => {
  const t = makeTest();
  const op = await setUp(t);
  await t.action(internal.usage.refresh, {});
  expect(calls).toEqual([]);
  expect(await op.query(api.usage.current, {})).toBeNull();
});

test("the key reads this deployment's usage; each refresh replaces the last", async () => {
  process.env.USAGE_READ_KEY = "prod:test|usage-only";
  const t = makeTest();
  const op = await setUp(t);
  await t.action(internal.usage.refresh, {});
  expect(calls).toEqual([
    {
      url: `${process.env.CONVEX_CLOUD_URL}/api/v1/get_current_usage`,
      auth: "Convex prod:test|usage-only",
    },
  ]);
  expect(await op.query(api.usage.current, {})).toMatchObject({
    complete: true,
    calls: 322,
    ioBytes: 0.0002 * 1e9,
    egressBytes: 0.05 * 1e9,
  });

  functionCalls = 400;
  await t.action(internal.usage.refresh, {});
  expect((await op.query(api.usage.current, {}))?.calls).toBe(400);
  expect(await t.run((ctx) => ctx.db.query("convexUsage").collect())).toHaveLength(1);

  status = 403;
  await expect(t.action(internal.usage.refresh, {})).rejects.toThrow("answered 403");
  expect((await op.query(api.usage.current, {}))?.calls).toBe(400);
});

test("only Operators see usage", async () => {
  const t = makeTest();
  await setUp(t);
  await expectCode(t.query(api.usage.current, {}), "UNAUTHENTICATED");
});
