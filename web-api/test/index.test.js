import test from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.js";

const dbMustNotBeTouched = {
  prepare() {
    throw new Error("D1 must not be accessed before authentication");
  },
};

test("health endpoint is public and reports API version", async () => {
  const response = await worker.fetch(
    new Request("https://api.example.test/health"),
    { DB: dbMustNotBeTouched },
  );

  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), {
    service: "nova-ping-api",
    status: "ok",
    apiVersion: 1,
  });
});

test("private session listing fails closed without configured identity", async () => {
  const response = await worker.fetch(
    new Request("https://api.example.test/v1/sessions"),
    { DB: dbMustNotBeTouched },
  );

  assert.equal(response.status, 503);
  assert.equal((await response.json()).error.code, "AUTH_NOT_CONFIGURED");
});

test("private session import fails closed without configured identity", async () => {
  const response = await worker.fetch(
    new Request("https://api.example.test/v1/sessions", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "idempotency-key": "00000000-0000-4000-8000-000000000001",
      },
      body: JSON.stringify({ schemaVersion: 1 }),
    }),
    { DB: dbMustNotBeTouched },
  );

  assert.equal(response.status, 503);
  assert.equal((await response.json()).error.code, "AUTH_NOT_CONFIGURED");
});

test("unknown routes return 404", async () => {
  const response = await worker.fetch(
    new Request("https://api.example.test/not-an-api-route"),
    {},
  );

  assert.equal(response.status, 404);
  assert.equal((await response.json()).error.code, "NOT_FOUND");
});
