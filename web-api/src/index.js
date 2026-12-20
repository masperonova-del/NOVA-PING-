const JSON_HEADERS = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
  "x-content-type-options": "nosniff",
  "referrer-policy": "no-referrer",
};

const jwksCache = new Map();
const ALLOWED_TRANSPORTS = new Set(["WIFI", "CELLULAR", "VPN", "ETHERNET", "OTHER", "NONE", "UNKNOWN"]);
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...JSON_HEADERS, ...extraHeaders },
  });
}

function error(code, status, message, extraHeaders = {}) {
  return json({ error: { code, message } }, status, extraHeaders);
}

function corsHeaders(request, env) {
  const origin = request.headers.get("Origin");
  const allowed = (env.ALLOWED_ORIGINS || "")
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean);

  if (!origin || !allowed.includes(origin)) return {};
  return {
    "access-control-allow-origin": origin,
    "access-control-allow-methods": "GET, POST, DELETE, OPTIONS",
    "access-control-allow-headers": "Authorization, Content-Type, Idempotency-Key",
    "access-control-max-age": "600",
    "vary": "Origin",
  };
}

function isUuid(value) {
  return typeof value === "string" && UUID_RE.test(value);
}

function boundedString(value, max) {
  return typeof value === "string" && value.length > 0 && value.length <= max;
}

function validSession(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  if (value.schemaVersion !== 1 || !isUuid(value.sessionId)) return false;
  if (typeof value.capturedAt !== "string" || !Number.isFinite(Date.parse(value.capturedAt))) return false;

  if (!value.game || !boundedString(value.game.id, 80) ||
      !boundedString(value.game.displayName, 120) ||
      value.game.serverEvidence !== "NOT_VERIFIED") return false;

  if (!value.network || !ALLOWED_TRANSPORTS.has(value.network.transport)) return false;
  if (!value.measurement ||
      value.measurement.method !== "HTTPS_CONTROL_ENDPOINT" ||
      value.measurement.interpretation !== "CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING") return false;
  if (!Array.isArray(value.targets) || value.targets.length < 1 || value.targets.length > 8) return false;

  return value.targets.every((target) => {
    if (!target || !boundedString(target.id, 80)) return false;
    const numeric = ["medianMs", "p95ObservedMs", "meanAbsoluteVariationMs", "failedRequests", "attemptedRequests"];
    if (!numeric.every((key) => Number.isFinite(target[key]) && target[key] >= 0)) return false;
    if (target.failedRequests > target.attemptedRequests) return false;
    if (!Array.isArray(target.cycleMediansMs) || target.cycleMediansMs.length > 20 ||
        !target.cycleMediansMs.every((n) => Number.isFinite(n) && n >= 0)) return false;
    if (!target.failureCategories || typeof target.failureCategories !== "object" ||
        Array.isArray(target.failureCategories) ||
        Object.keys(target.failureCategories).length > 20) return false;
    return Object.entries(target.failureCategories).every(([key, count]) =>
      boundedString(key, 60) && Number.isInteger(count) && count >= 0 && count <= 1000
    );
  });
}

async function readLimitedBody(request, maxBytes) {
  if (!request.body) return { raw: "", tooLarge: false, invalidEncoding: false };
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > maxBytes) {
      await reader.cancel();
      return { raw: "", tooLarge: true, invalidEncoding: false };
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  try {
    return { raw: new TextDecoder("utf-8", { fatal: true }).decode(bytes), tooLarge: false, invalidEncoding: false };
  } catch {
    return { raw: "", tooLarge: false, invalidEncoding: true };
  }
}

async function sha256Hex(value) {
  const bytes = new TextEncoder().encode(value);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

function encodeCursor(value) {
  return btoa(value).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function decodeCursor(value) {
  if (!value || value.length > 512 || !/^[A-Za-z0-9_-]+$/.test(value)) return null;
  try {
    const normalized = value.replace(/-/g, "+").replace(/_/g, "/");
    const decoded = atob(normalized + "=".repeat((4 - normalized.length % 4) % 4));
    const split = decoded.indexOf("|");
    if (split < 1) return null;
    const createdAt = decoded.slice(0, split);
    const sessionId = decoded.slice(split + 1);
    if (!Number.isFinite(Date.parse(createdAt)) || !isUuid(sessionId)) return null;
    return [createdAt, sessionId];
  } catch {
    return null;
  }
}

const jwksCache = new Map();

function decodeBase64Url(value) {
  if (typeof value !== "string" || !/^[A-Za-z0-9_-]+$/.test(value)) throw new Error("Invalid base64url");
  const normalized = value.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(normalized + "=".repeat((4 - normalized.length % 4) % 4));
  return Uint8Array.from(binary, (character) => character.charCodeAt(0));
}

function decodeJwtPart(value) {
  return JSON.parse(new TextDecoder().decode(decodeBase64Url(value)));
}

async function loadJwks(jwksUrl, forceRefresh = false) {
  const cached = jwksCache.get(jwksUrl);
  if (!forceRefresh && cached && cached.expiresAt > Date.now()) return cached.keys;
  const response = await fetch(jwksUrl, { headers: { accept: "application/json" } });
  if (!response.ok) throw new Error("JWKS request failed");
  const document = await response.json();
  if (!document || !Array.isArray(document.keys)) throw new Error("Invalid JWKS");
  jwksCache.set(jwksUrl, { keys: document.keys, expiresAt: Date.now() + 300000 });
  return document.keys;
}

async function verifySupabaseJwt(token, issuer, jwksUrl) {
  const parts = token.split(".");
  if (parts.length !== 3) throw new Error("Malformed JWT");
  const header = decodeJwtPart(parts[0]);
  const payload = decodeJwtPart(parts[1]);
  if (!header || !payload || !["ES256", "RS256"].includes(header.alg) ||
      !boundedString(header.kid, 256) || header.crit) throw new Error("Unsupported JWT header");

  let keys = await loadJwks(jwksUrl);
  let jwk = keys.find((key) => key.kid === header.kid && (!key.use || key.use === "sig"));
  if (!jwk) {
    keys = await loadJwks(jwksUrl, true);
    jwk = keys.find((key) => key.kid === header.kid && (!key.use || key.use === "sig"));
  }
  if (!jwk) throw new Error("Signing key not found");

  let importAlgorithm;
  let verifyAlgorithm;
  if (header.alg === "RS256" && jwk.kty === "RSA") {
    importAlgorithm = { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" };
    verifyAlgorithm = { name: "RSASSA-PKCS1-v1_5" };
  } else if (header.alg === "ES256" && jwk.kty === "EC" && jwk.crv === "P-256") {
    importAlgorithm = { name: "ECDSA", namedCurve: "P-256" };
    verifyAlgorithm = { name: "ECDSA", hash: "SHA-256" };
  } else {
    throw new Error("JWT algorithm and key type mismatch");
  }

  const publicKey = await crypto.subtle.importKey("jwk", jwk, importAlgorithm, false, ["verify"]);
  const signedData = new TextEncoder().encode(parts[0] + "." + parts[1]);
  const signature = decodeBase64Url(parts[2]);
  const validSignature = await crypto.subtle.verify(verifyAlgorithm, publicKey, signature, signedData);
  if (!validSignature) throw new Error("Invalid JWT signature");

  const now = Math.floor(Date.now() / 1000);
  if (payload.iss !== issuer || !(payload.aud === "authenticated" ||
      (Array.isArray(payload.aud) && payload.aud.includes("authenticated"))) ||
      payload.role !== "authenticated" || !boundedString(payload.sub, 128) ||
      !Number.isFinite(payload.exp) || now > payload.exp + 5 ||
      (payload.nbf !== undefined && (!Number.isFinite(payload.nbf) || now + 5 < payload.nbf))) {
    throw new Error("Invalid JWT claims");
  }
  return { userId: payload.sub };
}

async function getAuthenticatedUser(request, env) {
  if (!env.SUPABASE_URL) return { configurationError: true };

  let supabaseUrl;
  try {
    supabaseUrl = new URL(env.SUPABASE_URL);
  } catch {
    return { configurationError: true };
  }

  if (supabaseUrl.protocol !== "https:" || !supabaseUrl.hostname.endsWith(".supabase.co")) {
    return { configurationError: true };
  }

  const authorization = request.headers.get("Authorization") || "";
  const match = authorization.match(/^Bearer ([A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+)$/);
  if (!match) return null;

  const issuer = new URL("/auth/v1", supabaseUrl).toString().replace(/\\/$/, "");
  const jwksUrl = new URL("/auth/v1/.well-known/jwks.json", supabaseUrl).toString();

  try {
    return await verifySupabaseJwt(match[1], issuer, jwksUrl);
  } catch {
    return null;
  }
}

function routeMethodAllowed(path, method) {
  if (path === "/v1/sessions") return ["GET", "POST"].includes(method);
  if (/^\/v1\/sessions\/[0-9a-f-]{36}$/i.test(path)) return method === "DELETE";
  return false;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    const cors = corsHeaders(request, env);

    if (request.method === "OPTIONS") {
      if (!request.headers.get("Origin") || !Object.keys(cors).length) {
        return error("CORS_ORIGIN_DENIED", 403, "Origine non autorisée.");
      }
      return new Response(null, { status: 204, headers: cors });
    }

    if (request.method === "GET" && path === "/health") {
      return json({ service: "nova-ping-api", status: "ok", apiVersion: 1 }, 200, cors);
    }

    if (!routeMethodAllowed(path, request.method)) {
      if (path !== "/v1/sessions" && !/^\/v1\/sessions\/[0-9a-f-]{36}$/i.test(path)) {
        return error("NOT_FOUND", 404, "Route introuvable.", cors);
      }
      return error("METHOD_NOT_ALLOWED", 405, "Méthode non autorisée.", cors);
    }

    if (!env.DB) return error("DATABASE_NOT_CONFIGURED", 503, "Base de données non configurée.", cors);

    const identity = await getAuthenticatedUser(request, env);
    if (identity?.configurationError) {
      return error("AUTH_CONFIGURATION_ERROR", 503, "La configuration d'identité Supabase est invalide.", cors);
    }
    if (!identity?.userId) return error("UNAUTHORIZED", 401, "Authentification requise ou jeton invalide.", cors);

    const rateWindow = Math.floor(Date.now() / 60000);
    const rate = await env.DB.prepare(
      "INSERT INTO api_rate_limits (owner_id, window_start, request_count) VALUES (?, ?, 1) ON CONFLICT(owner_id) DO UPDATE SET request_count = CASE WHEN api_rate_limits.window_start = excluded.window_start THEN api_rate_limits.request_count + 1 ELSE 1 END, window_start = excluded.window_start RETURNING request_count"
    ).bind(identity.userId, rateWindow).first();
    if (rate?.request_count > 60) {
      return error("RATE_LIMITED", 429, "Limite de 60 requêtes par minute atteinte.", cors);
    }

    if (path === "/v1/sessions" && request.method === "POST") {
      const declaredLength = Number(request.headers.get("content-length") || 0);
      if (declaredLength > 32768) return error("PAYLOAD_TOO_LARGE", 413, "Corps limité à 32 Ko.", cors);

      const body = await readLimitedBody(request, 32768);
      if (body.tooLarge) return error("PAYLOAD_TOO_LARGE", 413, "Corps limité à 32 Ko.", cors);
      if (body.invalidEncoding) return error("INVALID_ENCODING", 400, "Encodage UTF-8 invalide.", cors);

      let session;
      try { session = JSON.parse(body.raw); } catch { return error("INVALID_JSON", 400, "JSON invalide.", cors); }
      if (!validSession(session)) return error("INVALID_SESSION", 422, "Format de session invalide.", cors);

      const idempotencyKey = request.headers.get("idempotency-key");
      if (idempotencyKey !== session.sessionId) {
        return error("IDEMPOTENCY_KEY_MISMATCH", 400, "La clé idempotente doit correspondre au sessionId.", cors);
      }

      const payload = JSON.stringify(session);
      const contentHash = await sha256Hex(payload);
      const insert = await env.DB.prepare(
        "INSERT OR IGNORE INTO sessions (owner_id, session_id, captured_at, created_at, content_hash, payload_json) VALUES (?, ?, ?, ?, ?, ?)"
      ).bind(identity.userId, session.sessionId, new Date(session.capturedAt).toISOString(),
        new Date().toISOString(), contentHash, payload).run();

      if (insert.meta?.changes === 1) {
        return json({ sessionId: session.sessionId, status: "synced" }, 201, cors);
      }

      const existing = await env.DB.prepare(
        "SELECT content_hash FROM sessions WHERE owner_id = ? AND session_id = ?"
      ).bind(identity.userId, session.sessionId).first();

      if (!existing) return error("STORAGE_CONFLICT", 409, "Session non confirmée.", cors);
      if (existing.content_hash !== contentHash) {
        return error("IDEMPOTENCY_CONFLICT", 409, "Cette session existe avec un contenu différent.", cors);
      }
      return json({ sessionId: session.sessionId, status: "already_synced" }, 200, cors);
    }

    if (path === "/v1/sessions" && request.method === "GET") {
      const rawLimit = url.searchParams.get("limit") || "10";
      if (!/^\d{1,2}$/.test(rawLimit)) return error("INVALID_LIMIT", 400, "Limite invalide.", cors);
      const limit = Math.min(10, Math.max(1, Number.parseInt(rawLimit, 10)));
      const cursorValue = url.searchParams.get("cursor");
      let query = "SELECT session_id, captured_at, created_at, payload_json FROM sessions WHERE owner_id = ?";
      const bindings = [identity.userId];

      if (cursorValue) {
        const cursor = decodeCursor(cursorValue);
        if (!cursor) return error("INVALID_CURSOR", 400, "Curseur invalide.", cors);
        query += " AND (created_at < ? OR (created_at = ? AND session_id < ?))";
        bindings.push(cursor[0], cursor[0], cursor[1]);
      }

      query += " ORDER BY created_at DESC, session_id DESC LIMIT ?";
      bindings.push(limit + 1);
      const result = await env.DB.prepare(query).bind(...bindings).all();
      const rows = result.results || [];
      const hasMore = rows.length > limit;
      const page = rows.slice(0, limit);
      const last = page[page.length - 1];
      const nextCursor = hasMore && last ? encodeCursor(last.created_at + "|" + last.session_id) : null;

      return json({
        sessions: page.map((row) => JSON.parse(row.payload_json)),
        nextCursor,
      }, 200, cors);
    }

    const match = path.match(/^\/v1\/sessions\/([0-9a-f-]{36})$/i);
    if (match && request.method === "DELETE") {
      const sessionId = match[1];
      if (!isUuid(sessionId)) return error("INVALID_SESSION_ID", 400, "Identifiant invalide.", cors);
      const result = await env.DB.prepare(
        "DELETE FROM sessions WHERE owner_id = ? AND session_id = ?"
      ).bind(identity.userId, sessionId).run();

      if (!result.meta?.changes) return error("NOT_FOUND", 404, "Session introuvable.", cors);
      return json({ sessionId, status: "deleted" }, 200, cors);
    }

    return error("METHOD_NOT_ALLOWED", 405, "Méthode non autorisée.", cors);
  },
};
