# Jago spending tracker

Bank Jago sends a mail for every transaction. This Worker reads those mails, works
out what each one is, and queues it for the **Jago plugin in this Ledger Android
app** (`android/plugins/jago`),
which asks for a category in a notification and writes the entry into your beancount
journal, through rustledger's check. The journal on your phone is the record of
money; D1 only keeps each transaction until the phone says it's written.

Each person signs in on their phone with their own Google account, which also connects
their own Gmail. Each person gets a ledger of their own: their phone sees only the
transactions from their own mailbox, and only the Google accounts in `ALLOWED_EMAILS`
can sign in.

```
Gmail (Jago label) ──watch──▶ Pub/Sub ──push──▶ Cloudflare Worker (Python, FastAPI)
                                                 │  D1: one ledger per person, audit log
                                                 │  KV: tokens and caches   R2: raw mails
                                                 ▼
                              ntfy (UnifiedPush) "sync" wake-up, no details
                                                 ▼
                     Ledger app, Jago plugin ──HTTPS──▶ fetch the queue, write the journal
```

Nothing here needs Google Play services or Firebase: phones sign in through the
browser (a Custom Tab), and wake-ups go through [ntfy](https://ntfy.sh) and the ntfy app from
F-Droid. A wake-up says only `sync`; the phone then fetches the details itself over
HTTPS with its own token. Everything runs on free plans: the Cloudflare Workers free
plan, ntfy's public server, and the Gmail API and Pub/Sub inside their free quotas.

## What's here

| Folder | What it is |
|---|---|
| `backend/` | The Cloudflare Python Worker. Light DDD: `domain` (mail parser, classification, beancount rendering), `application` (services), `infrastructure` (D1, KV, R2, Google, UnifiedPush), `api` (FastAPI routes). |
| `backend/tests/` | Tests on made-up sample mails, run by GitHub Actions. No real mail, amount or name is in this repo. |
| `backend/migrations/` | The D1 database schema. |
| `backend/docs/cpu-check.md` | What I measured about the free plan's 10 ms CPU limit. |

## How it decides what's spending

| Jago mail | Goes to | Asks for a category? |
|---|---|---|
| QRIS, card or partner payment (GoPay, Shopee and so on) | `expenses:<category>` | Yes, unless a remembered rule for that shop fits |
| Sadaqah | `expenses:charity` | No |
| Transfer fee | `expenses:fees` | No |
| Top-up of your own e-wallet | `assets:ewallet:<partner>` | No |
| Transfer to your own account at another bank | `assets:other-bank:<bank>` | No |
| Cash withdrawal | `assets:cash`, or a spend (see `CASH_MODE`) | Only with `CASH_MODE = "spending"` |
| Transfer to someone else | `expenses:uncategorized` until sorted | Yes |
| Money in from other people | `income:transfers` | No |
| Moves between Jago pockets, mails that aren't transactions | skipped | No |

"Your own" account is decided by `OWNER_NAMES` (your name exactly as Jago prints
it) and `OWNER_ACCOUNT_LAST4`. A plain entry counts for everyone; an entry written
`email=VALUE` counts only in that person's own ledger, so with
`you@gmail.com=BUDI SANTOSO,partner@gmail.com=SITI AMINAH` a transfer from you to your
partner is money leaving your ledger and arriving in theirs, not an internal move. A mail is only trusted when Gmail's own DKIM
check says it really came from Bank Jago.

The default categories are Food, Transportation, Charity, Entertainment, Home and
Personal. Each person can rename, hide, reorder and add their own categories in the app. The
first three show as buttons on the notification.

## Setup

Starting out? Follow [`SETUP.md`](SETUP.md): it goes step by step from the tools to
the first notification, and lists what already exists in your Google Cloud and
Cloudflare accounts. This section says how each piece is made, for a fresh start.

You need: the Google account that gets the Jago mails, a Cloudflare account,
[uv](https://docs.astral.sh/uv/), Node.js, Android Studio and, for reports,
rustledger (`rledger`).

### 1. Google Cloud (Gmail and Pub/Sub)

Create a Google Cloud project (no Firebase needed), then:

1. Enable the **Gmail API** and the **Cloud Pub/Sub API**.
2. OAuth consent screen: user type **External**, add the scopes `openid`, `email` and
   `https://www.googleapis.com/auth/gmail.readonly`, add your Gmail as a test
   user, then press **Publish app** so it shows **In production**. It stays
   unverified, which is fine for a personal app: you'll see a "Google hasn't
   verified this app" warning once when connecting. In "Testing" mode Google
   would drop access every 7 days.
3. Credentials > Create OAuth client ID > **Web application**. Authorized
   redirect URI: `https://<your worker>/auth/google/callback`. Note the client
   ID and secret.
4. Pub/Sub:
   - Create a topic, for example `jago-gmail`. Its full name,
     `projects/<project>/topics/jago-gmail`, is `PUBSUB_TOPIC`.
   - On the topic, give `gmail-api-push@system.gserviceaccount.com` the role
     **Pub/Sub Publisher**, so Gmail can post to it.
   - Create a service account, for example `jago-push`, with no roles. Its email
     is `PUBSUB_SERVICE_ACCOUNT`.
   - Create a **push** subscription on the topic with the endpoint
     `https://<your worker>/pubsub/push`. Turn on authentication with the
     `jago-push` service account and the same URL as the audience. The Worker
     checks that token on every push.
5. In Gmail, keep the filter that puts Jago's mails under a label (`Jago` by
   default, set by `GMAIL_LABEL`). The Worker only reads that label.

### 2. Cloudflare Worker

```sh
cd backend
uv sync                                    # FastAPI and the Workers tools
uv run pywrangler login
uv run pywrangler d1 create jago           # put the database_id in wrangler.toml
uv run pywrangler kv namespace create KV   # put the id in wrangler.toml
uv run pywrangler r2 bucket create jago-raw-mail
uv run pywrangler d1 migrations apply jago --remote   # 0001 to 0005
```

Fill in the `[vars]` in `wrangler.toml`: `PUBLIC_URL`, `PUBSUB_TOPIC`,
`PUBSUB_SERVICE_ACCOUNT`, `GOOGLE_CLIENT_ID` (not a secret), and `PUSH_HOSTS` if you
run your own ntfy server.

Then the secrets, which never go in git. Your Gmail address, name and account
digits are personal, so they go in as secrets too:

```sh
uv run pywrangler secret put GOOGLE_CLIENT_SECRET
openssl rand -hex 32 | tee /dev/tty | uv run pywrangler secret put ADMIN_TOKEN    # keep a copy somewhere safe
uv run pywrangler secret put ALLOWED_EMAILS        # the Google accounts that may sign in, comma separated
uv run pywrangler secret put OWNER_NAMES           # names exactly as Jago prints them; email=NAME for one person
uv run pywrangler secret put OWNER_ACCOUNT_LAST4   # optional, comma separated
uv run pywrangler deploy
```

This makes a new Worker called `jago-spending-tracker`. Your existing
`money-tracker-bot` Worker is left alone (see Open questions).

### 3. Sign in on each phone (this connects Gmail too)

There is no separate Gmail setup. Each person signs in from the Ledger app (step 4)
with the Google account that gets their Jago mails: one Google sign-in proves who they
are and allows read-only Gmail. The Worker then keeps that account's refresh token in
KV, links the mailbox to that person's own ledger, and within 2 minutes starts its Gmail
watch and brings in its last 3 days of Jago mail, one mail every 2 minutes. It renews
each watch by itself every day.

Only the addresses in `ALLOWED_EMAILS` can sign in (`OWNER_EMAILS`, its old name, is
still read when `ALLOWED_EMAILS` isn't set). It is checked at sign-in and on every
request, so removing an address and redeploying stops that person's phones at once.
If the list is empty, nobody can sign in.

Each Gmail account needs the label the Worker reads (`GMAIL_LABEL`). A push from Gmail
reads only the account it came from, and the cron goes through all of them.

```sh
# Which accounts are connected, when each last synced, and any error
curl -H "X-Admin-Token: <ADMIN_TOKEN>" https://<your worker>/admin/gmail
# Disconnect one (its sign-in is deleted from KV)
curl -X DELETE -H "X-Admin-Token: <ADMIN_TOKEN>" https://<your worker>/admin/gmail/<address>
# Pull in waiting mail sooner (call it a few times)
curl -X POST -H "X-Admin-Token: <ADMIN_TOKEN>" https://<your worker>/admin/sync
```

### 4. Your phone: the Ledger app's Jago plugin

1. Install **ntfy** from F-Droid and leave battery optimisation off for it. It is
   the UnifiedPush distributor that wakes the Ledger app. You need no ntfy account.
2. In the Ledger app: Settings > Plugins > **Jago**, turn it on, enter the Worker's
   address.
3. Press **Sign in with Google**. A browser tab opens on the Worker, which sends you
   to Google. Pick the account that gets your Jago mails, go past the unverified-app
   warning and allow read-only Gmail. The browser comes back to the app, which is then
   signed in with a token of its own, kept encrypted with the Android Keystore. The app
   proves it started the sign-in with PKCE, so another app that catches the redirect
   gets nothing it can use. **Your phones** lists your signed-in phones, and Remove
   signs one out at once.
4. Press **Turn on instant alerts** and pick ntfy. Without it the plugin still checks
   every 15 minutes or so, and whenever the app opens.
5. Check the account map: each Jago pocket and category goes to an account your
   journal declares. **Declare missing accounts** adds `2000-01-01 open` lines for any that
   aren't, through the same strict check.

Someone else who uses Jago signs in the same way on their own phone, with their own
allowed Google account, and gets their own ledger.

### 5. Reports

Every Jago entry in your journal carries `jago: "<id>"` and `method: "<qris, transfer, ...>"`
metadata, always in IDR (`45000 IDR`), so BQL queries work on your own journal:

```sql
-- Jago spending by category per month
SELECT year, month, account, sum(position) WHERE account ~ '^Expenses' AND entry_meta('jago') != NULL GROUP BY 1, 2, 3
-- every QRIS payment
SELECT date, payee, account, position WHERE entry_meta('method') = 'qris'
```

`/export/journal` renders the same entries as a stand-alone beancount file (with an
`open` line for each account it uses) for debugging; the plugin doesn't use it.
The Worker keeps lowercase account names (`expenses:food`); the export
capitalises them (`Expenses:Food`).

## API for the plugin

All routes take `Authorization: Bearer <phone token>` except the three `/auth` ones,
and each answers only from the signed-in person's own ledger.

| Route | What it does |
|---|---|
| `GET /auth/start?code_challenge=&state=` | Opened in a Custom Tab. Keeps the app's PKCE challenge (S256) for 10 minutes and sends the browser to Google. |
| `GET /auth/google/callback` | Google comes back here. Checks the ID token and `ALLOWED_EMAILS`, connects that Gmail, then redirects to `app.hledgerapp://jago-auth?code=&state=`. |
| `POST /auth/token` `{code, code_verifier, device_name}` | Trades the one-time code (2 minutes) and the app's PKCE verifier for this phone's token. |
| `GET /devices`, `DELETE /devices/{id}` | Your own signed-in phones, and signing one out. |
| `PUT /devices/me/push` `{endpoint}` | The phone's UnifiedPush endpoint; must be https on `PUSH_HOSTS`. |
| `DELETE /devices/me` | Signs this phone out. |
| `GET /queue[?since=]` | Without `since`: everything not yet written. With it: everything changed since, written and ignored included. Returns `now` to pass back next time, and the categories. |
| `POST /transactions/{id}/categorize` | First pick wins (`version` check). Wakes the phones. |
| `POST /transactions/{id}/written` `{skipped}` | The entry is in the journal (or was already). Wakes your other phones so they clear. |
| `GET /transactions/inbox` | Spends still waiting for a category. |

## Free plan limits that matter

- **CPU, 10 ms per request.** Parsing one mail takes about 2 to 7 ms in
  Pyodide, so the Worker parses one mail per request (`MAILS_PER_RUN`). Each new
  mail comes as its own push, and the cron every 2 minutes picks up anything
  left. Details, and what isn't measured yet, are in `backend/docs/cpu-check.md`. After
  deploying, watch CPU time on the Worker's Metrics tab.
- **5 cron triggers per account.** This Worker uses one.
- **100,000 requests a day, 50 outgoing requests per request.** Far above what a
  family's spending needs.

## Running the tests

GitHub Actions runs them on every push that touches `backend/` (`.github/workflows/backend.yml`). Locally:

```sh
cd backend
uv sync
uv run pytest
```

The tests use made-up mails in `backend/tests/fixtures/` (rebuilt by
`make_fixtures.py`), SQLite in place of D1, fake Google and ntfy servers, and
keys generated during the test. The journal test runs `rledger check` when rledger is
on the PATH or `RLEDGER_TEST_BINARY` points at it.

## Privacy

- The Worker asks for read-only Gmail access and only reads the label you set.
- Raw Jago mails are kept in your private R2 bucket, so they can be parsed again
  if Jago changes its format. Mails that aren't transactions aren't kept.
- Every change to a transaction goes into an audit log with who made it.
- Never commit real mails, secrets, service-account keys or keystores. `wrangler.toml`
  holds only ids and addresses; your Gmail address, name and account digits go in as
  Worker secrets.

## Open questions

- **Replace or run beside `money-tracker-bot`?** Running both means two systems
  read the same mails. Once this one works, you may want to switch the old one off.
- **Cash withdrawals.** `CASH_MODE = "asset"` (the default) books them to
  `assets:cash`, and you record cash spending by hand. `"spending"` treats a
  withdrawal as one spend and asks for its category.
- **Notifications on other phones.** When one person sorts a spend, the others'
  notifications stay until tapped. A tap then sees it's already sorted and
  clears quietly.
