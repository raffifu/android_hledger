# Setting up the Jago Worker and plugin from scratch

The path from nothing to Jago spending showing up in the Ledger app, on NixOS and
an Android phone without Google Play services (GrapheneOS is fine). About 30 minutes.

## What already exists in your accounts

These were made for you on 2026-12-21, and `wrangler.toml` already points at them:

- **Google Cloud project `jago-spending-tracker`:** Gmail API and Pub/Sub API on, the
  topic `jago-gmail` with Gmail allowed to publish, a push subscription to
  `/pubsub/push` on the Worker, the sign-in screen "Jago Spending Tracker" in
  production with Gmail read-only access, and the OAuth client "Jago Worker".
- **Cloudflare:** the D1 database `jago` (migrations 0001 and 0002 applied), a KV
  namespace and the R2 bucket `jago-raw-mail`. No Worker is deployed yet.

So you don't redo any of that. If you ever start over in new accounts, the README's
"Setup" section lists how each piece was made.

## 1. Tools

```sh
nix shell nixpkgs#uv nixpkgs#nodejs nixpkgs#python312 nixpkgs#git
```

Run the rest inside that shell. uv installs the Python packages, and Node runs
Cloudflare's wrangler under `pywrangler`.

## 2. Get the code

```sh
git clone https://github.com/raffifu/android_hledger
cd android_hledger/backend
uv sync
uv run pywrangler login        # opens a browser to sign in to Cloudflare
```

(Until the "several Gmail accounts" PR is merged, run `git checkout multi-gmail`
before `cd backend`.)

## 3. Update the database

```sh
uv run pywrangler d1 migrations apply jago --remote
```

It applies what's missing and skips the rest: 0003 (the table of Gmail accounts), 0004
(the source pocket number of each transaction) and 0005 (per-person sign-in).

0005 signs out every phone paired with a code, so after deploying each person signs in
once with Google (step 9). Your ledger and its history stay yours: at your first sign-in
the Worker matches your email with the owner who paired before, and takes that over.
Someone else who signs in gets a new ledger of their own, and their mailbox moves to it
from that moment; what is already in your ledger stays there.

## 4. Google client secret

In the Google Cloud console, project `jago-spending-tracker`: Google Auth Platform >
Clients > **Jago Worker** > **Add secret**. Copy it; Google shows it only once.

## 5. Worker secrets

Each command asks for the value; paste it and press Enter.

```sh
uv run pywrangler secret put GOOGLE_CLIENT_SECRET   # from step 4
openssl rand -hex 32                               # copy this into your password manager first
uv run pywrangler secret put ADMIN_TOKEN            # paste that same value
uv run pywrangler secret put ALLOWED_EMAILS         # you@gmail.com,partner@gmail.com
uv run pywrangler secret put OWNER_NAMES            # you@gmail.com=BUDI SANTOSO,partner@gmail.com=SITI AMINAH
uv run pywrangler secret put OWNER_ACCOUNT_LAST4    # optional: you@gmail.com=1234
```

- `ALLOWED_EMAILS`: the Google accounts that may sign in, comma separated. Each must be
  the account that gets that person's Jago mails. If you set `OWNER_EMAILS` before, it is
  still read while `ALLOWED_EMAILS` isn't set.
- `OWNER_NAMES`: each account holder's name exactly as Jago prints it in the mails.
  Written `email=NAME`, a name counts only in that person's ledger: a transfer to it is a
  move between their own accounts. A plain name counts for everyone, as before.
- `OWNER_ACCOUNT_LAST4`: last 4 digits of your accounts at other banks, if transfers to
  them should count as internal too, in the same `email=1234` form. If you don't need
  it, skip it.

## 6. Google sign-in address

In the Google Cloud console, project `jago-spending-tracker`: Google Auth Platform >
Clients > **Jago Worker** > Authorized redirect URIs > add
`https://jago-spending-tracker.raffifebriandikau.workers.dev/auth/google/callback` and
save. Then Data access > add the scopes `openid` and `.../auth/userinfo.email` beside
Gmail read-only, and save.

## 7. Deploy

```sh
uv run pywrangler deploy
```

Check it: `https://jago-spending-tracker.raffifebriandikau.workers.dev/` shows the
home page, and `/health` answers `{"status":"ok"}`.

## 8. A Gmail label for Jago's mails, in each account

In each Gmail account you'll connect: search `from:noreply@jago.com`, then
Show search options > **Create filter** > **Apply the label** > new label `Jago` >
tick "Also apply filter to matching conversations" > Create filter. The Worker reads
only that label.

## 9. Each phone

1. Install **ntfy** from F-Droid. In Android's settings, set its battery use to
   Unrestricted. You don't need an ntfy account.
2. Install the Ledger app's APK: GitHub > android_hledger > Actions > the latest green
   "CI" run on main > Artifacts > `app-release-apk`. Unzip it and install
   `app-release.apk`.
3. In the app: Settings > Plugins > **Jago**. Turn it on and enter
   `https://jago-spending-tracker.raffifebriandikau.workers.dev`.
4. Press **Sign in with Google**. A browser tab opens; pick the Google account that gets
   your Jago mails, go past "Google hasn't verified this app" (Advanced > Go to Jago
   Spending Tracker), and allow read-only Gmail access. The browser comes back to the
   app, signed in. This also connects that Gmail: the last 3 days of Jago mail come in
   over the next few minutes.
5. Press **Turn on instant alerts** and pick ntfy.
6. Check the account map, and press **Declare missing accounts** if it lists any.

Someone else who uses Jago does the same on their own phone, with their own Google
account from `ALLOWED_EMAILS`. They get a ledger of their own and see only their own
transactions.

## 10. Test it

Make a small QRIS payment or transfer with Jago. Within a minute or two you should
get a notification asking for a category. If not:

```sh
curl -H "X-Admin-Token: <ADMIN_TOKEN>" https://jago-spending-tracker.raffifebriandikau.workers.dev/admin/gmail
curl -X POST -H "X-Admin-Token: <ADMIN_TOKEN>" https://jago-spending-tracker.raffifebriandikau.workers.dev/admin/sync
```

The first shows each account's last sync and any error; the second pulls in waiting
mail now. `uv run pywrangler tail` shows the Worker's logs live.
