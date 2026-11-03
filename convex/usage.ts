// Real usage for the meter, read from Convex's Deployment API (`get_current_usage`, beta) every 30
// minutes. USAGE_READ_KEY is a deploy key holding only the Usage permissions; without it the
// website shows the projection alone.
import { v } from "convex/values";
import { internal } from "./_generated/api";
import { env, internalAction, internalMutation, query } from "./_generated/server";
import { requireOperator } from "./lib/guards";
import { actualUsageValidator, parseCurrentUsage } from "./lib/usage";

export const refresh = internalAction({
  args: {},
  returns: v.null(),
  handler: async (ctx) => {
    const key = env.USAGE_READ_KEY;
    if (!key) return null;
    const res = await fetch(`${env.CONVEX_CLOUD_URL}/api/v1/get_current_usage`, {
      headers: { Authorization: `Convex ${key}` },
    });
    if (!res.ok) throw new Error(`get_current_usage answered ${res.status}`);
    await ctx.runMutation(internal.usage.record, parseCurrentUsage(await res.json(), Date.now()));
    return null;
  },
});

export const record = internalMutation({
  args: actualUsageValidator.fields,
  returns: v.null(),
  handler: async (ctx, usage) => {
    const doc = await ctx.db.query("convexUsage").first();
    if (doc) await ctx.db.replace("convexUsage", doc._id, usage);
    else await ctx.db.insert("convexUsage", usage);
    return null;
  },
});

export const current = query({
  args: {},
  returns: v.union(v.null(), actualUsageValidator),
  handler: async (ctx) => {
    await requireOperator(ctx);
    const doc = await ctx.db.query("convexUsage").first();
    if (!doc) return null;
    const { _id, _creationTime, ...usage } = doc;
    return usage;
  },
});
