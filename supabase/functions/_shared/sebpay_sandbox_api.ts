import type { VerifiedRefundEvent } from "./sebpay_refund_webhook.ts";

const SANDBOX_API_BASE = "https://api.sandbox.sebpay.africa/api/v1";

export interface SebPayPaymentSnapshot {
  kind: "collection" | "checkout";
  transactionId: string;
  externalReference: string | null;
  paymentStatus: "pending" | "approved" | "rejected";
  amount: number;
  currency: string;
  refund: {
    status: "partial" | "full";
    amount: number;
    currency: string;
  } | null;
}

type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

function isRecord(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === "object" && !Array.isArray(value);
}

/**
 * Read-only sandbox reconciliation lookup. The origin is pinned and keys must
 * be test keys, preventing accidental calls to SebPay live from this adapter.
 */
export async function readSebPaySandboxPayment(
  kind: "collection" | "checkout",
  idOrReference: string,
  publicKey: string,
  secretKey: string,
  fetcher: FetchLike = fetch,
): Promise<SebPayPaymentSnapshot> {
  if (!idOrReference || idOrReference.length > 255) throw new Error("invalid_payment_reference");
  if (!publicKey.startsWith("pk_test_") || !secretKey.startsWith("sk_test_")) {
    throw new Error("sandbox_test_keys_required");
  }

  const resource = kind === "collection" ? "collections" : "checkout/sessions";
  const url = `${SANDBOX_API_BASE}/${resource}/${encodeURIComponent(idOrReference)}`;
  const response = await fetcher(url, {
    method: "GET",
    headers: {
      "Accept": "application/json",
      "X-Public-Key": publicKey,
      "X-Secret-Key": secretKey,
    },
    signal: AbortSignal.timeout(8_000),
  });

  let envelope: unknown;
  try {
    envelope = await response.json();
  } catch {
    throw new Error("sebpay_invalid_api_json");
  }
  if (!response.ok || !isRecord(envelope) || envelope.success !== true || !isRecord(envelope.data)) {
    throw new Error("sebpay_reconciliation_read_failed");
  }

  const data = envelope.data;
  const transactionId = kind === "collection" ? data.transaction_id : data.transaction_id;
  const paymentStatus = kind === "collection" ? data.status : data.transaction_status;
  const externalReference = data.external_reference;
  const amount = data.amount;
  const currency = data.currency;
  const refund = data.refund;

  if (typeof transactionId !== "string" || transactionId.length === 0
    || (paymentStatus !== "pending" && paymentStatus !== "approved" && paymentStatus !== "rejected")
    || !(externalReference === null || typeof externalReference === "string")
    || typeof amount !== "number" || !Number.isFinite(amount) || amount <= 0
    || typeof currency !== "string" || currency.length === 0) {
    throw new Error("sebpay_invalid_payment_snapshot");
  }

  let normalizedRefund: SebPayPaymentSnapshot["refund"] = null;
  if (refund !== null) {
    if (!isRecord(refund)
      || (refund.status !== "partial" && refund.status !== "full")
      || typeof refund.amount !== "number" || !Number.isFinite(refund.amount) || refund.amount <= 0
      || typeof refund.currency !== "string" || refund.currency.length === 0) {
      throw new Error("sebpay_invalid_refund_snapshot");
    }
    normalizedRefund = {
      status: refund.status,
      amount: refund.amount,
      currency: refund.currency,
    };
  }

  return {
    kind,
    transactionId,
    externalReference,
    paymentStatus,
    amount,
    currency,
    refund: normalizedRefund,
  };
}

/**
 * Confirms the signed refund event refers to the same original approved
 * payment and that the provider's current aggregate refund view agrees.
 * This does NOT bind the individual refund ID to NOVA PING's local refund row;
 * that account-scoped database correlation remains a separate mandatory gate.
 */
export function assertSebPayRefundMatchesOriginalPayment(
  snapshot: SebPayPaymentSnapshot,
  event: VerifiedRefundEvent,
): void {
  if (snapshot.paymentStatus !== "approved"
    || snapshot.transactionId !== event.originalTransactionId
    || snapshot.externalReference !== event.externalReference
    || snapshot.externalReference !== event.originalExternalReference) {
    throw new Error("sebpay_original_payment_mismatch");
  }

  const aggregate = event.aggregateRefundStatus === null
    ? null
    : {
      status: event.aggregateRefundStatus,
      amount: event.aggregateRefundAmount,
      currency: event.aggregateRefundCurrency,
    };

  if (!aggregate || !snapshot.refund
    || snapshot.refund.status !== aggregate.status
    || snapshot.refund.amount !== aggregate.amount
    || snapshot.refund.currency !== aggregate.currency) {
    throw new Error("sebpay_refund_aggregate_mismatch");
  }
}
