import { expect, test } from "bun:test";
import { api, internal } from "../_generated/api";
import type { Id } from "../_generated/dataModel";
import { APK_PATH, CHECKLIST } from "../releases";
import { asReceiver, expectCode, makeTest, RECEIVER_ISSUER, setUp, type T } from "./harness.setup";

const hex = async (bytes: Uint8Array) =>
  Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes as BufferSource)), (b) =>
    b.toString(16).padStart(2, "0"),
  ).join("");

async function upload(t: T, versionCode: number, body = `apk ${versionCode}`) {
  const bytes = new TextEncoder().encode(body);
  const storageId = await t.run((ctx) => ctx.storage.store(new Blob([bytes])));
  return {
    versionCode,
    versionName: `1.${versionCode}`,
    commit: "abc",
    sha256: await hex(bytes),
    size: bytes.length,
    storageId,
    notes: "",
    minSupported: null,
  };
}

const files = (t: T) =>
  t.run(async (ctx) => (await ctx.db.system.query("_storage").collect()).length);

test("candidates are checked against storage and replace each other", async () => {
  const t = makeTest();
  const op = await setUp(t);
  const bad = await upload(t, 101);
  expect(
    await t.mutation(internal.releases.recordCandidate, { ...bad, sha256: "00".repeat(32) }),
  ).toMatchObject({ ok: false });
  expect(await files(t)).toBe(0);

  await t.mutation(internal.releases.recordCandidate, await upload(t, 101));
  await t.mutation(internal.releases.recordCandidate, await upload(t, 102));
  const list = await op.query(api.releases.list, {});
  expect(list.candidate).toMatchObject({ versionCode: 102, status: "candidate" });
  expect(list.candidate?.url).toBeString();
  expect(await files(t)).toBe(1);
});

test("promote needs the checklist, tells every Receiver, and keeps two releases", async () => {
  const t = makeTest();
  const op = await setUp(t);
  const { receiverId, code } = await op.mutation(api.receivers.createPending, { name: "A" });
  await t.action(api.receiverAuth.pair, { code });
  const promote = async (versionCode: number) => {
    const r = await t.mutation(internal.releases.recordCandidate, await upload(t, versionCode));
    if (!r.ok) throw new Error(r.reason);
    await op.mutation(api.releases.promote, { releaseId: r.id, checklist: [...CHECKLIST] });
  };

  const recorded = await t.mutation(internal.releases.recordCandidate, await upload(t, 101));
  if (!recorded.ok) throw new Error(recorded.reason);
  const first = recorded.id;
  await expectCode(
    op.mutation(api.releases.promote, { releaseId: first, checklist: ["pair", "three-scans"] }),
    "CHECKLIST_INCOMPLETE",
  );
  await op.mutation(api.releases.promote, { releaseId: first, checklist: [...CHECKLIST] });
  expect((await asReceiver(t, receiverId).query(api.control.mine, {}))?.release).toMatchObject({
    versionCode: 101,
    versionName: "1.101",
  });
  expect(await asReceiver(t, receiverId).query(api.releases.downloadUrl, {})).toMatchObject({
    versionCode: 101,
  });

  await promote(102);
  await promote(103);
  const list = await op.query(api.releases.list, {});
  expect(list.promoted.map((r) => r.versionCode)).toEqual([103, 102]);
  expect(await files(t)).toBe(2);
  expect(
    await t.mutation(internal.releases.recordCandidate, await upload(t, 103, "again")),
  ).toMatchObject({ ok: false });

  // A Receiver paired now learns of the release at once.
  const late = await op.mutation(api.receivers.createPending, { name: "B" });
  await t.action(api.receiverAuth.pair, { code: late.code });
  expect(
    (await asReceiver(t, late.receiverId as Id<"receivers">).query(api.control.mine, {}))?.release
      ?.versionCode,
  ).toBe(103);
});

test("the APK route sends only an active Receiver on its current pairing to the promoted APK", async () => {
  const t = makeTest();
  const op = await setUp(t);
  const { receiverId, code } = await op.mutation(api.receivers.createPending, { name: "A" });
  await t.action(api.receiverAuth.pair, { code });
  const phone = asReceiver(t, receiverId);
  expect((await phone.fetch(APK_PATH)).status).toBe(404);

  const release = await upload(t, 101, "the real apk bytes");
  const r = await t.mutation(internal.releases.recordCandidate, release);
  if (!r.ok) throw new Error(r.reason);
  await op.mutation(api.releases.promote, { releaseId: r.id, checklist: [...CHECKLIST] });

  expect(await phone.query(api.releases.downloadUrl, { authenticated: true })).toMatchObject({
    url: `${process.env.CONVEX_SITE_URL}${APK_PATH}`,
    sha256: release.sha256,
  });
  // A redirect to the file, not its bytes: an HTTP action's reply stops at 20 MiB, under an APK.
  const ok = await phone.fetch(APK_PATH);
  expect(ok.status).toBe(302);
  expect(ok.headers.get("Location")).toBe(
    await t.run((ctx) => ctx.storage.getUrl(release.storageId)),
  );
  expect(await ok.text()).toBe("");
  expect((await t.fetch(APK_PATH)).status).toBe(401);

  // A token from before a re-pair, then the removed Receiver's own: both refused.
  const old = await t.run(async (ctx) => (await ctx.db.get("receivers", receiverId))?.pairedAt);
  const stale = t.withIdentity({ issuer: RECEIVER_ISSUER, subject: receiverId, pairedAt: old });
  const again = await op.mutation(api.receivers.repair, { receiverId });
  await t.action(api.receiverAuth.pair, { code: again.code });
  expect((await stale.fetch(APK_PATH)).status).toBe(401);
  expect((await phone.fetch(APK_PATH)).status).toBe(302);
  await op.mutation(api.receivers.remove, { receiverId });
  expect((await phone.fetch(APK_PATH)).status).toBe(403);
});
