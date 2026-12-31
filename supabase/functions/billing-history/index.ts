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

    const url = new URL(req.url);
    const rawLimit = url.searchParams.get("limit");
    const parsedLimit = rawLimit === null ? 20 : Number(rawLimit);
    if (!Number.isInteger(parsedLimit)) {
      return json({ error: "invalid_limit" }, 400);
    }
    const limit = Math.min(Math.max(parsedLimit, 1), 50);

    const { data, error } = await ctx.supabase.rpc("billing_get_history_v1", {
      p_limit: limit,
    });
    if (error) {
      console.error("billing-history: read RPC failed", error.code);
      return json({ error: "history_unavailable" }, 503);
    }

    return json({ orders: data ?? [] });
  }),
};
