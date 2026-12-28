# Ledger: beancount on your phone

An Android app that runs the real **rustledger 0.25** (`rledger`, a Rust implementation of
[beancount](https://beancount.github.io)) on the phone, on your own beancount journal, offline.
It shows your accounts, lets you search transactions with short query terms or BQL, and adds new
entries that rledger checks (beancount is always strict) before anything is written.

The app never adds up or converts amounts itself: every figure on screen is rledger's.

## What's in it

- **Accounts**: net worth, the balance sheet tree (assets, liabilities, equity) and this month's
  revenue and expenses, all BQL queries run by rledger, with This month, This year, All time and custom
  periods. Tap an account for its register with the running balance.
- **Transactions**: newest first, grouped by day. The search box takes short terms
  (`desc:grab acct:Food date:thismonth tag:trip status:!`; plain words match the description; a search
  starting with `where ` is passed to rledger as raw BQL), and the filter sheet writes the same terms for you. Queries that
  rledger can't read show rledger's message and keep the last good results. Saved searches as chips.
- **Detail**: postings, tags, the entry's own lines from the journal file, copy, and "more like this".
- **Add**: Spending, Income or Transfer, the amount, two rows of account chips taken from your journal,
  an optional description (recent payees fill in the accounts), date chips. More options has status,
  a note or tags, splitting across several accounts, and the exact journal text that will be written.
- **Settings**: sync and check status, where new entries go, theme, language (English and
  Indonesian, also via Android's per-app language setting), default period, and Widget and reminders.
- **Home screen widgets** (Jetpack Glance): *Quick add* (Spending, Income, Transfer; a single + when
  narrow), *Ledger summary* (this month's spending as rledger reports it, hidden as
  `Rp ••••` until you tap it) and *Ledger summary with amounts* (always shown). Both summaries show the
  last entry, entries waiting to sync, a + button and up to three recent payees. Widgets only open the
  Add screen: they never save, run rledger or touch git. They draw `widget.json`, a snapshot the app
  saves after each refresh or save.
- **Launcher shortcuts**: long-press the icon for Spending, Income or Transfer.
- **Reminders**: off until you turn them on. Notifications at 12:00 and 19:00 (either time can be
  changed or turned off, every day or weekdays), from the phone's own AlarmManager, so no Google
  services. With *Only when nothing is added* on, 12:00 stays quiet if anything is dated today and
  19:00 stays quiet if the count went up since 12:00. The check is one local rledger query (no git
  pull, no network). Buttons: Add spending, Snooze 1 hour, Nothing today. Saving an entry dated today
  clears a showing reminder.

- **Plugins** (Settings > Plugins): other places entries come from, compiled into the same APK and off until you
  switch them on. A plugin never writes the journal: it hands the app proposals, which wait in the **Inbox** (its count
  shows on Transactions) and as notifications with up to three buttons. A button saves in the background through the
  same strict check, backup and git push as the Add screen; Other opens Add filled in. Each entry carries the
  plugin's tag (`jago:<id>`), so nothing is written twice, and an entry you typed by hand with the same amount within a
  day on the same account shows as "Looks already added". If rledger refuses a save, the proposal stays in the inbox
  with rledger's message.
- **Jago plugin**: Bank Jago transactions from the Jago Worker
  in `backend/`, which reads Jago's mails. Its setup and deploy steps are in `backend/README.md`.
  Sign in once with your own Google account (each person gets their own ledger), give each Jago pocket number a name under **Pocket names** (newer QRIS mails show only
  the number; a name Jago printed beside the same number in another mail is used until you set one), map each pocket
  and category to your journal's accounts (Declare missing accounts adds
  `account` lines through the strict check), and turn on instant alerts with the **ntfy** app from F-Droid as the
  UnifiedPush distributor. Wake-ups carry only the word `sync`; details come over HTTPS with the phone's own token.
  Without ntfy the plugin still checks about every 15 minutes (WorkManager) and when the app opens. Fees, Sadaqah,
  top-ups, own transfers, money in and cash withdrawals are written without asking unless you turn that off. Nothing
  in it needs Google Play services.

## How saving works

1. The form becomes journal text in your journal's own style (`Rp45.000`).
2. The app writes a candidate copy of the file next to it and runs `rledger check` on it with the
   rest of your journal. If rledger refuses (unbalanced, failing balance assertion, unopened account),
   you see rledger's message and nothing is saved.
3. It reads the new entry back with rledger and checks the amounts are what you typed, so a wrong
   number is caught and reported instead of saved.
4. Only then does it replace the file. The old version is kept in the app's private storage
   (last 20 saves), not next to your journal, so Syncthing and git don't pick up backup files.
5. With git: it commits, pushes, and if the remote moved on, pulls with a union merge and checks again.

While the journal has an error from another edit, adding is paused so a new entry can't hide it.

## Where the journal comes from

The journal is `main.beancount` by default. If the file is missing or empty, a setup wizard writes a
starter one: main currency, account names, optional opening balances. rledger checks the text first,
and the wizard never overwrites a file that has content. In git mode it also adds `.gitattributes`
and pushes.

- **Git repository** (recommended when you add from several devices). The app clones it over HTTPS
  with a user name and an access token, stored encrypted with the Android Keystore. Merges keep both
  sides' new lines in journal files, like git's `merge=union`, and rledger's check runs after
  every merge. Add `*.beancount merge=union` to `.gitattributes` so your laptop merges the same way.
- **Folder on this phone**, for example one Syncthing keeps. rledger runs as its own program, so it
  needs **All files access** to read the folder and follow `include` lines. If Syncthing leaves a
  `.sync-conflict-` copy, the app tells you; it never merges those on its own.
- **In the app**: the files live in the app's own storage. Nothing else on the phone can see them, so
  turn on S3 sync (below) if you want them on a second phone or kept off the phone.

### Sync across phones with R2 or S3 storage

A journal kept **In the app** or in a **Folder on this phone** can sync through any S3-compatible bucket
(Cloudflare R2, Backblaze B2, MinIO, AWS S3). Set it up in setup, or later in **Settings > Sync across
phones**. Git journals keep git sync.

- **One bucket per person.** An R2 key can only be limited to a whole bucket, so give each person their
  own bucket and a key with *Object Read & Write* on that bucket alone. The key stays on the phone,
  encrypted with the Android Keystore.
- **How it's stored:** every sync writes a numbered version under the prefix: `versions/000042.json`
  lists the files, and `blobs/<sha256>.gz` holds their content. Versions are written create-only
  (`If-None-Match: *`), so two phones can't both write version 43; the second one merges and tries 44.
  **Test connection** checks that the storage honours this.
- **Merging:** entries added on both phones are joined, and rledger checks the result before anything is
  uploaded. If the merged journal doesn't pass, the app shows the error and lets you fix it, keep this
  phone's journal, or take the bucket's.
- **First sync:** with a journal on both sides, the app shows how many entries each has and lets you pick
  which one becomes the shared journal. Files it replaces are kept as `*.s3.bak` copies.
- **History:** Settings shows the latest versions and can restore one as a new version. Versions from the
  last 30 days are all kept, then one per day; unused blobs are removed after a day.
- The app syncs when it opens, after each save, and about every 15 minutes in the background while
  online. Don't also sync the same folder with Syncthing, or the two will fight.

## Building

Everything goes through the flake on x86_64 Linux (NixOS):

```
nix run .#apk
```

This fetches rustledger 0.25's prebuilt static arm64 binary (linked against musl, so it needs nothing
from Android; pinned and checked against the release's SHA-256, see `nix/rustledger.nix`), puts it in
the APK as `lib/arm64-v8a/librledger.so`, and builds the debug APK at
`android/app/build/outputs/apk/debug/app-debug.apk`. For daily use, install CI's release APK: a debug build
is much slower. Nothing is compiled, so the first run is quick.

If you already have an arm64 rledger, use it instead: `RLEDGER_ANDROID_BINARY=/path/to/rledger nix run .#apk`.

Tests for the core (amounts, rledger's JSON, the query guard, saving, git merges, the setup wizard), against the real rledger:

```
nix run .#test
```

GitHub Actions (`.github/workflows/ci.yml`) runs the same tests, fetches the arm64 rledger (cached
until the Nix files change), runs the tests again with that arm64 binary under qemu, and builds the
release APK. Each run's APK is under the run's Artifacts as `app-release-apk`.

`checks/uicheck` compiles the Compose screens against Compose for desktop (and `./gradlew :core:test`
there runs the core tests), for places where Google's Maven repository can't be reached.

## Layout

- `android/core`: plain Kotlin, no Android: rledger runner and BQL JSON, query guard, journal writer and
  appender, git sync (JGit), and the screen models. Tested on the JVM.
- `android/app`: Compose screens (`ui/`, no Android imports) and the Android glue (`android/`).
- `android/plugin-api`: the plugin contract, plain Kotlin: plugins, proposals, the inbox, the doubles check. The core's
  `plugins/PluginHost.kt` runs plugins and is the only place that turns a proposal into an entry.
- `android/plugins/jago`: the Jago plugin (an Android library): the Worker's API, the account map, UnifiedPush.
- `backend`: the Jago Worker (Cloudflare Python Worker) the plugin talks to. Setup in `backend/README.md`.
- `nix/rustledger.nix`: upstream's prebuilt static rledger binaries (x86_64 for tests, aarch64 for the phone), pinned by SHA-256, because nixpkgs doesn't package rustledger. The flake's packages are `rustledger`, `rustledgerAarch64` and `rustledgerAndroid` (the arm64 binary as `librledger.so` with its checksum).

## Notes

- rustledger is GPL-3.0; the APK bundles it, so share the APK only under the GPL's terms.
- Fonts: Plus Jakarta Sans and JetBrains Mono, both under the SIL Open Font License 1.1.
- The app targets Android 11 and later, arm64 only.
