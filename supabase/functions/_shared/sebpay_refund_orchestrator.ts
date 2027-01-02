import type { VerifiedRefundEvent } from "./sebpay_refund_webhook.ts";
import {
  assertSebPayRefundMatchesOriginalPayment,
  readSebPaySandboxPayment,
  type SebPayPaymentSnapshot,
} from "./sebpay_sandbox_api.ts";

type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

interface RefundRow {
  id: string;
  transaction_id: string;
  provider_account_id: string;
  provider_refund_id: string;
  amount_minor: number | string;
  currency: string;
  status: string;
}
interface TransactionRow {
  id: string;
  order_id: string;
  provider_account_id: string;
  provider_transaction_id: string;
  amount_minor: number | string;
  currency: string;
  status: string;
}
interface OrderRow {
  id: string;
  provider_account_id: string;
  provider_code: string;
  provider_reference: string;
  provider_payment_kind: "collection" | "checkout" | null;
  provider_checkout_session_id: string | null;
  amount_minor: number | string;
  currency: string;
  status: string;
}
interface RefundContext {
  status: "matched" | "unmatched";
  account: { id: string; provider_code: string; environment: string; active: boolean };
  refund: RefundRow;
  transaction: TransactionRow;
  order: OrderRow;
}

export interface SebPayOrchestrationConfig {
  supabaseUrl: string;
  serviceRoleKey: string;
  providerAccountId: string;
  publicKey: string;
  secretKey: string;
}
export interface SebPayOrchestrationResult {
  status: "processed" | "duplicate" | "ignored" | "conflict" | "quarantined" | "unmatched";
  details: Record<string, unknown>;
}
export interface OrchestrationDependencies {
  fetcher?: FetchLike;
  paymentReader?: (
    kind: "collection" | "checkout",
    reference: string,
    publicKey: string,
    secretKey: string,
    fetcher?: FetchLike,
  ) => Promise<SebPayPaymentSnapshot>;
}

function record(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === "object" && !Array.isArray(value);
}
function minor(value: number | string, label: string): number {
  const parsed = typeof value === "number" ? value : Number(value);
  if (!Number.isSafeInteger(parsed) || parsed <= 0) throw new Error(`invalid_local_${label}`);
  return parsed;
}
function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const buffer = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(buffer).set(bytes);
  return buffer;
}

async function digestHex(body: Uint8Array): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", toArrayBuffer(body)));
  return Array.from(digest, (byte) => byte.toString(16).padStart(2, "0")).join("");
}

export async function reconcileSebPayRefundEvent(
  event: VerifiedRefundEvent,
  rawBody: Uint8Array,
  config: SebPayOrchestrationConfig,
  dependencies: OrchestrationDependencies = {},
): Promise<SebPayOrchestrationResult> {
  if (!config.supabaseUrl || !config.serviceRoleKey || !config.providerAccountId
    || !config.publicKey.startsWith("pk_test_") || !config.secretKey.startsWith("sk_test_")) {
    throw new Error("sebpay_sandbox_server_configuration_missing");
  }
  const base = config.supabaseUrl.replace(/\/$/, "");
  const fetcher = dependencies.fetcher ?? fetch;
  const headers = {
    apikey: config.serviceRoleKey,
    Authorization: `Bearer ${config.serviceRoleKey}`,
    Accept: "application/json",
    "Content-Type": "application/json",
  };

  const contextResponse = await fetcher(
    `${base}/rest/v1/rpc/get_sebpay_refund_context_v1`,
    {
      method: "POST",
      headers,
      body: JSON.stringify({
        p_provider_account_id: config.providerAccountId,
        p_provider_refund_id: event.providerRefundId,
      }),
    },
  );
  if (!contextResponse.ok) throw new Error("sebpay_local_context_lookup_failed");
  const contextValue: unknown = await contextResponse.json();
  if (!record(contextValue) || contextValue.status === "unmatched") {
    return { status: "unmatched", details: { status: "unmatched" } };
  }
  const context = contextValue as unknown as RefundContext;
  if (context.status !== "matched" || !record(context.account)
    || !record(context.refund) || !record(context.transaction) || !record(context.order)) {
    throw new Error("sebpay_local_context_invalid");
  }

  const { account, refund, transaction, order } = context;
  if (account.id !== config.providerAccountId || account.provider_code !== "sebpay"
    || account.environment !== "test" || account.active !== true
    || refund.provider_account_id !== config.providerAccountId
    || refund.provider_refund_id !== event.providerRefundId
    || minor(refund.amount_minor, "refund_amount") !== event.refundAmount
    || refund.currency !== event.refundCurrency
    || !refund.id || !transaction.id || transaction.id !== refund.transaction_id
    || transaction.provider_account_id !== config.providerAccountId
    || !transaction.provider_transaction_id
    || order.id !== transaction.order_id
    || order.provider_account_id !== config.providerAccountId
    || order.provider_code !== "sebpay"
    || !order.provider_reference
    || !["succeeded", "refunded"].includes(transaction.status)
    || !["paid", "refunded"].includes(order.status)
    || order.currency !== "XAF" || transaction.currency !== "XAF" || refund.currency !== "XAF"
    || minor(order.amount_minor, "order_amount") !== minor(transaction.amount_minor, "transaction_amount")
    || minor(refund.amount_minor, "refund_amount") > minor(transaction.amount_minor, "transaction_amount")) {
    throw new Error("sebpay_local_refund_payment_order_mismatch");
  }

  if (order.provider_payment_kind !== "collection" && order.provider_payment_kind !== "checkout") {
    throw new Error("sebpay_payment_lookup_identity_missing");
  }
  if (order.provider_payment_kind === "checkout" && !order.provider_checkout_session_id) {
    throw new Error("sebpay_checkout_session_identity_missing");
  }
  if (order.provider_payment_kind === "collection" && order.provider_checkout_session_id !== null) {
    throw new Error("sebpay_collection_has_checkout_session");
  }
  if (event.checkoutSessionId !== null
    && (order.provider_payment_kind !== "checkout"
      || event.checkoutSessionId !== order.provider_checkout_session_id)) {
    throw new Error("sebpay_event_checkout_session_mismatch");
  }

  const lookupReference = order.provider_payment_kind === "checkout"
    ? order.provider_checkout_session_id!
    : transaction.provider_transaction_id;
  const paymentReader = dependencies.paymentReader ?? readSebPaySandboxPayment;
  const snapshot = await paymentReader(
    order.provider_payment_kind,
    lookupReference,
    config.publicKey,
    config.secretKey,
    fetcher,
  );
  assertSebPayRefundMatchesOriginalPayment(snapshot, event);
  if (snapshot.externalReference !== order.provider_reference
    || snapshot.amount !== minor(order.amount_minor, "order_amount")
    || snapshot.currency !== order.currency) {
    throw new Error("sebpay_provider_snapshot_differs_from_local_order");
  }

  const rpcPayload = {
    p_provider_account_id: config.providerAccountId,
    p_provider_event_id: event.eventId,
    p_payload_digest: await digestHex(rawBody),
    p_provider_refund_id: event.providerRefundId,
    p_outcome: event.outcome,
    p_original_provider_transaction_id: event.originalTransactionId,
    p_original_external_reference: event.originalExternalReference,
    p_provider_payment_amount: snapshot.amount,
    p_provider_payment_currency: snapshot.currency,
    p_provider_aggregate_refund_amount: snapshot.refund?.amount ?? null,
    p_provider_aggregate_refund_currency: snapshot.refund?.currency ?? null,
    p_provider_aggregate_refund_status: snapshot.refund?.status ?? null,
  };
  const rpcResponse = await fetcher(
    `${base}/rest/v1/rpc/process_verified_sebpay_refund_event_v3`,
    {
      method: "POST",
      headers,
      body: JSON.stringify(rpcPayload),
    },
  );
  if (!rpcResponse.ok) throw new Error("sebpay_verified_refund_rpc_failed");
  const result: unknown = await rpcResponse.json();
  if (!record(result) || !["processed", "duplicate", "ignored", "conflict", "quarantined", "unmatched"].includes(String(result.status))) {
    throw new Error("sebpay_verified_refund_rpc_invalid_result");
  }
  return { status: result.status as SebPayOrchestrationResult["status"], details: result };
}
