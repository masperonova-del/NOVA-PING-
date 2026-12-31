import { withSupabase } from "npm:@supabase/server@1.10.0";
import {
  jsonResponse,
  methodNotAllowed,
  parseHistoryLimit,
  rpcResponse,
} from "../_shared/billing-http.ts";

export default {
  fetch: withSupabase({ auth: "user" }, async (req, ctx) => {
    const methodError = methodNotAllowed(req);
    if (methodError) return methodError;

    const url = new URL(req.url);
    const parsedLimit = parseHistoryLimit(url.searchParams.get("limit"));
    if (!parsedLimit.ok) {
      return jsonResponse({ error: "invalid_limit" }, 400);
    }

    const result = await ctx.supabase.rpc("billing_get_history_v1", {
      p_limit: parsedLimit.value,
    });
    return rpcResponse(result, "history_unavailable", (data) => ({
      orders: data ?? [],
    }));
  }),
};
