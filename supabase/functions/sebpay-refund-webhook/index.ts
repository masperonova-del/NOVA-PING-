import {
  parseSebPayRefundEvent,
  verifySebPayWebhookSignature,
} from "../_shared/sebpay_refund_webhook.ts";

const json = (status: number, body: Record<string, unknown>) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });

Deno.serve(async (request: Request) => {
  if (request.method !== "POST") {
    return json(405, { error: "method_not_allowed" });
  }

  // This endpoint is deliberately sandbox-gated and does not acknowledge events
  // until API reconciliation has been implemented and reviewed.
  const currentSecret = Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET") ?? "";
  const previousSecret = Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS") ?? "";
  if (!currentSecret) {
    return json(503, { error: "sandbox_webhook_not_configured" });
  }

  const rawBody = new Uint8Array(await request.arrayBuffer());
  const verification = await verifySebPayWebhookSignature(
    rawBody,
    request.headers.get("X-SebPay-Webhook-Signature"),
    [currentSecret, previousSecret],
  );
  if (!verification.valid) {
    return json(401, { error: "invalid_webhook_signature" });
  }

  let event;
  try {
    event = parseSebPayRefundEvent(rawBody);
  } catch {
    return json(400, { error: "invalid_or_unsupported_refund_event" });
  }

  // BLOCKING SAFETY GATE:
  // SebPay's public docs describe separate reads for collections and checkout
  // sessions, but the sandbox API origin and exact refund reconciliation
  // semantics must be confirmed before any database mutation is permitted.
  // In particular, the signed event's transaction_id is the refund ID while
  // refund.original_transaction_id identifies the original payment.
  // Do not call the Billing RPC until that original payment is re-read and
  // matched, and the configured provider account is resolved server-side.
  void event;
  return json(503, { error: "refund_reconciliation_not_enabled" });
});
