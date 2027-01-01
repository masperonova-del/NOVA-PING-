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
interface ProviderAccountRow {
  id: string;
  provider_code: string;
  environment: string;
  active: boolean;
}

export interface SebPayOrchestrationConfig {
  supabaseUrl: string;
  serviceRoleKey: string;
  providerAccountId: string;
  publicKey: string;
  secretKey: string;
}
export interface SebPayOrchestrationResult {
  status: "processed" | "duplicate" | "ignored" | "conflict" | "unmatched";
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
function oneRow<T>(value: unknown, label: string): T {
  if (!Array.isArray(value) || value.length !== 1 || !record(value[0])) {
    throw new Error(`billing_${label}_not_unique_or_missing`);
  }
  return value[0] as T;
}
function minor(value: number | string, label: string): number {
  const parsed = typeof value === "number" ? value : Number(value);
  if (!Number.isSafeInteger(parsed) || parsed <= 0) throw new Error(`invalid_local_${label}`);
  return parsed;
}
function equalText(left: unknown, right: unknown): boolean {
  return typeof left === "string" && left.length > 0 && left === right;
}

async function digestHex(body: Uint8Array): Promise<string> {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", body));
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
    "Accept-Profile": "billing",
    "Content-Profile": "billing",
  };

  async function select<T>(table: string, query: Record<string, string>): Promise<T> {
    const url = new URL(`${base}/rest/v1/${table}`);
    for (const [key, value] of Object.entries(query)) url.searchParams.set(key, value);
    const response = await fetcher(url, { method: "GET", headers });
    if (!response.ok) throw new Error(`billing_${table}_lookup_failed`);
    return await response.json() as T;
  }

  const accounts = await select<unknown>("provider_accounts", {
    select: "id,provider_code,environment,active",
    id: `eq.${config.providerAccountId}`,
  });
  const account = oneRow<ProviderAccountRow>(accounts, "provider_account");
  if (account.id !== config.providerAccountId || account.provider_code !== "sebpay"
    || account.environment !== "test" || account.active !== true) {
    throw new Error("sebpay_test_provider_account_not_active");
  }

  const refunds = await select<unknown>("refunds", {
    select: "id,transaction_id,provider_account_id,provider_refund_id,amount_minor,currency,status",
    provider_account_id: `eq.${config.providerAccountId}`,
    provider_refund_id: `eq.${event.providerRefundId}`,
    limit: "2",
  });
  const refund = oneRow<RefundRow>(refunds, "refund");
  if (refund.provider_account_id !== config.providerAccountId
    || refund.provider_refund_id !== event.providerRefundId
    || !refund.id || !refund.transaction_id) {
    throw new Error("sebpay_local_refund_identity_mismatch");
  }

  const transactions = await select<unknown>("transactions", {
    select: "id,order_id,provider_account_id,provider_transaction_id,amount_minor,currency,status",
    id: `eq.${refund.transaction_id}`,
    provider_account_id: `eq.${config.providerAccountId}`,
    limit: "2",
  });
  const transaction = oneRow<TransactionRow>(transactions, "transaction");
  if (transaction.id !== refund.transaction_id || transaction.provider_account_id !== config.providerAccountId
    || !transaction.provider_transaction_id || !transaction.order_id
    || !["succeeded", "refunded"].includes(transaction.status)) {
    throw new Error("sebpay_local_payment_not_successful_or_bound");
  }

  const orders = await select<unknown>("orders", {
    select: "id,provider_account_id,provider_code,provider_reference,provider_payment_kind,provider_checkout_session_id,amount_minor,currency,status",
    id: `eq.${transaction.order_id}`,
    provider_account_id: `eq.${config.providerAccountId}`,
    limit: "2",
  });
  const order = oneRow<OrderRow>(orders, "order");
  if (order.id !== transaction.order_id || order.provider_account_id !== config.providerAccountId
    || order.provider_code !== "sebpay" || !order.provider_reference
    || order.currency !== "XAF" || transaction.currency !== "XAF" || refund.currency !== "XAF"
    || !["paid", "refunded"].includes(order.status)
    || minor(order.amount_minor, "order_amount") !== minor(transaction.amount_minor, "transaction_amount")
    || minor(refund.amount_minor, "refund_amount") > minor(transaction.amount_minor, "transaction_amount")) {
    throw new Error("sebpay_local_order_payment_mismatch");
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
  if (!equalText(snapshot.externalReference, order.provider_reference)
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
    `${base}/rest/v1/rpc/process_verified_sebpay_refund_event_v2`,
    {
      method: "POST",
      headers,
      body: JSON.stringify(rpcPayload),
    },
  );
  if (!rpcResponse.ok) throw new Error("sebpay_verified_refund_rpc_failed");
  const result: unknown = await rpcResponse.json();
  if (!record(result) || !["processed", "duplicate", "ignored", "conflict", "unmatched"].includes(String(result.status))) {
    throw new Error("sebpay_verified_refund_rpc_invalid_result");
  }
  return { status: result.status as SebPayOrchestrationResult["status"], details: result };
}
