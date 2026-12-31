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

    // V1 market is fixed to Gabon until market selection is designed and validated.
    const marketCode = "GA";
    const currency = "XAF";
    const now = new Date().toISOString();
    const billing = ctx.supabaseAdmin.schema("billing");

    const { data: plans, error: plansError } = await billing
      .from("plans")
      .select("id, code, duration_days")
      .eq("active", true)
      .order("duration_days", { ascending: true });

    if (plansError) {
      console.error("billing-plans: plan catalogue query failed");
      return json({ error: "catalog_unavailable" }, 503);
    }

    if (!plans?.length) return json({ market: marketCode, currency, plans: [] });

    const planIds = plans.map((plan) => plan.id);
    const { data: prices, error: pricesError } = await billing
      .from("plan_prices")
      .select("plan_id, amount_minor, valid_from, valid_until")
      .in("plan_id", planIds)
      .eq("market_code", marketCode)
      .eq("currency", currency)
      .eq("active", true)
      .lte("valid_from", now);

    if (pricesError) {
      console.error("billing-plans: price catalogue query failed");
      return json({ error: "catalog_unavailable" }, 503);
    }

    const validPrices = (prices ?? []).filter((price) =>
      price.valid_until === null || price.valid_until > now
    );
    const priceByPlan = new Map(validPrices.map((price) => [price.plan_id, price]));

    const availablePlans = plans.flatMap((plan) => {
      const price = priceByPlan.get(plan.id);
      if (!price) return [];
      return [{
        code: plan.code,
        duration_days: plan.duration_days,
        amount_minor: price.amount_minor,
        currency,
      }];
    });

    return json({ market: marketCode, currency, plans: availablePlans });
  }),
};
