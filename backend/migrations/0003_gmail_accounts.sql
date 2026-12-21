-- Several Gmail accounts can feed one ledger, for example a family member's own Jago mails.
-- Each has its own Google sign-in (kept in KV under its address), label, watch and history id.
CREATE TABLE IF NOT EXISTS gmail_accounts (
  ledger_id         TEXT NOT NULL REFERENCES ledgers(id),
  email             TEXT NOT NULL,             -- lower case
  label_id          TEXT NOT NULL,
  history_id        TEXT,
  watch_expires_at  TEXT,
  last_sync_at      TEXT,
  last_error        TEXT,
  connected_at      TEXT,
  PRIMARY KEY (ledger_id, email)
);

INSERT OR IGNORE INTO gmail_accounts (ledger_id, email, label_id, history_id, watch_expires_at, last_sync_at, last_error)
  SELECT ledger_id, lower(email), label_id, history_id, watch_expires_at, last_sync_at, last_error FROM gmail_connection;

DROP TABLE IF EXISTS gmail_connection;
