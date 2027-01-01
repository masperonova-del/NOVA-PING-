export type SebPayRefundOutcome = "succeeded" | "failed";

export interface SebPayRefundEvent {
  event_id: string;
  event: "refund.approved" | "refund.rejected";
  transaction_id: string;
  status: "approved" | "rejected";
  refund: {
    original_transaction_id: string;
    original_external_reference: string;
    reason: string | null;
    payment_refund: {
      status: "partial" | "full";
      amount: number;
      currency: string;
    };
  };
  checkout_session_id?: string;
}

export interface VerifiedRefundEvent {
  eventId: string;
  providerRefundId: string;
  originalTransactionId: string;
  originalExternalReference: string;
  externalReference: string;
  outcome: SebPayRefundOutcome;
  refundAmount: number;
  refundCurrency: string;
  aggregateRefundStatus: "partial" | "full";
  aggregateRefundAmount: number;
  aggregateRefundCurrency: string;
  checkoutSessionId: string | null;
}

export interface SignatureVerification {
  valid: boolean;
  timestamp: number | null;
  reason?: "missing_header" | "malformed_header" | "invalid_timestamp" | "stale_timestamp" | "invalid_signature";
}

const encoder = new TextEncoder();
const HEX_256 = /^[0-9a-f]{64}$/i;

function constantTimeEqualHex(left: string, right: string): boolean {
  if (!HEX_256.test(left) || !HEX_256.test(right)) return false;
  let difference = 0;
  for (let index = 0; index < 64; index++) {
    difference |= left.charCodeAt(index) ^ right.charCodeAt(index);
  }
  return difference === 0;
}

function concatBytes(prefix: Uint8Array, body: Uint8Array): Uint8Array {
  const joined = new Uint8Array(prefix.length + body.length);
  joined.set(prefix, 0);
  joined.set(body, prefix.length);
  return joined;
}

function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const buffer = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(buffer).set(bytes);
  return buffer;
}

async function hmacSha256Hex(secret: string, timestamp: string, rawBody: Uint8Array): Promise<string> {
  const key = await crypto.subtle.importKey(
    "raw",
    encoder.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const message = concatBytes(encoder.encode(`${timestamp}.`), rawBody);
  const signature = new Uint8Array(await crypto.subtle.sign("HMAC", key, toArrayBuffer(message)));
  return Array.from(signature, (byte) => byte.toString(16).padStart(2, "0")).join("");
}

/**
 * Verifies SebPay's t=<unix>,v1=<hex>[,v1=<hex>] signature against the exact
 * request bytes. Pass current and (during rotation) previous secrets.
 */
export async function verifySebPayWebhookSignature(
  rawBody: Uint8Array,
  header: string | null,
  secrets: readonly string[],
  nowSeconds = Math.floor(Date.now() / 1000),
): Promise<SignatureVerification> {
  if (!header) return { valid: false, timestamp: null, reason: "missing_header" };

  const parts = header.split(",");
  const timestampMatch = parts[0]?.match(/^t=(\d{1,12})$/);
  if (!timestampMatch || parts.length < 2) {
    return { valid: false, timestamp: null, reason: "malformed_header" };
  }

  const timestamp = Number(timestampMatch[1]);
  if (!Number.isSafeInteger(timestamp) || timestamp <= 0) {
    return { valid: false, timestamp: null, reason: "invalid_timestamp" };
  }
  if (Math.abs(nowSeconds - timestamp) > 300) {
    return { valid: false, timestamp, reason: "stale_timestamp" };
  }

  const signatures: string[] = [];
  for (const part of parts.slice(1)) {
    const match = part.match(/^v1=([0-9a-f]{64})$/i);
    if (!match) return { valid: false, timestamp, reason: "malformed_header" };
    signatures.push(match[1].toLowerCase());
  }
  const usableSecrets = secrets.filter((secret) => typeof secret === "string" && secret.length > 0);
  if (usableSecrets.length === 0) return { valid: false, timestamp, reason: "invalid_signature" };

  let matched = false;
  for (const secret of usableSecrets) {
    const expected = await hmacSha256Hex(secret, timestampMatch[1], rawBody);
    for (const candidate of signatures) {
      matched = constantTimeEqualHex(expected, candidate) || matched;
    }
  }
  return matched
    ? { valid: true, timestamp }
    : { valid: false, timestamp, reason: "invalid_signature" };
}

/**
 * Strictly extracts the fields needed for later account-scoped correlation.
 * Amount/currency are retained only as reconciliation evidence; they must
 * never be sent as authoritative mutation inputs to the Billing RPC.
 */
export function parseSebPayRefundEvent(rawBody: Uint8Array): VerifiedRefundEvent {
  let value: unknown;
  try {
    value = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(rawBody));
  } catch {
    throw new Error("invalid_json");
  }
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new Error("invalid_event_shape");
  }

  const body = value as Record<string, unknown>;
  const refund = body.refund as Record<string, unknown> | null;
  const paymentRefund = refund?.payment_refund as Record<string, unknown> | null;

  if (body.event !== "refund.approved" && body.event !== "refund.rejected") {
    throw new Error("unsupported_event");
  }
  const outcome: SebPayRefundOutcome = body.event === "refund.approved" ? "succeeded" : "failed";
  const expectedStatus = outcome === "succeeded" ? "approved" : "rejected";

  const requiredString = (candidate: unknown): candidate is string =>
    typeof candidate === "string" && candidate.length > 0 && candidate.length <= 255;

  if (!requiredString(body.event_id)
    || !requiredString(body.transaction_id)
    || !requiredString(body.external_reference)
    || body.status !== expectedStatus
    || typeof body.amount !== "number"
    || !Number.isFinite(body.amount)
    || body.amount <= 0
    || !requiredString(body.currency)
    || !refund
    || !requiredString(refund.original_transaction_id)
    || !requiredString(refund.original_external_reference)
    || body.external_reference !== refund.original_external_reference
    || !paymentRefund
    || (paymentRefund.status !== "partial" && paymentRefund.status !== "full")
    || typeof paymentRefund.amount !== "number"
    || !Number.isFinite(paymentRefund.amount)
    || paymentRefund.amount <= 0
    || !requiredString(paymentRefund.currency)) {
    throw new Error("invalid_refund_event");
  }

  if (body.checkout_session_id !== undefined && !requiredString(body.checkout_session_id)) {
    throw new Error("invalid_checkout_session_id");
  }

  return {
    eventId: body.event_id,
    providerRefundId: body.transaction_id,
    originalTransactionId: refund.original_transaction_id,
    originalExternalReference: refund.original_external_reference,
    externalReference: body.external_reference,
    outcome,
    refundAmount: body.amount as number,
    refundCurrency: body.currency as string,
    aggregateRefundStatus: paymentRefund.status,
    aggregateRefundAmount: paymentRefund.amount,
    aggregateRefundCurrency: paymentRefund.currency,
    checkoutSessionId: typeof body.checkout_session_id === "string" ? body.checkout_session_id : null,
  };
}
