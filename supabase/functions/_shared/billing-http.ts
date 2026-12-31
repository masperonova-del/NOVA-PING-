export const JSON_HEADERS = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
};

export function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: JSON_HEADERS });
}

export function methodNotAllowed(req: Request): Response | null {
  return req.method === "GET"
    ? null
    : jsonResponse({ error: "method_not_allowed" }, 405);
}

export type ParsedLimit =
  | { ok: true; value: number }
  | { ok: false };

export function parseHistoryLimit(raw: string | null): ParsedLimit {
  if (raw === null) return { ok: true, value: 20 };
  if (!/^-?\d+$/.test(raw)) return { ok: false };

  const parsed = Number(raw);
  if (!Number.isSafeInteger(parsed)) return { ok: false };

  return { ok: true, value: Math.min(Math.max(parsed, 1), 50) };
}

export function rpcResponse<T>(
  result: { data: T | null; error: { code?: string } | null },
  failureCode: string,
  shape: (data: T | null) => unknown,
): Response {
  if (result.error) {
    console.error("billing: read RPC failed", result.error.code);
    return jsonResponse({ error: failureCode }, 503);
  }
  return jsonResponse(shape(result.data));
}
