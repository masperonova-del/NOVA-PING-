import {
  parseSebPayRefundEvent,
  verifySebPayWebhookSignature,
} from "../_shared/sebpay_refund_webhook.ts";
import { reconcileSebPayRefundEvent } from "../_shared/sebpay_refund_orchestrator.ts";

const json = (status: number, body: Record<string, unknown>) => new Response(
  JSON.stringify(body),
  {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
  },
);

Deno.serve(async (request: Request) => {
  if (request.method !== "POST") return json(405, { error: "method_not_allowed" });

  const currentSecret = Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET") ?? "";
  const previousSecret = Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS") ?? "";
  if (!currentSecret) return json(503, { error: "sandbox_webhook_not_configured" });

  const rawBody = new Uint8Array(await request.arrayBuffer());
  const verification = await verifySebPayWebhookSignature(
    rawBody,
    request.headers.get("X-SebPay-Webhook-Signature"),
    [currentSecret, previousSecret],
  );
  if (!verification.valid) return json(401, { error: "invalid_webhook_signature" });

  let event;
  try {
    event = parseSebPayRefundEvent(rawBody);
  } catch {
    return json(400, { error: "invalid_or_unsupported_refund_event" });
  }

  try {
    const result = await reconcileSebPayRefundEvent(
      event,
      rawBody,
      {
        supabaseUrl: Deno.env.get("SUPABASE_URL") ?? "",
        serviceRoleKey: Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "",
        providerAccountId: Deno.env.get("SEBPAY_TEST_PROVIDER_ACCOUNT_ID") ?? "",
        publicKey: Deno.env.get("SEBPAY_TEST_PUBLIC_KEY") ?? "",
        secretKey: Deno.env.get("SEBPAY_TEST_SECRET_KEY") ?? "",
      },
    );

    if (result.status === "processed" || result.status === "duplicate" || result.status === "ignored") {
      return json(200, { received: true, status: result.status });
    }
    // Unmatched and conflict outcomes are not acknowledged. They need operator
    // reconciliation and must not be mistaken for a completed financial event.
    return json(503, { error: "refund_event_not_durably_reconciled", status: result.status });
  } catch (error) {
    // Never return provider, database, or credential details to the caller.
    console.error(
      "sebpay refund reconciliation failed",
      error instanceof Error ? error.message : "unknown_error",
    );
    return json(503, { error: "refund_reconciliation_unavailable" });
  }
});
