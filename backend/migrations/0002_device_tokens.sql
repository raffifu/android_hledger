-- The hledger app's Jago plugin: phones sign in with their own token instead of Firebase,
-- get a content-free UnifiedPush wake-up (ntfy) instead of FCM, and the journal on the
-- owner's phone becomes the record of money. D1 keeps each transaction only until the
-- phone says it's written.

-- One row per paired phone. The token itself never reaches the database, only its SHA-256.
CREATE TABLE IF NOT EXISTS device_tokens (
  token_hash     TEXT PRIMARY KEY,
  user_id        TEXT NOT NULL REFERENCES users(id),
  name           TEXT,
  push_endpoint  TEXT,                     -- the phone's UnifiedPush endpoint, e.g. on ntfy.sh
  created_at     TEXT NOT NULL,
  revoked_at     TEXT
);
CREATE INDEX IF NOT EXISTS device_tokens_user ON device_tokens (user_id);

-- One-time codes the owner makes with the admin token to pair their own phone.
CREATE TABLE IF NOT EXISTS pairing_codes (
  code        TEXT PRIMARY KEY,            -- SHA-256 of the code
  expires_at  TEXT NOT NULL,
  used_at     TEXT
);

ALTER TABLE transactions ADD COLUMN written_at TEXT;
ALTER TABLE transactions ADD COLUMN updated_at TEXT;
UPDATE transactions SET updated_at = created_at WHERE updated_at IS NULL;
CREATE INDEX IF NOT EXISTS transactions_updated ON transactions (ledger_id, updated_at);
