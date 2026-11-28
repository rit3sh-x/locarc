import { httpRouter } from "convex/server";
import { internal } from "./_generated/api";
import type { Id } from "./_generated/dataModel";
import { httpAction } from "./_generated/server";
import { authComponent, createAuth } from "./auth";
import { errorCode } from "./lib/errors";
import { APK_PATH } from "./releases";

const http = httpRouter();
authComponent.registerRoutes(http, createAuth);

/**
 * The promoted APK, for the Receiver whose token comes with the request: a removed or re-paired
 * phone is refused here. An active one is sent on to the stored file, not handed its bytes: an
 * HTTP action's reply stops at 20 MiB and the APK is larger. That file's URL works for whoever
 * holds it, so a phone removed later can still fetch this one build, never a newer one.
 */
http.route({
  path: APK_PATH,
  method: "GET",
  handler: httpAction(async (ctx) => {
    let storageId: Id<"_storage"> | null;
    try {
      storageId = await ctx.runQuery(internal.releases.apkForReceiver, {});
    } catch (e) {
      const code = errorCode(e);
      if (code === null) throw e;
      return new Response(code, { status: code === "REVOKED" ? 403 : 401 });
    }
    const url = storageId && (await ctx.storage.getUrl(storageId));
    if (!url) return new Response("No promoted release", { status: 404 });
    return new Response(null, {
      status: 302,
      headers: { Location: url, "Cache-Control": "no-store" },
    });
  }),
});

export default http;
