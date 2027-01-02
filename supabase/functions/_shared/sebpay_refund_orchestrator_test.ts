import {
  reconcileSebPayRefundEvent,
  type SebPayOrchestrationConfig,
} from "./sebpay_refund_orchestrator.ts";
import { parseSebPayRefundEvent } from "./sebpay_refund_webhook.ts";

const encoder = new TextEncoder();
const config: SebPayOrchestrationConfig = {
  supabaseUrl: "https://project.example.supabase.co",
  serviceRoleKey: "service-role-test-only",
  providerAccountId: "11111111-1111-4111-8111-111111111111",
  publicKey: "pk_test_synthetic",
  secretKey: "sk_test_synthetic",
};

function event(checkoutSessionId?: string) {
  return parseSebPayRefundEvent(encoder.encode(JSON.stringify({
    event_id: "evt_sandbox_orchestration_01",
    event: "refund.approved",
    transaction_id: "sebpay_refund_01",
    external_reference: "NOVA-ORDER-01",
    status: "approved",
    amount: 250,
    currency: "XAF",
    ...(checkoutSessionId ? { checkout_session_id: checkoutSessionId } : {}),
    refund: {
      original_transaction_id: "sebpay_payment_01",
      original_external_reference: "NOVA-ORDER-01",
      reason: "customer_request",
      payment_refund: { status: "partial", amount: 250, currency: "XAF" },
    },
  })));
}

function contextValue(options: { wrongRefundAmount?: boolean } = {}) {
  return {
    status: "matched",
    account: { id: config.providerAccountId, provider_code: "sebpay", environment: "test", active: true },
    refund: {
      id: "22222222-2222-4222-8222-222222222222",
      transaction_id: "33333333-3333-4333-8333-333333333333",
      provider_account_id: config.providerAccountId,
      provider_refund_id: "sebpay_refund_01",
      amount_minor: options.wrongRefundAmount ? 300 : 250,
      currency: "XAF",
      status: "pending",
    },
    transaction: {
      id: "33333333-3333-4333-8333-333333333333",
      order_id: "44444444-4444-4444-8444-444444444444",
      provider_account_id: config.providerAccountId,
      provider_transaction_id: "sebpay_payment_01",
      amount_minor: 1000,
      currency: "XAF",
      status: "succeeded",
    },
    order: {
      id: "44444444-4444-4444-8444-444444444444",
      provider_account_id: config.providerAccountId,
      provider_code: "sebpay",
      provider_reference: "NOVA-ORDER-01",
      provider_payment_kind: "checkout",
      provider_checkout_session_id: "trusted-session-01",
      amount_minor: 1000,
      currency: "XAF",
      status: "paid",
    },
  };
}

function successfulFetcher(options: { missingRefund?: boolean; wrongPayment?: boolean; wrongRefundAmount?: boolean; rpcStatus?: "processed" | "quarantined" } = {}) {
  let rpcCalls = 0;
  let checkoutLookup = "";
  const fetcher = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const url = new URL(String(input));
    if (url.hostname === "api.sandbox.sebpay.africa") {
      checkoutLookup = url.pathname;
      return new Response(JSON.stringify({
        success: true,
        data: {
          transaction_id: options.wrongPayment ? "different-payment" : "sebpay_payment_01",
          transaction_status: "approved",
          external_reference: "NOVA-ORDER-01",
          amount: 1000,
          currency: "XAF",
          refund: { status: "partial", amount: 250, currency: "XAF" },
        },
      }), { status: 200 });
    }
    if (url.pathname.endsWith("/get_sebpay_refund_context_v1")) {
      return new Response(JSON.stringify(options.missingRefund
        ? { status: "unmatched" }
        : contextValue(options)), { status: 200 });
    }
    if (url.pathname.endsWith("/process_verified_sebpay_refund_event_v3")) {
      rpcCalls++;
      if (init?.method !== "POST") throw new Error("RPC must be POST");
      return new Response(JSON.stringify({ status: options.rpcStatus ?? "processed", reconciled: true }), { status: 200 });
    }
    throw new Error("unexpected request path " + url.pathname);
  };
  return { fetcher, get rpcCalls() { return rpcCalls; }, get checkoutLookup() { return checkoutLookup; } };
}

Deno.test("reconciles only after trusted local identity and sandbox snapshot match", async () => {
  const mock = successfulFetcher();
  const raw = encoder.encode('{"synthetic":"signed-event"}');
  const result = await reconcileSebPayRefundEvent(event(), raw, config, { fetcher: mock.fetcher });
  if (result.status !== "processed" || mock.rpcCalls !== 1) {
    throw new Error("fully reconciled event must call RPC exactly once");
  }
  if (!mock.checkoutLookup.endsWith("/checkout/sessions/trusted-session-01")) {
    throw new Error("checkout lookup must use persisted local session, not webhook input");
  }
});

Deno.test("preserves the durable quarantine result for manual review", async () => {
  const mock = successfulFetcher({ rpcStatus: "quarantined" });
  const result = await reconcileSebPayRefundEvent(
    event(),
    encoder.encode('{"synthetic":"quarantined-event"}'),
    config,
    { fetcher: mock.fetcher },
  );
  if (result.status !== "quarantined"
    || result.details.reconciled !== true
    || mock.rpcCalls !== 1) {
    throw new Error("quarantined RPC outcome must be preserved with reconciliation context");
  }
});

Deno.test("does not call RPC when provider original payment differs", async () => {
  const mock = successfulFetcher({ wrongPayment: true });
  let rejected = false;
  try {
    await reconcileSebPayRefundEvent(event(), encoder.encode("{}"), config, { fetcher: mock.fetcher });
  } catch {
    rejected = true;
  }
  if (!rejected || mock.rpcCalls !== 0) {
    throw new Error("payment mismatch must fail closed before RPC");
  }
});

Deno.test("does not call RPC when refund has no account-scoped local match", async () => {
  const mock = successfulFetcher({ missingRefund: true });
  const result = await reconcileSebPayRefundEvent(
    event(),
    encoder.encode("{}"),
    config,
    { fetcher: mock.fetcher },
  );
  if (result.status !== "unmatched" || mock.rpcCalls !== 0) {
    throw new Error("unmatched refund must remain unacknowledged and never call RPC");
  }
});

Deno.test("does not call RPC when individual refund amount differs from local ledger", async () => {
  const mock = successfulFetcher({ wrongRefundAmount: true });
  let rejected = false;
  try {
    await reconcileSebPayRefundEvent(event(), encoder.encode("{}"), config, { fetcher: mock.fetcher });
  } catch {
    rejected = true;
  }
  if (!rejected || mock.rpcCalls !== 0) {
    throw new Error("individual refund amount mismatch must fail before RPC");
  }
});
