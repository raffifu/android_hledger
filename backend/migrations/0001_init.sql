-- Jago spending tracker schema (Cloudflare D1 / SQLite).
-- Times are ISO 8601 strings in UTC. Amounts are whole Rupiah.

CREATE TABLE IF NOT EXISTS users (
  id            TEXT PRIMARY KEY,
  firebase_uid  TEXT NOT NULL UNIQUE,
  email         TEXT,
  display_name  TEXT,
  created_at    TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS ledgers (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  created_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS ledger_members (
  ledger_id     TEXT NOT NULL REFERENCES ledgers(id),
  user_id       TEXT NOT NULL REFERENCES users(id),
  role          TEXT NOT NULL CHECK (role IN ('owner', 'editor', 'viewer')),
  notify        INTEGER NOT NULL DEFAULT 1,
  joined_at     TEXT NOT NULL,
  PRIMARY KEY (ledger_id, user_id)
);

CREATE TABLE IF NOT EXISTS invites (
  code        TEXT PRIMARY KEY,           -- stored as a SHA-256 hash, never the code itself
  ledger_id   TEXT NOT NULL REFERENCES ledgers(id),
  role        TEXT NOT NULL CHECK (role IN ('editor', 'viewer')),
  created_by  TEXT NOT NULL REFERENCES users(id),
  expires_at  TEXT NOT NULL,
  used_by     TEXT REFERENCES users(id),
  used_at     TEXT
);

CREATE TABLE IF NOT EXISTS categories (
  id               TEXT PRIMARY KEY,
  ledger_id        TEXT NOT NULL REFERENCES ledgers(id),
  name             TEXT NOT NULL,
  hledger_account  TEXT NOT NULL,
  icon             TEXT,
  sort_order       INTEGER NOT NULL DEFAULT 0,
  archived         INTEGER NOT NULL DEFAULT 0,
  UNIQUE (ledger_id, name)
);

CREATE TABLE IF NOT EXISTS raw_emails (
  gmail_id        TEXT PRIMARY KEY,
  message_id      TEXT NOT NULL,
  ledger_id       TEXT NOT NULL REFERENCES ledgers(id),
  outcome         TEXT NOT NULL,           -- transaction / skipped / needs_review / rejected
  reason          TEXT,
  parser_version  TEXT NOT NULL,
  r2_key          TEXT,
  received_at     TEXT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS raw_emails_message_id ON raw_emails (ledger_id, message_id);

CREATE TABLE IF NOT EXISTS transactions (
  id                 TEXT PRIMARY KEY,
  ledger_id          TEXT NOT NULL REFERENCES ledgers(id),
  source_message_id  TEXT NOT NULL,
  method             TEXT NOT NULL,
  direction          TEXT NOT NULL CHECK (direction IN ('out', 'in')),
  amount_idr         INTEGER NOT NULL CHECK (amount_idr >= 0),
  occurred_at        TEXT NOT NULL,
  status             TEXT NOT NULL DEFAULT 'parsed',
  is_internal        INTEGER NOT NULL DEFAULT 0,
  counterparty       TEXT,
  counterparty_bank  TEXT,
  account_last4      TEXT,
  pocket             TEXT,
  partner            TEXT,
  fixed_account      TEXT,
  category_id        TEXT REFERENCES categories(id),
  categorized_by     TEXT,
  categorized_at     TEXT,
  note               TEXT,
  version            INTEGER NOT NULL DEFAULT 1,
  created_at         TEXT NOT NULL,
  UNIQUE (ledger_id, source_message_id)
);
CREATE INDEX IF NOT EXISTS transactions_ledger_time ON transactions (ledger_id, occurred_at);
CREATE INDEX IF NOT EXISTS transactions_inbox ON transactions (ledger_id, category_id, status);

CREATE TABLE IF NOT EXISTS category_rules (
  ledger_id     TEXT NOT NULL REFERENCES ledgers(id),
  merchant_key  TEXT NOT NULL,
  category_id   TEXT NOT NULL REFERENCES categories(id),
  created_by    TEXT NOT NULL,
  updated_at    TEXT NOT NULL,
  PRIMARY KEY (ledger_id, merchant_key)
);

CREATE TABLE IF NOT EXISTS devices (
  fcm_token   TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id),
  platform    TEXT NOT NULL DEFAULT 'android',
  updated_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS audit_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  ledger_id   TEXT NOT NULL,
  actor       TEXT NOT NULL,               -- user id, 'system' or 'rule'
  action      TEXT NOT NULL,
  entity_id   TEXT,
  detail      TEXT,                        -- small JSON object
  at          TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS gmail_connection (
  ledger_id         TEXT PRIMARY KEY REFERENCES ledgers(id),
  email             TEXT NOT NULL,
  label_id          TEXT NOT NULL,
  history_id        TEXT,
  watch_expires_at  TEXT,
  last_sync_at      TEXT,
  last_error        TEXT
);
