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
 * phone is refused here, unlike a storage URL, which anyone holding it can fetch.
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
    const apk = storageId && (await ctx.storage.get(storageId));
    if (!apk) return new Response("No promoted release", { status: 404 });
    // Streamed: the APK can outgrow the 64 MiB an HTTP action may hold in memory.
    return new Response(apk.stream(), {
      headers: {
        "Content-Type": "application/vnd.android.package-archive",
        "Cache-Control": "no-store",
      },
    });
  }),
});

export default http;
