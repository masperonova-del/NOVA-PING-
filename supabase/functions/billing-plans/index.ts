import { withSupabase } from "npm:@supabase/server@1";
import { jsonResponse, methodNotAllowed, rpcResponse } from "../_shared/billing-http.ts";

export default {
  fetch: withSupabase({ auth: "user" }, async (req, ctx) => {
    const methodError = methodNotAllowed(req);
    if (methodError) return methodError;

    const result = await ctx.supabase.rpc("billing_list_plans_v1");
    return rpcResponse(result, "catalog_unavailable", (data) => ({
      market: "GA",
      currency: "XAF",
      plans: data ?? [],
    }));
  }),
};
