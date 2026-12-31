import { withSupabase } from "npm:@supabase/server@1";

const headers = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers });
}

export default {
  fetch: withSupabase({ auth: "user" }, async (req, ctx) => {
    if (req.method !== "GET") return json({ error: "method_not_allowed" }, 405);

    const { data, error } = await ctx.supabase.rpc("billing_list_plans_v1");
    if (error) {
      console.error("billing-plans: read RPC failed", error.code);
      return json({ error: "catalog_unavailable" }, 503);
    }

    return json({ market: "GA", currency: "XAF", plans: data ?? [] });
  }),
};
