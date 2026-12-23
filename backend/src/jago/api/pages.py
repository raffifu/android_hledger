"""Public home and privacy pages, linked from the Google sign-in screen's branding."""

_STYLE = (
    "body{font-family:system-ui,sans-serif;max-width:40rem;margin:2rem auto;padding:0 1rem;line-height:1.5;color:#222}"
    "h1{font-size:1.5rem}h2{font-size:1.1rem;margin-top:1.5rem}a{color:#0b57d0}"
)


def _page(title: str, body: str) -> str:
    return (
        "<!doctype html><html lang=en><head><meta charset=utf-8>"
        "<meta name=viewport content='width=device-width,initial-scale=1'>"
        f"<title>{title}</title><style>{_STYLE}</style></head><body>{body}</body></html>"
    )


HOME_HTML = _page(
    "Jago Spending Tracker",
    """<h1>Jago Spending Tracker</h1>
<p>A personal tool that turns Bank Jago transaction emails into entries for an
<a href="https://beancount.github.io">beancount</a> journal.</p>
<p>It reads only the Gmail messages under the label that a Jago filter applies, in the accounts
the owner connects, with read-only access. It picks out the amount, date and merchant of each transaction and
sends them to that person's own Ledger app on Android, where they pick a category and the
entry is added to their journal.</p>
<p>It is run by one person for themselves and a few people they allow, and is not offered to the public.</p>
<p><a href="/privacy">Privacy policy</a></p>""",
)

PRIVACY_HTML = _page(
    "Privacy policy - Jago Spending Tracker",
    """<h1>Privacy policy</h1>
<p>Jago Spending Tracker is a personal tool. This page says what it does with Google account data.</p>
<h2>What it reads</h2>
<p>With the Gmail read-only permission, it reads only the messages under one Gmail label in each
connected account, the label that a filter puts Bank Jago's transaction emails under. It never sends,
changes or deletes mail.</p>
<h2>What it keeps</h2>
<p>From each of those emails it keeps the transaction details (amount, date and time, merchant or
counterparty, payment method, and the pocket with its account number) in a database on the owner's Cloudflare account. It also keeps
a copy of each of those emails there, so that they can be read again if the parser changes, and the
Google sign-in token that lets it read new mail, and the email address and Google account id of each person who signs in.</p>
<h2>Who sees it</h2>
<p>Only the person whose mailbox it came from, through their own Ledger app after signing in with
that Google account. Each person sees only their own transactions. Only Google accounts on the
owner's allow-list can sign in. The data is not sold, not shared with anyone else, not used for advertising and not used to train any AI model.</p>
<h2>Removing access</h2>
<p>The owner can remove this tool's access at any time from their Google Account's third-party access
page. Data it keeps can be deleted by deleting its Cloudflare database, storage bucket and key store.</p>
<p><a href="/">Home</a></p>""",
)
