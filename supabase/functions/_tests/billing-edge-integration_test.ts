import {
  assertEquals,
  assert,
} from "jsr:@std/assert";
import BillingPlans from "../../billing-plans/index.ts";
import BillingSubscription from "../../billing-subscription/index.ts";
import BillingHistory from "../../billing-history/index.ts";
import {
  createUserToken,
  installTestSupabaseEnv,
  testSupabaseEnv,
} from "./utils/supabase_env.ts";

type RpcCall = {
  name: string;
  body: Record<string, unknown>;
  authorization: string | null;
};

const TEST_USER_A = "11111111-1111-4111-8111-111111111111";
const TEST_USER_B = "22222222-2222-4222-8222-222222222222";
const plansUrl = `${testSupabaseEnv.url}/functions/v1/billing-plans`;
const subscriptionUrl = `${testSupabaseEnv.url}/functions/v1/billing-subscription`;
const historyUrl = `${testSupabaseEnv.url}/functions/v1/billing-history`;

Deno.test("authenticated Billing Edge Functions integration contract", async () => {
  const restoreEnv = installTestSupabaseEnv();
  const originalFetch = globalThis.fetch;
  const calls: RpcCall[] = [];

  globalThis.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const request = new Request(input, init);
    const url = new URL(request.url);

    if (url.origin !== testSupabaseEnv.url) {
      throw new Error(`Unexpected external network request: ${url.origin}`);
    }

    if (url.pathname.startsWith("/rest/v1/rpc/")) {
      const name = url.pathname.split("/").at(-1)!;
      const body = request.method === "POST"
        ? await request.json() as Record<string, unknown>
        : {};
      calls.push({
        name,
        body,
        authorization: request.headers.get("authorization"),
      });

      const payload: Record<string, unknown> = {
        billing_list_plans_v1: [
          { code: "weekly", duration_days: 7, amount_minor: 1200, currency: "XAF" },
        ],
        billing_get_subscription_v1: null,
        billing_get_history_v1: [],
      };
      if (!(name in payload)) {
        return Response.json({ code: "PGRST202", message: "missing rpc" }, { status: 404 });
      }
      return Response.json(payload[name]);
    }

    if (url.pathname === "/auth/v1/user") {
      return Response.json({ id: TEST_USER_A, aud: "authenticated", role: "authenticated" });
    }

    throw new Error(`Unexpected Supabase request: ${request.method} ${url.pathname}`);
  };

  try {
    const tokenA = await createUserToken(TEST_USER_A);
    const tokenB = await createUserToken(TEST_USER_B);
    const authHeadersA = {
      apikey: testSupabaseEnv.publishableKeys.default,
      Authorization: `Bearer ${tokenA}`,
    };
    const authHeadersB = {
      apikey: testSupabaseEnv.publishableKeys.default,
      Authorization: `Bearer ${tokenB}`,
    };

    // Missing bearer token must be rejected before any RPC request.
    const unauthenticated = await BillingPlans.fetch(new Request(plansUrl));
    assert(unauthenticated.status >= 400, "missing token must be rejected");
    assertEquals(calls.length, 0, "unauthenticated request must not reach RPC");

    // Plans: authenticated JWT reaches only the fixed catalogue RPC.
    const plansResponse = await BillingPlans.fetch(new Request(plansUrl, {
      headers: authHeadersA,
    }));
    assertEquals(plansResponse.status, 200, "plans status");
    assertEquals(await plansResponse.json(), {
      market: "GA",
      currency: "XAF",
      plans: [{ code: "weekly", duration_days: 7, amount_minor: 1200, currency: "XAF" }],
    }, "plans response");
    assertEquals(calls.at(-1)?.name, "billing_list_plans_v1", "plans RPC");
    assertEquals(calls.at(-1)?.authorization, `Bearer ${tokenA}`, "user A JWT forwarded");

    // Subscription: null is a valid empty state.
    const subscriptionResponse = await BillingSubscription.fetch(new Request(subscriptionUrl, {
      headers: authHeadersB,
    }));
    assertEquals(subscriptionResponse.status, 200, "subscription status");
    assertEquals(await subscriptionResponse.json(), { subscription: null }, "empty subscription");
    assertEquals(calls.at(-1)?.name, "billing_get_subscription_v1", "subscription RPC");
    assertEquals(calls.at(-1)?.authorization, `Bearer ${tokenB}`, "user B JWT forwarded");

    // History rejects invalid values before reaching PostgREST.
    const beforeInvalidLimit = calls.length;
    const invalidLimit = await BillingHistory.fetch(new Request(`${historyUrl}?limit=1.5`, {
      headers: authHeadersA,
    }));
    assertEquals(invalidLimit.status, 400, "invalid limit status");
    assertEquals(calls.length, beforeInvalidLimit, "invalid limit must not call RPC");

    // Oversized valid integer is clamped server-side to 50.
    const historyResponse = await BillingHistory.fetch(new Request(`${historyUrl}?limit=500`, {
      headers: authHeadersA,
    }));
    assertEquals(historyResponse.status, 200, "history status");
    assertEquals(await historyResponse.json(), { orders: [] }, "empty history");
    assertEquals(calls.at(-1)?.name, "billing_get_history_v1", "history RPC");
    assertEquals(calls.at(-1)?.body, { p_limit: 50 }, "history upper bound");
    assertEquals(calls.at(-1)?.authorization, `Bearer ${tokenA}`, "history user JWT forwarded");

    // The same endpoint must not accept writes, even with a valid user token.
    const beforeMethod = calls.length;
    const postResponse = await BillingHistory.fetch(new Request(historyUrl, {
      method: "POST",
      headers: { ...authHeadersA, "content-type": "application/json" },
      body: JSON.stringify({ user_id: TEST_USER_B }),
    }));
    assertEquals(postResponse.status, 405, "POST status");
    assertEquals(calls.length, beforeMethod, "POST must not call RPC");

    // A backend error must be hidden behind the stable public error contract.
    globalThis.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(input, init);
      if (request.url.includes("/rest/v1/rpc/billing_get_history_v1")) {
        return Response.json(
          { code: "42501", message: "internal permission details must not leak" },
          { status: 403 },
        );
      }
      throw new Error(`Unexpected request in error test: ${request.url}`);
    };
    const failedHistory = await BillingHistory.fetch(new Request(historyUrl, {
      headers: authHeadersA,
    }));
    assertEquals(failedHistory.status, 503, "RPC failure status");
    assertEquals(await failedHistory.json(), { error: "history_unavailable" }, "generic RPC error");
  } finally {
    globalThis.fetch = originalFetch;
    restoreEnv();
  }
});
