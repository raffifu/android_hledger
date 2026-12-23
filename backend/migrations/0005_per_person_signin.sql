-- Per-person sign-in: each person signs in with their own Google account in the browser and
-- gets a ledger of their own, fed only by their own Gmail. Pairing codes and invites go away,
-- and every phone paired the old way has to sign in once.

-- One row per sign-in that the app started. Used once, within 10 minutes.
CREATE TABLE IF NOT EXISTS auth_requests (
  state_hash       TEXT PRIMARY KEY,           -- SHA-256 of the state sent to Google
  app_state        TEXT NOT NULL,              -- the app's own state, sent back with the code
  app_challenge    TEXT NOT NULL,              -- the app's PKCE challenge (S256)
  google_verifier  TEXT NOT NULL,              -- the Worker's own PKCE verifier for Google
  expires_at       TEXT NOT NULL,
  used_at          TEXT
);

-- One-time codes the Worker hands the app after Google sign-in. Used once, within 2 minutes,
-- and only with the PKCE verifier that matches the challenge.
CREATE TABLE IF NOT EXISTS app_codes (
  code_hash      TEXT PRIMARY KEY,             -- SHA-256 of the code
  user_id        TEXT NOT NULL REFERENCES users(id),
  app_challenge  TEXT NOT NULL,
  expires_at     TEXT NOT NULL,
  used_at        TEXT
);

-- Gmail message ids are unique only within one mailbox, so a mail is known by (ledger, id).
CREATE TABLE raw_emails_new (
  gmail_id        TEXT NOT NULL,
  message_id      TEXT NOT NULL,
  ledger_id       TEXT NOT NULL REFERENCES ledgers(id),
  outcome         TEXT NOT NULL,
  reason          TEXT,
  parser_version  TEXT NOT NULL,
  r2_key          TEXT,
  received_at     TEXT NOT NULL,
  PRIMARY KEY (ledger_id, gmail_id)
);
INSERT INTO raw_emails_new (gmail_id, message_id, ledger_id, outcome, reason, parser_version, r2_key, received_at)
  SELECT gmail_id, message_id, ledger_id, outcome, reason, parser_version, r2_key, received_at FROM raw_emails;
DROP TABLE raw_emails;
ALTER TABLE raw_emails_new RENAME TO raw_emails;
CREATE UNIQUE INDEX IF NOT EXISTS raw_emails_message_id ON raw_emails (ledger_id, message_id);

-- A mailbox feeds one ledger only: the ledger of the person who signed in with it.
CREATE UNIQUE INDEX IF NOT EXISTS gmail_accounts_email ON gmail_accounts (email);

-- Every phone paired with a code stops working; each person signs in once with Google.
UPDATE device_tokens SET revoked_at = strftime('%Y-%m-%dT%H:%M:%SZ', 'now'), push_endpoint = NULL
  WHERE revoked_at IS NULL;

DROP TABLE IF EXISTS pairing_codes;
DROP TABLE IF EXISTS invites;
