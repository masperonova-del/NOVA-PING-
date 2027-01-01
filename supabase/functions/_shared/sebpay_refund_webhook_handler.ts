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

const MAX_WEBHOOK_BODY_BYTES = 256 * 1024;

async function readBoundedBody(request: Request): Promise<Uint8Array> {
  const declaredLength = request.headers.get("content-length");
  if (declaredLength && /^\\d+$/.test(declaredLength)
    && Number(declaredLength) > MAX_WEBHOOK_BODY_BYTES) {
    throw new RangeError("webhook_body_too_large");
  }

  if (!request.body) return new Uint8Array();
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > MAX_WEBHOOK_BODY_BYTES) {
        await reader.cancel();
        throw new RangeError("webhook_body_too_large");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }

  const body = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    body.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return body;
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

    let rawBody: Uint8Array;
    try {
      rawBody = await readBoundedBody(request);
    } catch (error) {
      if (error instanceof RangeError && error.message === "webhook_body_too_large") {
        return json(413, { error: "webhook_body_too_large" });
      }
      return json(400, { error: "webhook_body_unreadable" });
    }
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
