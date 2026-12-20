import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPair, exportJWK, SignJWT } from "jose";
import worker from "../src/index.js";

const { publicKey, privateKey } = await generateKeyPair("ES256");
const jwk = await exportJWK(publicKey);
jwk.kid = "nova-ping-test-key";
jwk.alg = "ES256";
jwk.use = "sig";
const supabaseUrl = "https://nova-test.supabase.co";

globalThis.fetch = async (input) => {
  if (String(input).endsWith("/auth/v1/.well-known/jwks.json")) {
    return new Response(JSON.stringify({ keys: [jwk] }), {
      headers: { "content-type": "application/json" },
    });
  }
  throw new Error("Unexpected external request");
};

async function token(subject = "user-a", role = "authenticated", audience = "authenticated") {
  return new SignJWT({ role })
    .setProtectedHeader({ alg: "ES256", kid: jwk.kid, typ: "JWT" })
    .setSubject(subject)
    .setIssuer(supabaseUrl + "/auth/v1")
    .setAudience(audience)
    .setIssuedAt()
    .setExpirationTime("5m")
    .sign(privateKey);
}

function makeDb() {
  const rows = new Map();
  const rates = new Map();
  return {
    rows,
    prepare(sql) {
      let values = [];
      return {
        bind(...args) { values = args; return this; },
        async run() {
          if (sql.startsWith("INSERT OR IGNORE")) {
            const [owner, id, capturedAt, createdAt, hash, payload] = values;
            const key = owner + ":" + id;
            if (rows.has(key)) return { meta: { changes: 0 } };
            rows.set(key, { owner_id: owner, session_id: id, captured_at: capturedAt, created_at: createdAt, content_hash: hash, payload_json: payload });
            return { meta: { changes: 1 } };
          }
          if (sql.startsWith("DELETE")) {
            const key = values[0] + ":" + values[1];
            return { meta: { changes: rows.delete(key) ? 1 : 0 } };
          }
          throw new Error("Unexpected SQL run");
        },
        async first() {
          if (sql.startsWith("INSERT INTO api_rate_limits")) {
            const [owner, window] = values;
            const previous = rates.get(owner);
            const count = previous && previous.window === window ? previous.count + 1 : 1;
            rates.set(owner, { window, count });
            return { request_count: count };
          }
          const row = rows.get(values[0] + ":" + values[1]);
          return row ? { content_hash: row.content_hash } : null;
        },
        async all() {
          const owner = values[0];
          let result = [...rows.values()].filter((row) => row.owner_id === owner);
          if (values.length === 5) {
            const [, olderThan, sameTime, sessionId, limit] = values;
            result = result.filter((row) => row.created_at < olderThan ||
              (row.created_at === sameTime && row.session_id < sessionId)).slice(0, limit);
          } else {
            result = result.slice(0, values.at(-1));
          }
          result.sort((a, b) => b.created_at.localeCompare(a.created_at) || b.session_id.localeCompare(a.session_id));
          return { results: result };
        },
      };
    },
  };
}

const env = (DB) => ({
  DB,
  SUPABASE_URL: supabaseUrl,
  ALLOWED_ORIGINS: "https://nova.example",
});

const session = {
  schemaVersion: 1,
  sessionId: "00000000-0000-4000-8000-000000000001",
  capturedAt: "2026-12-19T12:00:00.000Z",
  game: { id: "codm", displayName: "Call of Duty: Mobile", serverEvidence: "NOT_VERIFIED" },
  network: { transport: "WIFI" },
  measurement: {
    method: "HTTPS_CONTROL_ENDPOINT",
    interpretation: "CONTROL_ENDPOINT_RESPONSE_TIME_NOT_GAME_PING",
  },
  targets: [{
    id: "google_connectivity",
    medianMs: 40,
    p95ObservedMs: 60,
    meanAbsoluteVariationMs: 5,
    failedRequests: 0,
    attemptedRequests: 9,
    cycleMediansMs: [39, 40, 41],
    failureCategories: {},
  }],
};

function request(path, method, accessToken, body, extraHeaders = {}) {
  return new Request("https://api.example.test" + path, {
    method,
    headers: {
      ...(accessToken ? { Authorization: "Bearer " + accessToken } : {}),
      ...(body ? { "content-type": "application/json" } : {}),
      ...extraHeaders,
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
}

test("health endpoint is public", async () => {
  const response = await worker.fetch(new Request("https://api.example.test/health"), env(makeDb()));
  assert.equal(response.status, 200);
  assert.equal((await response.json()).status, "ok");
});

test("private routes reject missing and invalid tokens", async () => {
  const db = makeDb();
  assert.equal((await worker.fetch(request("/v1/sessions", "GET"), env(db))).status, 401);
  assert.equal((await worker.fetch(request("/v1/sessions", "GET", "not.a.jwt"), env(db))).status, 401);
  assert.equal(db.rows.size, 0);
});

test("rejects incorrect JWT audience and role", async () => {
  const db = makeDb();
  const wrongAudience = await token("user-a", "authenticated", "anon");
  assert.equal((await worker.fetch(request("/v1/sessions", "GET", wrongAudience), env(db))).status, 401);
  const wrongRole = await token("user-a", "anon");
  assert.equal((await worker.fetch(request("/v1/sessions", "GET", wrongRole), env(db))).status, 401);
});

test("sync is account-scoped and idempotent", async () => {
  const db = makeDb();
  const tokenA = await token("user-a");
  const tokenB = await token("user-b");
  const headers = { "idempotency-key": session.sessionId };

  assert.equal((await worker.fetch(request("/v1/sessions", "POST", tokenA, session, headers), env(db))).status, 201);
  const repeated = await worker.fetch(request("/v1/sessions", "POST", tokenA, session, headers), env(db));
  assert.equal(repeated.status, 200);
  assert.equal((await repeated.json()).status, "already_synced");

  const listA = await worker.fetch(request("/v1/sessions", "GET", tokenA), env(db));
  assert.equal((await listA.json()).sessions.length, 1);
  const listB = await worker.fetch(request("/v1/sessions", "GET", tokenB), env(db));
  assert.equal((await listB.json()).sessions.length, 0);
});

test("same ID with changed payload returns conflict", async () => {
  const db = makeDb();
  const accessToken = await token("user-a");
  const headers = { "idempotency-key": session.sessionId };
  await worker.fetch(request("/v1/sessions", "POST", accessToken, session, headers), env(db));
  const altered = structuredClone(session);
  altered.targets[0].medianMs = 999;
  const response = await worker.fetch(request("/v1/sessions", "POST", accessToken, altered, headers), env(db));
  assert.equal(response.status, 409);
  assert.equal((await response.json()).error.code, "IDEMPOTENCY_CONFLICT");
});

test("rejects invalid measurement claims and idempotency mismatch", async () => {
  const accessToken = await token("user-a");
  const invalid = structuredClone(session);
  invalid.measurement.interpretation = "GAME_SERVER_PING";
  const badPayload = await worker.fetch(request("/v1/sessions", "POST", accessToken, invalid, {
    "idempotency-key": session.sessionId,
  }), env(makeDb()));
  assert.equal(badPayload.status, 422);

  const mismatch = await worker.fetch(request("/v1/sessions", "POST", accessToken, session, {
    "idempotency-key": "00000000-0000-4000-8000-000000000002",
  }), env(makeDb()));
  assert.equal(mismatch.status, 400);
});

test("CORS only permits explicitly configured origins", async () => {
  const denied = await worker.fetch(new Request("https://api.example.test/v1/sessions", {
    method: "OPTIONS",
    headers: { Origin: "https://attacker.example" },
  }), env(makeDb()));
  assert.equal(denied.status, 403);

  const allowed = await worker.fetch(new Request("https://api.example.test/v1/sessions", {
    method: "OPTIONS",
    headers: { Origin: "https://nova.example" },
  }), env(makeDb()));
  assert.equal(allowed.status, 204);
  assert.equal(allowed.headers.get("access-control-allow-origin"), "https://nova.example");
});

test("deletion cannot cross account boundaries", async () => {
  const db = makeDb();
  const tokenA = await token("user-a");
  const tokenB = await token("user-b");
  await worker.fetch(request("/v1/sessions", "POST", tokenA, session, {
    "idempotency-key": session.sessionId,
  }), env(db));

  const denied = await worker.fetch(request("/v1/sessions/" + session.sessionId, "DELETE", tokenB), env(db));
  assert.equal(denied.status, 404);
  const deleted = await worker.fetch(request("/v1/sessions/" + session.sessionId, "DELETE", tokenA), env(db));
  assert.equal(deleted.status, 200);
  assert.equal(db.rows.size, 0);
});

test("invalid cursor and invalid limit are rejected", async () => {
  const accessToken = await token("user-a");
  const invalidCursor = await worker.fetch(request("/v1/sessions?cursor=not_valid!", "GET", accessToken), env(makeDb()));
  assert.equal(invalidCursor.status, 400);
  const invalidLimit = await worker.fetch(request("/v1/sessions?limit=999", "GET", accessToken), env(makeDb()));
  assert.equal(invalidLimit.status, 400);
});
