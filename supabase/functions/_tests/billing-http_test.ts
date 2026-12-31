import {
  assertEquals,
  assert,
} from "jsr:@std/assert@1.0.19";
import {
  jsonResponse,
  methodNotAllowed,
  parseHistoryLimit,
  rpcResponse,
} from "../_shared/billing-http.ts";

function assertEqualsLocal<T>(actual: T, expected: T, message: string): void {
  if (JSON.stringify(actual) !== JSON.stringify(expected)) {
    throw new Error(`${message}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`);
  }
}

Deno.test("GET is the only accepted method", () => {
  assertEqualsLocal(methodNotAllowed(new Request("https://example.test", { method: "GET" })), null, "GET");
  for (const method of ["POST", "PUT", "PATCH", "DELETE"]) {
    const response = methodNotAllowed(new Request("https://example.test", { method }));
    assert(response instanceof Response, `${method} must be rejected`);
    assertEqualsLocal(response.status, 405, `${method} status`);
    assertEqualsLocal(response.headers.get("cache-control"), "no-store", "no-store header");
  }
});

Deno.test("history limit defaults to 20 and clamps to 1..50", () => {
  assertEqualsLocal(parseHistoryLimit(null), { ok: true, value: 20 }, "default");
  assertEqualsLocal(parseHistoryLimit("1"), { ok: true, value: 1 }, "minimum");
  assertEqualsLocal(parseHistoryLimit("50"), { ok: true, value: 50 }, "maximum");
  assertEqualsLocal(parseHistoryLimit("0"), { ok: true, value: 1 }, "lower clamp");
  assertEqualsLocal(parseHistoryLimit("-8"), { ok: true, value: 1 }, "negative clamp");
  assertEqualsLocal(parseHistoryLimit("500"), { ok: true, value: 50 }, "upper clamp");
});

Deno.test("history limit rejects malformed and unsafe values", () => {
  for (const raw of ["", "1.5", "abc", "1e2", "9007199254740992"]) {
    assertEqualsLocal(parseHistoryLimit(raw), { ok: false }, `reject ${raw}`);
  }
});

Deno.test("RPC errors become generic no-store 503 responses", async () => {
  const response = rpcResponse(
    { data: null, error: { code: "42501" } },
    "history_unavailable",
    (data) => ({ orders: data ?? [] }),
  );
  assertEqualsLocal(response.status, 503, "status");
  assertEqualsLocal(response.headers.get("cache-control"), "no-store", "cache header");
  assertEqualsLocal(await response.json(), { error: "history_unavailable" }, "generic error body");
});

Deno.test("successful RPC data is shaped without leaking error details", async () => {
  const response = rpcResponse(
    { data: [{ status: "paid" }], error: null },
    "history_unavailable",
    (data) => ({ orders: data ?? [] }),
  );
  assertEqualsLocal(response.status, 200, "status");
  assertEqualsLocal(await response.json(), { orders: [{ status: "paid" }] }, "response body");
});

Deno.test("all endpoints require user auth and call only their fixed read RPC", async () => {
  const cases = [
    ["billing-plans/index.ts", "billing_list_plans_v1"],
    ["billing-subscription/index.ts", "billing_get_subscription_v1"],
    ["billing-history/index.ts", "billing_get_history_v1"],
  ] as const;

  for (const [file, rpc] of cases) {
    const source = await Deno.readTextFile(`supabase/functions/${file}`);
    assert(source.includes('withSupabase({ auth: "user" }'), `${file}: user auth wrapper`);
    assert(source.includes(`ctx.supabase.rpc("${rpc}"`), `${file}: fixed read RPC`);
    assert(!/user_id|userId|service_role|provider_reference|provider_transaction_id|payload/i.test(source),
      `${file}: must not accept user identity or expose privileged/provider fields`);
  }
});

Deno.test("JSON helper emits stable content type and no-store cache policy", async () => {
  const response = jsonResponse({ ok: true });
  assertEqualsLocal(response.headers.get("content-type"), "application/json; charset=utf-8", "content type");
  assertEqualsLocal(response.headers.get("cache-control"), "no-store", "cache control");
  assertEqualsLocal(await response.json(), { ok: true }, "body");
});
