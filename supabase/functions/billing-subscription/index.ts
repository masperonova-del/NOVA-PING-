import { withSupabase } from "npm:@supabase/server@1";

const JSON_HEADERS = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: JSON_HEADERS });
}

export default {
  fetch: withSupabase({ auth: "user" }, async (req, ctx) => {
    if (req.method !== "GET") {
      return json({ error: "method_not_allowed" }, 405);
    }

    const userId = ctx.userClaims?.id;
    if (!userId) return json({ error: "unauthorized" }, 401);

    const billing = ctx.supabaseAdmin.schema("billing");
    const { data: subscription, error } = await billing
      .from("subscriptions")
      .select("id, plan_id, status, starts_at, ends_at")
      .eq("user_id", userId)
      .order("ends_at", { ascending: false })
      .limit(1)
      .maybeSingle();

    if (error) {
      console.error("billing-subscription: subscription query failed");
      return json({ error: "subscription_unavailable" }, 503);
    }

    if (!subscription) return json({ subscription: null });

    const now = Date.now();
    const endsAt = Date.parse(subscription.ends_at);
    const startsAt = Date.parse(subscription.starts_at);
    const effectiveStatus =
      subscription.status === "revoked" ? "revoked" :
      endsAt <= now ? "expired" :
      startsAt > now ? "scheduled" : "active";

    const { data: plan, error: planError } = await billing
      .from("plans")
      .select("code, duration_days")
      .eq("id", subscription.plan_id)
      .maybeSingle();

    if (planError) {
      console.error("billing-subscription: plan lookup failed");
      return json({ error: "subscription_unavailable" }, 503);
    }

    return json({
      subscription: {
        status: effectiveStatus,
        starts_at: subscription.starts_at,
        ends_at: subscription.ends_at,
        plan: plan ?? null,
      },
    });
  }),
};
