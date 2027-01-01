import {
  parseSebPayRefundEvent,
  verifySebPayWebhookSignature,
  type VerifiedRefundEvent,
} from "./sebpay_refund_webhook.ts";
import {
  reconcileSebPayRefundEvent,
  type SebPayOrchestrationResult,
} from "./sebpay_refund_orchestrator.ts";

export interface SebPayWebhookConfig {
  currentSecret: string;
  previousSecret: string;
  supabaseUrl: string;
  serviceRoleKey: string;
  providerAccountId: string;
  publicKey: string;
  secretKey: string;
}

export interface SebPayWebhookDependencies {
  getConfig: () => SebPayWebhookConfig;
  verify: typeof verifySebPayWebhookSignature;
  parse: typeof parseSebPayRefundEvent;
  reconcile: (
    event: VerifiedRefundEvent,
    rawBody: Uint8Array,
    config: {
      supabaseUrl: string;
      serviceRoleKey: string;
      providerAccountId: string;
      publicKey: string;
      secretKey: string;
    },
  ) => Promise<SebPayOrchestrationResult>;
  logError?: (message: string, detail: string) => void;
}

function json(status: number, body: Record<string, unknown>): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
  });
}

/** Builds the HTTP handler with injectable dependencies for deterministic tests. */
export function createSebPayRefundWebhookHandler(
  dependencies: SebPayWebhookDependencies,
): (request: Request) => Promise<Response> {
  return async (request: Request): Promise<Response> => {
    if (request.method !== "POST") {
      return json(405, { error: "method_not_allowed" });
    }

    const config = dependencies.getConfig();
    if (!config.currentSecret) {
      return json(503, { error: "sandbox_webhook_not_configured" });
    }

    const rawBody = new Uint8Array(await request.arrayBuffer());
    const verification = await dependencies.verify(
      rawBody,
      request.headers.get("X-SebPay-Webhook-Signature"),
      [config.currentSecret, config.previousSecret],
    );
    if (!verification.valid) {
      return json(401, { error: "invalid_webhook_signature" });
    }

    let event: VerifiedRefundEvent;
    try {
      event = dependencies.parse(rawBody);
    } catch {
      return json(400, { error: "invalid_or_unsupported_refund_event" });
    }

    try {
      const result = await dependencies.reconcile(event, rawBody, {
        supabaseUrl: config.supabaseUrl,
        serviceRoleKey: config.serviceRoleKey,
        providerAccountId: config.providerAccountId,
        publicKey: config.publicKey,
        secretKey: config.secretKey,
      });

      if (result.status === "processed" || result.status === "duplicate" || result.status === "ignored") {
        return json(200, { received: true, status: result.status });
      }
      return json(503, {
        error: "refund_event_not_durably_reconciled",
        status: result.status,
      });
    } catch (error) {
      dependencies.logError?.(
        "sebpay refund reconciliation failed",
        error instanceof Error ? error.message : "unknown_error",
      );
      return json(503, { error: "refund_reconciliation_unavailable" });
    }
  };
}
