import { createSebPayRefundWebhookHandler } from "../_shared/sebpay_refund_webhook_handler.ts";
import { reconcileSebPayRefundEvent } from "../_shared/sebpay_refund_orchestrator.ts";
import {
  parseSebPayRefundEvent,
  verifySebPayWebhookSignature,
} from "../_shared/sebpay_refund_webhook.ts";

const handler = createSebPayRefundWebhookHandler({
  getConfig: () => ({
    currentSecret: Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET") ?? "",
    previousSecret: Deno.env.get("SEBPAY_TEST_WEBHOOK_SECRET_PREVIOUS") ?? "",
    supabaseUrl: Deno.env.get("SUPABASE_URL") ?? "",
    serviceRoleKey: Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "",
    providerAccountId: Deno.env.get("SEBPAY_TEST_PROVIDER_ACCOUNT_ID") ?? "",
    publicKey: Deno.env.get("SEBPAY_TEST_PUBLIC_KEY") ?? "",
    secretKey: Deno.env.get("SEBPAY_TEST_SECRET_KEY") ?? "",
  }),
  verify: verifySebPayWebhookSignature,
  parse: parseSebPayRefundEvent,
  reconcile: reconcileSebPayRefundEvent,
  logError: (message, detail) => console.error(message, detail),
});

Deno.serve(handler);
