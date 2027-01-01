import {
  createSebPayRefundWebhookHandler,
  type SebPayWebhookConfig,
  type SebPayWebhookDependencies,
} from "./sebpay_refund_webhook_handler.ts";
import type { VerifiedRefundEvent } from "./sebpay_refund_webhook.ts";

const config: SebPayWebhookConfig = {
  currentSecret: "test-current-secret",
  previousSecret: "test-previous-secret",
  supabaseUrl: "https://supabase.invalid",
  serviceRoleKey: "test-service-role-key",
  providerAccountId: "test-account-id",
  publicKey: "pk_test_placeholder",
  secretKey: "sk_test_placeholder",
};

const event = {
  eventId: "evt_test_001",
  providerRefundId: "refund_test_001",
  originalTransactionId: "payment_test_001",
  originalExternalReference: "order_test_001",
  externalReference: "order_test_001",
  outcome: "succeeded",
  refundAmount: 250,
  refundCurrency: "XAF",
  aggregateRefundStatus: "partial",
  aggregateRefundAmount: 250,
  aggregateRefundCurrency: "XAF",
  checkoutSessionId: null,
} as VerifiedRefundEvent;

function setup(overrides: Partial<SebPayWebhookDependencies> = {}) {
  const calls = { verify: 0, parse: 0, reconcile: 0, logged: 0 };
  const dependencies: SebPayWebhookDependencies = {
    getConfig: () => config,
    verify: async () => {
      calls.verify++;
      return { valid: true, timestamp: 1 };
    },
    parse: () => {
      calls.parse++;
      return event;
    },
    reconcile: async () => {
      calls.reconcile++;
      return { status: "processed", details: {} };
    },
    logError: () => {
      calls.logged++;
    },
    ...overrides,
  };
  return { handler: createSebPayRefundWebhookHandler(dependencies), calls };
}

function request(method = "POST") {
  return new Request("https://local.invalid/sebpay-refund-webhook", {
    method,
    headers: { "X-SebPay-Webhook-Signature": "test-signature" },
    body: method === "POST" ? '{"test":true}' : undefined,
  });
}

Deno.test("rejects non-POST methods before reading config or body", async () => {
  let configReads = 0;
  const { handler } = setup({ getConfig: () => { configReads++; return config; } });
  const response = await handler(request("GET"));
  if (response.status !== 405 || configReads !== 0) throw new Error("method guard failed");
});

Deno.test("fails closed when webhook secret is not configured", async () => {
  const { handler, calls } = setup({ getConfig: () => ({ ...config, currentSecret: "" }) });
  const response = await handler(request());
  if (response.status !== 503 || calls.verify !== 0 || calls.reconcile !== 0) {
    throw new Error("missing-secret guard failed");
  }
});

Deno.test("rejects oversized webhook bodies before signature verification", async () => {
  const { handler, calls } = setup();
  const oversized = new Request("https://local.invalid/sebpay-refund-webhook", {
    method: "POST",
    headers: { "X-SebPay-Webhook-Signature": "test-signature" },
    body: "x".repeat(256 * 1024 + 1),
  });
  const response = await handler(oversized);
  const body = await response.json();
  if (response.status !== 413 || body.error !== "webhook_body_too_large"
    || calls.verify !== 0 || calls.parse !== 0 || calls.reconcile !== 0) {
    throw new Error("oversized webhook body must be rejected before processing");
  }
});

Deno.test("rejects invalid signatures without parsing or reconciling", async () => {
  const { handler, calls } = setup({
    verify: async () => ({ valid: false, timestamp: null, reason: "invalid_signature" }),
  });
  const response = await handler(request());
  if (response.status !== 401 || calls.parse !== 0 || calls.reconcile !== 0) {
    throw new Error("signature guard failed");
  }
});

Deno.test("rejects malformed events after valid signature", async () => {
  const { handler, calls } = setup({ parse: () => { calls.parse++; throw new Error("bad payload"); } });
  const response = await handler(request());
  if (response.status !== 400 || calls.reconcile !== 0) throw new Error("payload guard failed");
});

Deno.test("acknowledges only durable terminal outcomes", async () => {
  for (const status of ["processed", "duplicate", "ignored"] as const) {
    const { handler } = setup({
      reconcile: async () => ({ status, details: {} }),
    });
    const response = await handler(request());
    const body = await response.json();
    if (response.status !== 200 || body.status !== status || body.received !== true) {
      throw new Error(`durable outcome ${status} was not acknowledged`);
    }
  }
});

Deno.test("does not acknowledge unmatched or conflicting events", async () => {
  for (const status of ["unmatched", "conflict"] as const) {
    const { handler } = setup({
      reconcile: async () => ({ status, details: {} }),
    });
    const response = await handler(request());
    if (response.status !== 503) throw new Error(`${status} event must not be acknowledged`);
  }
});

Deno.test("hides reconciliation errors from the HTTP response and logs only server-side", async () => {
  const { handler, calls } = setup({
    reconcile: async () => { throw new Error("sensitive internal detail"); },
  });
  const response = await handler(request());
  const body = await response.text();
  if (response.status !== 503 || body.includes("sensitive internal detail") || calls.logged !== 1) {
    throw new Error("reconciliation error handling failed");
  }
});
