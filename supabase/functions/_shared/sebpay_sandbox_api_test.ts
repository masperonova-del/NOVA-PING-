import {
  assertSebPayRefundMatchesOriginalPayment,
  readSebPaySandboxPayment,
  type SebPayPaymentSnapshot,
} from "./sebpay_sandbox_api.ts";
import { parseSebPayRefundEvent } from "./sebpay_refund_webhook.ts";

const encoder = new TextEncoder();

function refundEvent() {
  return parseSebPayRefundEvent(encoder.encode(JSON.stringify({
    event_id: "evt_sandbox_001",
    event: "refund.approved",
    transaction_id: "sb_refund_001",
    external_reference: "NOVA-ORDER-001",
    status: "approved",
    amount: 250,
    currency: "XAF",
    refund: {
      original_transaction_id: "sb_payment_001",
      original_external_reference: "NOVA-ORDER-001",
      reason: "customer_request",
      payment_refund: { status: "partial", amount: 250, currency: "XAF" },
    },
  })));
}

function mockFetcher(data: Record<string, unknown>, inspect?: (url: string, init?: RequestInit) => void) {
  return async (input: RequestInfo | URL, init?: RequestInit) => {
    inspect?.(String(input), init);
    return new Response(JSON.stringify({ success: true, data, message: "ok" }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
}

Deno.test("reads collection only from the pinned SebPay sandbox host", async () => {
  let inspected = false;
  const snapshot = await readSebPaySandboxPayment(
    "collection",
    "sb_payment_001",
    "pk_test_synthetic",
    "sk_test_synthetic",
    mockFetcher({
      transaction_id: "sb_payment_001",
      external_reference: "NOVA-ORDER-001",
      status: "approved",
      amount: 1000,
      currency: "XAF",
      refund: { status: "partial", amount: 250, currency: "XAF" },
    }, (url, init) => {
      inspected = true;
      if (url !== "https://api.sandbox.sebpay.africa/api/v1/collections/sb_payment_001") {
        throw new Error("collection request escaped the pinned sandbox origin");
      }
      const headers = new Headers(init?.headers);
      if (headers.get("X-Public-Key") !== "pk_test_synthetic"
        || headers.get("X-Secret-Key") !== "sk_test_synthetic") {
        throw new Error("sandbox credentials were not sent in the expected headers");
      }
      if (init?.method !== "GET") throw new Error("reconciliation must be read-only");
    }),
  );
  if (!inspected || snapshot.paymentStatus !== "approved" || snapshot.transactionId !== "sb_payment_001") {
    throw new Error("collection snapshot was not normalized correctly");
  }
});

Deno.test("reads hosted checkout using transaction_status", async () => {
  const snapshot = await readSebPaySandboxPayment(
    "checkout",
    "session/with spaces",
    "pk_test_synthetic",
    "sk_test_synthetic",
    mockFetcher({
      id: "session/with spaces",
      transaction_id: "sb_payment_001",
      transaction_status: "approved",
      external_reference: "NOVA-ORDER-001",
      amount: 1000,
      currency: "XAF",
      refund: { status: "partial", amount: 250, currency: "XAF" },
    }, (url) => {
      if (url !== "https://api.sandbox.sebpay.africa/api/v1/checkout/sessions/session%2Fwith%20spaces") {
        throw new Error("checkout lookup path was not safely encoded");
      }
    }),
  );
  if (snapshot.kind !== "checkout" || snapshot.paymentStatus !== "approved") {
    throw new Error("checkout snapshot was not normalized correctly");
  }
});

Deno.test("rejects non-test keys before making a request", async () => {
  let called = false;
  try {
    await readSebPaySandboxPayment(
      "collection",
      "payment",
      "pk_live_not-allowed",
      "sk_live_not-allowed",
      async () => {
        called = true;
        return new Response("{}");
      },
    );
  } catch (error) {
    if (!(error instanceof Error) || error.message !== "sandbox_test_keys_required") throw error;
  }
  if (called) throw new Error("live key prefix must be rejected before network access");
});

Deno.test("matches the original approved payment and aggregate refund state", () => {
  const snapshot: SebPayPaymentSnapshot = {
    kind: "collection",
    transactionId: "sb_payment_001",
    externalReference: "NOVA-ORDER-001",
    paymentStatus: "approved",
    amount: 1000,
    currency: "XAF",
    refund: { status: "partial", amount: 250, currency: "XAF" },
  };
  assertSebPayRefundMatchesOriginalPayment(snapshot, refundEvent());
});

Deno.test("rejects a different original payment or aggregate refund state", () => {
  const event = refundEvent();
  const mismatched: SebPayPaymentSnapshot = {
    kind: "collection",
    transactionId: "another_payment",
    externalReference: "NOVA-ORDER-001",
    paymentStatus: "approved",
    amount: 1000,
    currency: "XAF",
    refund: { status: "partial", amount: 250, currency: "XAF" },
  };
  let rejected = false;
  try {
    assertSebPayRefundMatchesOriginalPayment(mismatched, event);
  } catch {
    rejected = true;
  }
  if (!rejected) throw new Error("different original payment must be rejected");
});
