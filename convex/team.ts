import { v } from "convex/values";
import type { Doc, Id } from "./_generated/dataModel";
import {
  env,
  internalMutation,
  internalQuery,
  type MutationCtx,
  mutation,
  type QueryCtx,
  query,
} from "./_generated/server";
import { createAuth } from "./auth";
import { randomToken, sha256Hex } from "./lib/crypto";
import { fail } from "./lib/errors";
import { requireOperator } from "./lib/guards";

export const INVITE_TTL_MS = 7 * 24 * 3600 * 1000;

/** Password attempts one Operator account takes per window before its sign-in pauses. */
export const SIGN_IN_ATTEMPTS = 10;
export const SIGN_IN_WINDOW_MS = 15 * 60_000;

const normalizeEmail = (email: string) => email.trim().toLowerCase();

export async function insertInvite(
  ctx: MutationCtx,
  email: string,
  createdBy: string,
  createdById?: Id<"operators">,
) {
  const token = randomToken();
  await ctx.db.insert("invites", {
    email,
    tokenHash: await sha256Hex(token),
    expiresAt: Date.now() + INVITE_TTL_MS,
    usedAt: null,
    createdBy,
    createdById,
  });
  return token;
}

const inviteByHash = (ctx: QueryCtx, tokenHash: string) =>
  ctx.db
    .query("invites")
    .withIndex("by_tokenHash", (q) => q.eq("tokenHash", tokenHash))
    .unique();

const operatorByEmail = (ctx: QueryCtx, email: string) =>
  ctx.db
    .query("operators")
    .withIndex("by_email", (q) => q.eq("email", normalizeEmail(email)))
    .unique();

/**
 * Counts a password attempt against the Operator account it names before the password is
 * checked, so parallel guesses can't slip past the count. Returns how long the account must wait
 * (0 to go ahead). The limit follows the account, not the caller's address: Convex sees no
 * address a caller can't forge. Unknown emails write nothing, so guessing at them can't fill the
 * database.
 */
export const startSignIn = internalMutation({
  args: { email: v.string(), now: v.number() },
  returns: v.number(),
  handler: async (ctx, { email, now }) => {
    const op = await operatorByEmail(ctx, email);
    if (!op) return 0;
    const a = op.signInAttempts;
    if (a && now - a.since < SIGN_IN_WINDOW_MS) {
      if (a.count >= SIGN_IN_ATTEMPTS) return a.since + SIGN_IN_WINDOW_MS - now;
      await ctx.db.patch("operators", op._id, {
        signInAttempts: { count: a.count + 1, since: a.since },
      });
    } else {
      await ctx.db.patch("operators", op._id, { signInAttempts: { count: 1, since: now } });
    }
    return 0;
  },
});

export const signInSucceeded = internalMutation({
  args: { email: v.string() },
  returns: v.null(),
  handler: async (ctx, { email }) => {
    const op = await operatorByEmail(ctx, email);
    if (op?.signInAttempts) await ctx.db.patch("operators", op._id, { signInAttempts: undefined });
    return null;
  },
});

export const inviteIsValid = internalQuery({
  args: { tokenHash: v.string(), email: v.string(), now: v.number() },
  returns: v.boolean(),
  handler: async (ctx, { tokenHash, email, now }) => {
    const invite = await inviteByHash(ctx, tokenHash);
    return (
      invite !== null && invite.email === email && invite.usedAt === null && invite.expiresAt > now
    );
  },
});

/** For the invite page: who the link is for. Expiry is checked by the page and at sign-up. */
export const invite = query({
  args: { token: v.string() },
  returns: v.union(v.null(), v.object({ email: v.string(), expiresAt: v.number() })),
  handler: async (ctx, { token }) => {
    const invite = await inviteByHash(ctx, await sha256Hex(token));
    if (!invite || invite.usedAt !== null) return null;
    return { email: invite.email, expiresAt: invite.expiresAt };
  },
});

export const list = query({
  args: {},
  returns: v.object({
    operators: v.array(
      v.object({ id: v.id("operators"), name: v.string(), email: v.string(), isMe: v.boolean() }),
    ),
    invites: v.array(
      v.object({
        id: v.id("invites"),
        email: v.string(),
        expiresAt: v.number(),
        createdBy: v.string(),
      }),
    ),
  }),
  handler: async (ctx) => {
    const me = await requireOperator(ctx);
    const operators = await ctx.db.query("operators").take(100);
    const invites = await ctx.db.query("invites").order("desc").take(100);
    return {
      operators: operators.map((o) => ({
        id: o._id,
        name: o.name,
        email: o.email,
        isMe: o._id === me._id,
      })),
      invites: invites
        .filter((i) => i.usedAt === null)
        .map((i) => ({
          id: i._id,
          email: i.email,
          expiresAt: i.expiresAt,
          createdBy: i.createdBy,
        })),
    };
  },
});

export const createInvite = mutation({
  args: { email: v.string() },
  returns: v.string(),
  handler: async (ctx, args) => {
    const me = await requireOperator(ctx);
    const email = normalizeEmail(args.email);
    if (!/^[^@\s]+@[^@\s]+\.[^@\s]+$/.test(email))
      fail("VALUE_OUT_OF_RANGE", "Enter a valid email.");
    const existing = await ctx.db
      .query("operators")
      .withIndex("by_email", (q) => q.eq("email", email))
      .unique();
    if (existing) fail("NAME_TAKEN", "That person is already an Operator.");
    return `${env.SITE_URL}/invite/${await insertInvite(ctx, email, me.name, me._id)}`;
  },
});

export const revokeInvite = mutation({
  args: { inviteId: v.id("invites") },
  returns: v.null(),
  handler: async (ctx, { inviteId }) => {
    await requireOperator(ctx);
    const invite = await ctx.db.get("invites", inviteId);
    if (invite && invite.usedAt === null) await ctx.db.delete("invites", inviteId);
    return null;
  },
});

export const createResetLink = mutation({
  args: { operatorId: v.id("operators") },
  returns: v.string(),
  handler: async (ctx, { operatorId }) => {
    await requireOperator(ctx);
    const target = await ctx.db.get("operators", operatorId);
    if (!target) fail("NOT_FOUND");
    let token: string | undefined;
    const auth = createAuth(ctx, {
      onResetToken: (t) => {
        token = t;
      },
    });
    await auth.api.requestPasswordReset({ body: { email: target.email } });
    if (token === undefined) fail("NOT_FOUND");
    return `${env.SITE_URL}/reset/${token}`;
  },
});

export const removeOperator = mutation({
  args: { operatorId: v.id("operators") },
  returns: v.null(),
  handler: async (ctx, { operatorId }) => {
    await requireOperator(ctx);
    const target = await ctx.db.get("operators", operatorId);
    if (!target) return null;
    if ((await ctx.db.query("operators").take(2)).length < 2) fail("LAST_OPERATOR");
    await ctx.db.delete("operators", operatorId);
    // Nothing they held or handed out outlives them: their push subscriptions, the invites they
    // created, and unused invites to their address (a link they joined with must not bring
    // them back).
    for (const s of await ctx.db
      .query("pushSubscriptions")
      .withIndex("by_operator", (q) => q.eq("operator", operatorId))
      .take(100)) {
      await ctx.db.delete("pushSubscriptions", s._id);
    }
    const invites = new Map<Id<"invites">, Doc<"invites">>();
    for (const i of [
      ...(await ctx.db
        .query("invites")
        .withIndex("by_createdById", (q) => q.eq("createdById", operatorId))
        .take(100)),
      ...(await ctx.db
        .query("invites")
        .withIndex("by_email", (q) => q.eq("email", target.email))
        .take(100)),
    ]) {
      invites.set(i._id, i);
    }
    for (const i of invites.values()) if (i.usedAt === null) await ctx.db.delete("invites", i._id);
    // Their user, sessions and accounts go too, so the next token refresh fails as well.
    const { adapter, internalAdapter } = await createAuth(ctx).$context;
    await internalAdapter.deleteUser(target.userId);
    // Reset links don't record who made them, so every outstanding one (an hour at most) goes:
    // one this Operator made for a teammate must not outlive them.
    await adapter.deleteMany({
      model: "verification",
      where: [{ field: "identifier", operator: "starts_with", value: "reset-password:" }],
    });
    return null;
  },
});
