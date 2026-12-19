const JSON_HEADERS = {
  "content-type": "application/json; charset=utf-8",
  "cache-control": "no-store",
};

function json(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: JSON_HEADERS });
}

function error(code, status, message) {
  return json({ error: { code, message } }, status);
}

/**
 * SECURITY GATE — intentionally closed.
 *
 * Replace this adapter only after selecting and implementing a real identity
 * provider. It must validate signature, issuer, audience, expiry and revocation,
 * then return a stable provider subject as userId.
 *
 * Never trust a user ID supplied by the request body or headers.
 * Never put a Cloudflare API token, service token or shared secret in the APK.
 */
async function getAuthenticatedUser(_request, _env) {
  return null;
}

function isUuid(value) {
  return typeof value === "string" &&
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(value);
}

function validSession(value) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  if (value.schemaVersion !== 1 || !isUuid(value.sessionId)) return false;
  if (typeof value.capturedAt !== "string" || !Number.isFinite(Date.parse(value.capturedAt))) return false;
  if (!value.game || typeof value.game.id !== "string" ||
      typeof value.game.displayName !== "string" ||
      value.game.serverEvidence !== "NOT_VERIFIED") return false;
  if (!value.network || !["WIFI", "CELLULAR", "VPN", "ETHERNET", "OTHER", "NONE", "UNKNOWN"].includes(value.network.transport)) return false;
  if (!value.measurement ||
      value.measurement.method !== "HTTPS_CONTROL_ENDPOINT" ||
      value.measurement.interpretation !== "CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING") return false;
  if (!Array.isArray(value.targets) || value.targets.length < 1 || value.targets.length > 8) return false;

  return value.targets.every((target) => {
    if (!target || typeof target.id !== "string" || target.id.length > 80) return false;
    const numeric = ["medianMs", "p95ObservedMs", "meanAbsoluteVariationMs", "failedRequests", "attemptedRequests"];
    if (!numeric.every((key) => Number.isFinite(target[key]) && target[key] >= 0)) return false;
    if (target.failedRequests > target.attemptedRequests) return false;
    if (!Array.isArray(target.cycleMediansMs) || target.cycleMediansMs.length > 20 ||
        !target.cycleMediansMs.every((n) => Number.isFinite(n) && n >= 0)) return false;
    return target.failureCategories && typeof target.failureCategories === "object" &&
      !Array.isArray(target.failureCategories);
  });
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
    return [decoded.slice(0, split), decoded.slice(split + 1)];
  } catch {
    return null;
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "GET" && path === "/health") {
      return json({ service: "nova-ping-api", status: "ok", apiVersion: 1 });
    }

    if (path !== "/v1/sessions" && !/^\/v1\/sessions\/[0-9a-f-]{36}$/i.test(path)) {
      return error("NOT_FOUND", 404, "Route introuvable.");
    }

    if (!env.DB) return error("DATABASE_NOT_CONFIGURED", 503, "Base de données non configurée.");

    const identity = await getAuthenticatedUser(request, env);
    if (!identity?.userId) {
      return error("AUTH_NOT_CONFIGURED", 503, "Authentification non configurée : accès privé désactivé.");
    }

    if (path === "/v1/sessions" && request.method === "POST") {
      const declaredLength = Number(request.headers.get("content-length") || 0);
      if (declaredLength > 32768) return error("PAYLOAD_TOO_LARGE", 413, "Corps limité à 32 Ko.");

      const raw = await request.text();
      if (new TextEncoder().encode(raw).byteLength > 32768) {
        return error("PAYLOAD_TOO_LARGE", 413, "Corps limité à 32 Ko.");
      }

      let session;
      try { session = JSON.parse(raw); } catch { return error("INVALID_JSON", 400, "JSON invalide."); }
      if (!validSession(session)) return error("INVALID_SESSION", 422, "Format de session invalide.");

      const idempotencyKey = request.headers.get("idempotency-key");
      if (idempotencyKey !== session.sessionId) {
        return error("IDEMPOTENCY_KEY_MISMATCH", 400, "La clé idempotente doit correspondre au sessionId.");
      }

      const payload = JSON.stringify(session);
      const contentHash = await sha256Hex(payload);
      const existing = await env.DB.prepare(
        "SELECT content_hash FROM sessions WHERE owner_id = ? AND session_id = ?"
      ).bind(identity.userId, session.sessionId).first();

      if (existing) {
        if (existing.content_hash !== contentHash) {
          return error("IDEMPOTENCY_CONFLICT", 409, "Cette session existe avec un contenu différent.");
        }
        return json({ sessionId: session.sessionId, status: "already_synced" }, 200);
      }

      await env.DB.prepare(
        "INSERT INTO sessions (owner_id, session_id, captured_at, created_at, content_hash, payload_json) VALUES (?, ?, ?, ?, ?, ?)"
      ).bind(identity.userId, session.sessionId, new Date(session.capturedAt).toISOString(),
        new Date().toISOString(), contentHash, payload).run();

      return json({ sessionId: session.sessionId, status: "synced" }, 201);
    }

    if (path === "/v1/sessions" && request.method === "GET") {
      const limit = Math.min(10, Math.max(1, Number.parseInt(url.searchParams.get("limit") || "10", 10) || 10));
      const cursorValue = url.searchParams.get("cursor");
      let query = "SELECT session_id, captured_at, created_at, payload_json FROM sessions WHERE owner_id = ?";
      const bindings = [identity.userId];

      if (cursorValue) {
        const cursor = decodeCursor(cursorValue);
        if (!cursor) return error("INVALID_CURSOR", 400, "Curseur invalide.");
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
      });
    }

    const match = path.match(/^\/v1\/sessions\/([0-9a-f-]{36})$/i);
    if (match && request.method === "DELETE") {
      const result = await env.DB.prepare(
        "DELETE FROM sessions WHERE owner_id = ? AND session_id = ?"
      ).bind(identity.userId, match[1]).run();

      if (!result.meta?.changes) return error("NOT_FOUND", 404, "Session introuvable.");
      return json({ sessionId: match[1], status: "deleted" });
    }

    return error("METHOD_NOT_ALLOWED", 405, "Méthode non autorisée.");
  },
};
