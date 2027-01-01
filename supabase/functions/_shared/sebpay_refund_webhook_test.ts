import {
  parseSebPayRefundEvent,
  verifySebPayWebhookSignature,
} from "./sebpay_refund_webhook.ts";

const encoder = new TextEncoder();
const secret = "test-only-sebpay-webhook-secret";
const timestamp = "1800000000";

async function sign(body: Uint8Array, key = secret): Promise<string> {
  const cryptoKey = await crypto.subtle.importKey(
    "raw",
    encoder.encode(key),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const prefix = encoder.encode(`${timestamp}.`);
  const message = new Uint8Array(prefix.length + body.length);
  message.set(prefix);
  message.set(body, prefix.length);
  const digest = new Uint8Array(await crypto.subtle.sign("HMAC", cryptoKey, message));
  return Array.from(digest, (byte) => byte.toString(16).padStart(2, "0")).join("");
}

function refundPayload(overrides: Record<string, unknown> = {}): Uint8Array {
  return encoder.encode(JSON.stringify({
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
    ...overrides,
  }));
}

Deno.test("accepts exact raw-body HMAC signature", async () => {
  const body = refundPayload();
  const signature = await sign(body);
  const result = await verifySebPayWebhookSignature(
    body,
    `t=${timestamp},v1=${signature}`,
    [secret],
    Number(timestamp),
  );
  if (!result.valid) throw new Error(`expected valid signature, got ${result.reason}`);
});

Deno.test("accepts previous secret during rotation", async () => {
  const body = refundPayload();
  const signature = await sign(body, "previous-test-secret");
  const result = await verifySebPayWebhookSignature(
    body,
    `t=${timestamp},v1=${signature}`,
    [secret, "previous-test-secret"],
    Number(timestamp),
  );
  if (!result.valid) throw new Error("expected previous rotation secret to verify");
});

Deno.test("rejects body re-serialization or mutation", async () => {
  const body = refundPayload();
  const signature = await sign(body);
  const changed = encoder.encode(new TextDecoder().decode(body) + " ");
  const result = await verifySebPayWebhookSignature(
    changed,
    `t=${timestamp},v1=${signature}`,
    [secret],
    Number(timestamp),
  );
  if (result.valid) throw new Error("mutated body must not verify");
});

Deno.test("rejects timestamps outside the five-minute window", async () => {
  const body = refundPayload();
  const signature = await sign(body);
  const result = await verifySebPayWebhookSignature(
    body,
    `t=${timestamp},v1=${signature}`,
    [secret],
    Number(timestamp) + 301,
  );
  if (result.reason !== "stale_timestamp") throw new Error("stale timestamp was not rejected");
});

Deno.test("accepts two v1 signatures during rotation", async () => {
  const body = refundPayload();
  const current = await sign(body);
  const previous = await sign(body, "previous-test-secret");
  const result = await verifySebPayWebhookSignature(
    body,
    `t=${timestamp},v1=${current},v1=${previous}`,
    [secret, "previous-test-secret"],
    Number(timestamp),
  );
  if (!result.valid) throw new Error("dual v1 rotation header should verify");
});

Deno.test("maps refund.approved and its own transaction_id", () => {
  const parsed = parseSebPayRefundEvent(refundPayload());
  if (parsed.outcome !== "succeeded" || parsed.providerRefundId !== "sb_refund_001") {
    throw new Error("refund.approved mapping is incorrect");
  }
  if (parsed.originalTransactionId !== "sb_payment_001") {
    throw new Error("original payment identity is incorrect");
  }
});

Deno.test("maps refund.rejected to failed", () => {
  const payload = refundPayload({
    event: "refund.rejected",
    status: "rejected",
  });
  const parsed = parseSebPayRefundEvent(payload);
  if (parsed.outcome !== "failed") throw new Error("refund.rejected must map to failed");
});

Deno.test("rejects ordinary payment and dispute events", () => {
  const payload = refundPayload({ event: "collection.approved" });
  let rejected = false;
  try {
    parseSebPayRefundEvent(payload);
  } catch {
    rejected = true;
  }
  if (!rejected) throw new Error("non-refund event must not be accepted");
});
