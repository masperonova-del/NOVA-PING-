-- NOVA PING WEB API — initial schema
-- Apply only after identity integration and a reviewed Cloudflare D1 setup.

CREATE TABLE IF NOT EXISTS sessions (
  owner_id TEXT NOT NULL,
  session_id TEXT NOT NULL,
  captured_at TEXT NOT NULL,
  created_at TEXT NOT NULL,
  content_hash TEXT NOT NULL,
  payload_json TEXT NOT NULL CHECK (length(payload_json) <= 32768),
  PRIMARY KEY (owner_id, session_id)
);

CREATE INDEX IF NOT EXISTS idx_sessions_owner_created
  ON sessions (owner_id, created_at DESC, session_id DESC);

CREATE TABLE IF NOT EXISTS api_rate_limits (
  owner_id TEXT PRIMARY KEY NOT NULL,
  window_start INTEGER NOT NULL,
  request_count INTEGER NOT NULL CHECK (request_count >= 0)
);
