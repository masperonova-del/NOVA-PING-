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

    const url = new URL(req.url);
    const requestedLimit = Number(url.searchParams.get("limit") ?? "20");
    const limit = Number.isInteger(requestedLimit)
      ? Math.min(Math.max(requestedLimit, 1), 50)
      : 20;

    const billing = ctx.supabaseAdmin.schema("billing");
    const { data: orders, error: ordersError } = await billing
      .from("orders")
      .select(
        "id, plan_code_snapshot, duration_days_snapshot, market_code, currency, amount_minor, status, created_at, expires_at, paid_at"
      )
      .eq("user_id", userId)
      .order("created_at", { ascending: false })
      .limit(limit);

    if (ordersError) {
      console.error("billing-history: order history query failed");
      return json({ error: "history_unavailable" }, 503);
    }

    const orderIds = (orders ?? []).map((order) => order.id);
    if (!orderIds.length) return json({ orders: [] });

    const { data: transactions, error: transactionsError } = await billing
      .from("transactions")
      .select("id, order_id, amount_minor, currency, status, verified_at, created_at")
      .in("order_id", orderIds)
      .order("created_at", { ascending: false });

    if (transactionsError) {
      console.error("billing-history: transaction history query failed");
      return json({ error: "history_unavailable" }, 503);
    }

    const transactionsByOrder = new Map<string, unknown[]>();
    for (const transaction of transactions ?? []) {
      const current = transactionsByOrder.get(transaction.order_id) ?? [];
      current.push({
        amount_minor: transaction.amount_minor,
        currency: transaction.currency,
        status: transaction.status,
        verified_at: transaction.verified_at,
        created_at: transaction.created_at,
      });
      transactionsByOrder.set(transaction.order_id, current);
    }

    return json({
      orders: (orders ?? []).map((order) => ({
        id: order.id,
        plan: {
          code: order.plan_code_snapshot,
          duration_days: order.duration_days_snapshot,
        },
        market_code: order.market_code,
        currency: order.currency,
        amount_minor: order.amount_minor,
        status: order.status,
        created_at: order.created_at,
        expires_at: order.expires_at,
        paid_at: order.paid_at,
        transactions: transactionsByOrder.get(order.id) ?? [],
      })),
    });
  }),
};
