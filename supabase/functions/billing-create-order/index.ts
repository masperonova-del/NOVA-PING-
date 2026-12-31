import { withSupabase } from "npm:@supabase/server@1.10.0";
import { jsonResponse } from "../_shared/billing-http.ts";

const PLAN_CODE = /^[a-z][a-z0-9_]{1,47}$/;
const IDEMPOTENCY_KEY = /^[\x21-\x7e]{16,128}$/;
const USER_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const encoder = new TextEncoder();

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

async function fingerprintV1(planCode: string): Promise<string> {
  // Canonical semantic request bytes: UTF-8, fixed field order, LF separators,
  // and a final LF. This digest is not an authentication credential.
  const canonical =
    `nova-pay-order:v1\nplan_code=${planCode}\nmarket_code=GA\ncurrency=XAF\n`;
  const digest = await crypto.subtle.digest("SHA-256", encoder.encode(canonical));
  return Array.from(new Uint8Array(digest), (byte) =>
    byte.toString(16).padStart(2, "0")
  ).join("");
}

async function readBodyLimited(req: Request, maxBytes: number): Promise<string> {
  const reader = req.body?.getReader();
  if (!reader) return "";

  const chunks: Uint8Array[] = [];
  let totalBytes = 0;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    totalBytes += value.byteLength;
    if (totalBytes > maxBytes) {
      await reader.cancel();
      throw new RangeError("request_body_too_large");
    }
    chunks.push(value);
  }

  const bytes = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
}

export default {
  fetch: withSupabase({ auth: "user" }, async (req, ctx) => {
    if (req.method !== "POST") {
      return jsonResponse({ error: "method_not_allowed" }, 405);
    }

    if (req.headers.get("content-type")?.split(";")[0].trim().toLowerCase() !== "application/json") {
      return jsonResponse({ error: "content_type_must_be_json" }, 415);
    }

    const idempotencyKey = req.headers.get("idempotency-key") ?? "";
    if (!IDEMPOTENCY_KEY.test(idempotencyKey)) {
      return jsonResponse({ error: "invalid_idempotency_key" }, 400);
    }

    const contentLength = req.headers.get("content-length");
    if (contentLength !== null) {
      if (!/^\\d+$/.test(contentLength)) {
        return jsonResponse({ error: "invalid_content_length" }, 400);
      }
      if (Number(contentLength) > 4096) {
        return jsonResponse({ error: "request_body_too_large" }, 413);
      }
    }

    let rawBody: string;
    try {
      rawBody = await readBodyLimited(req, 4096);
    } catch (error) {
      if (error instanceof RangeError) {
        return jsonResponse({ error: "request_body_too_large" }, 413);
      }
      return jsonResponse({ error: "invalid_request_body" }, 400);
    }

    let payload: unknown;
    try {
      payload = JSON.parse(rawBody);
    } catch {
      return jsonResponse({ error: "invalid_json" }, 400);
    }

    // The client may select a catalogue plan only. Reject all extra fields so
    // user IDs, prices, duration, currency, market and payment state cannot
    // accidentally become trusted inputs in a later client revision.
    if (
      !isRecord(payload) ||
      Object.keys(payload).length !== 1 ||
      typeof payload.plan_code !== "string" ||
      !PLAN_CODE.test(payload.plan_code)
    ) {
      return jsonResponse({ error: "invalid_order_request" }, 400);
    }

    // withSupabase({ auth: "user" }) validates the incoming user JWT. Resolve
    // the user again through Auth and use only the returned identity.
    const { data: authData, error: authError } = await ctx.supabase.auth.getUser();
    const userId = authData.user?.id;
    if (authError || typeof userId !== "string" || !USER_ID.test(userId)) {
      return jsonResponse({ error: "authentication_required" }, 401);
    }

    const requestFingerprint = await fingerprintV1(payload.plan_code);

    // The server-only admin client crosses the billing schema privilege
    // boundary. The RPC bridge itself is SECURITY INVOKER and is executable
    // only by service_role; the inner billing routine is independently
    // restricted to service_role.
    const result = await ctx.supabaseAdmin.rpc("billing_create_order_v1", {
      p_user_id: userId,
      p_plan_code: payload.plan_code,
      p_idempotency_key: idempotencyKey,
      p_request_fingerprint_version: 1,
      p_request_fingerprint: requestFingerprint,
    });

    if (result.error) {
      const code = result.error.code ?? "unknown";
      console.error("billing-create-order: RPC failed", code);

      if (code === "22023") {
        return jsonResponse({ error: "invalid_order_request" }, 400);
      }
      if (code === "P1002") {
        return jsonResponse({ error: "plan_or_price_unavailable" }, 409);
      }
      if (code === "P1003") {
        return jsonResponse({ error: "price_configuration_ambiguous" }, 503);
      }
      if (code === "P1004") {
        return jsonResponse({ error: "idempotency_conflict" }, 409);
      }
      return jsonResponse({ error: "order_creation_unavailable" }, 503);
    }

    if (!Array.isArray(result.data) || result.data.length !== 1) {
      console.error("billing-create-order: unexpected RPC response shape");
      return jsonResponse({ error: "order_creation_unavailable" }, 503);
    }

    const order = result.data[0] as {
      order_id: string;
      order_status: string;
      market_code: string;
      currency: string;
      amount_minor: number;
      expires_at: string;
      replayed: boolean;
    };

    // No checkout session is reserved here. The caller must inspect persisted
    // status/expiry and use the separate checkout reservation contract only
    // for an order that remains eligible.
    return jsonResponse({ order }, order.replayed ? 200 : 201);
  }),
};
