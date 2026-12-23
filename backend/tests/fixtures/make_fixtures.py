"""Writes the anonymised Jago fixture mails in this folder.

Every name, number and amount here is made up. The HTML copies only the *shape* of
Jago's templates (single-part text/html, quoted-printable, a "Transaction Summary"
table of title/content cells, or a sentence for the sentence-only templates).

Run: python tests/fixtures/make_fixtures.py
"""

from __future__ import annotations

from email.message import EmailMessage
from email.policy import SMTP
from pathlib import Path

HERE = Path(__file__).parent
OWNER = "BUDI SANTOSO"

AUTH_OK = (
    "mx.google.com; dkim=pass header.i=@jago.com header.s=mail header.b=AbCdEf12;"
    " spf=pass (google.com: domain of bounces@mail03.jago.com designates 192.0.2.10 as permitted sender) "
    "smtp.mailfrom=bounces@mail03.jago.com; dmarc=pass (p=NONE sp=NONE dis=NONE) header.from=jago.com"
)

HEAD = """<!DOCTYPE html><html lang="en"><head><title>Jago Mail</title>
<style>.transfer-table-title{font-size:16px}</style></head><body><div class="purple-bg"><div class="main">
<div class="header-jago"><a href="https://example.invalid/"><img src="https://example.invalid/logo.png" alt="Jago"/></a></div>
<div class="body"><div class="transfer">"""

FOOT = """</div><div class="closing-tagline"><p>From saving, transacting, to investing, do it all your way.</p></div></div>
<div class="footer-contactus"><div class="h4">Need help?</div><div>You can contact Tanya Jago at 1500 746.</div></div>
<div class="footer-jago-netral"><span>PT Bank Jago Tbk is licensed and supervised by Financial Services Authority (OJK).</span></div>
</div></div></body></html>"""


def table(rows: list[tuple[str, str]]) -> str:
    out = [
        '<table class="transfer-rectangle"><tbody><tr><td><p class="transfer-grey-font">Transaction Summary</p></td>'
        '<td> </td><td rowspan="5"><img src="https://example.invalid/chill.png"/></td></tr>'
    ]
    for label, value in rows:
        out.append(
            f'<tr><td valign="top"><p class="transfer-table-title">{label}</p></td>'
            f'<td valign="top"><p class="transfer-table-content">{value}</p></td></tr>'
        )
    out.append("</tbody></table>")
    return "".join(out)


def greeting(intro: str) -> str:
    return (
        f'<p class="transfer-title">Assalamu&#39;alaikum {OWNER},</p>'
        f'<p class="transfer-paid">{intro}</p><p></p>'
    )


def mail(name: str, subject: str, html: str, date: str, msgid: str, *, sender="noreply@jago.com", auth=AUTH_OK):
    msg = EmailMessage(policy=SMTP)
    msg["Authentication-Results"] = auth
    msg["From"] = f'"Jago" <{sender}>'
    msg["To"] = "<owner@example.com>"
    msg["Date"] = date
    msg["Subject"] = subject
    msg["Message-Id"] = f"<{msgid}@smtp-relay.example.invalid>"
    msg.set_content(html, subtype="html", charset="utf-8", cte="quoted-printable")
    (HERE / f"{name}.eml").write_bytes(msg.as_bytes())


def main() -> None:
    mail(
        "qris",
        "You have made a payment to WARUNG CONTOH JAYA💸",
        HEAD
        + greeting("Thank you for trusting Jago! You have made a payment, and here are the details:")
        + table(
            [
                ("From", "100000001234"),
                ("To", "WARUNG CONTOH JAYA 9360000000000000001"),
                ("Amount", "Rp 45.000"),
                ("Transaction Date", "06 December 2026, 18:45 WIB"),
                ("Transaction Status", "Successful"),
                ("Acquirer Name", "OVO"),
                ("Merchant Location", "Jakarta"),
                ("Terminal ID", "TERMINALX0000001"),
                ("Customer PAN", "9360000000000001234"),
                ("Tip Amount", "Rp 0"),
            ]
        )
        + FOOT,
        "Sat, 06 Dec 2026 11:45:19 +0000",
        "qris-0001",
    )
    mail(
        "qris_named",
        "You have made a payment to KEDAI CONTOH &amp; DIMSUM💸",
        HEAD
        + greeting("Thank you for trusting Jago! You have made a payment, and here are the details:")
        + table(
            [
                ("From", "SDC • 100000005678"),
                ("To", "KEDAI CONTOH &amp; DIMSUM 9360000000000000002"),
                ("Amount", "Rp 55.500"),
                ("Transaction Date", "04 January 2026, 18:33 WIB"),
                ("Transaction Status", "Successful"),
                ("Acquirer Name", "Bank Contoh"),
                ("Merchant Location", "Jakarta"),
                ("Terminal ID", "00000002"),
                ("Customer PAN", "9360000000000005678"),
                ("Tip Amount", "Rp 0"),
            ]
        )
        + FOOT,
        "Sun, 04 Jan 2026 11:33:49 +0000",
        "qris-0002",
    )
    mail(
        "transfer_external",
        "You have made a transfer💸",
        HEAD
        + greeting("Thank you for trusting Jago! You have transferred some money and here are the details:")
        + table(
            [
                ("From", "Main • 100000001234"),
                ("To", "SITI RAHAYU BCA • 2000005678"),
                ("Amount", "Rp150.000"),
                ("Transaction Date", "05 December 2026 21:17 WIB"),
            ]
        )
        + FOOT,
        "Fri, 05 Dec 2026 14:17:24 +0000",
        "transfer-0001",
    )
    mail(
        "transfer_own",
        "You have made a transfer💸",
        HEAD
        + greeting("Thank you for trusting Jago! You have transferred some money and here are the details:")
        + table(
            [
                ("From", "Main • 100000001234"),
                ("To", f"{OWNER} BNI • 3000009999"),
                ("Amount", "Rp300.000"),
                ("Transaction Date", "05 December 2026 21:20 WIB"),
            ]
        )
        + FOOT,
        "Fri, 05 Dec 2026 14:20:00 +0000",
        "transfer-0002",
    )
    mail(
        "partner",
        "You have made a transaction via Tokopedia 💸",
        HEAD
        + greeting("Thank you for trusting Jago! You have made a transaction via Jago Partner, and here are the details:")
        + table(
            [
                ("Source of fund:", "Main • 100000001234"),
                ("Jago partner:", "Tokopedia"),
                ("Amount:", "Rp23.750"),
                ("Transaction Date:", "07 December 2026 12:34 WIB"),
            ]
        )
        + FOOT,
        "Sun, 07 Dec 2026 05:34:21 +0000",
        "partner-0001",
    )
    mail(
        "topup",
        "You have done an e-Wallet top up💸",
        HEAD
        + greeting("Thank you for trusting Jago! You just did a top up, here are the details:")
        + table(
            [
                ("From:", "100000001234"),
                ("To:", "081200000000"),
                ("Amount:", "Rp10.000"),
                ("Transaction Date", "02 December 2026 08:50 WIB"),
            ]
        )
        + FOOT,
        "Tue, 02 Dec 2026 01:50:34 +0000",
        "topup-0001",
    )
    mail(
        "cashout",
        "You have withdrawn cash💵",
        HEAD
        + greeting("Thank you for trusting Jago! You have withdrawn cash. Here are the details:")
        + table([("Amount", "Rp300.000"), ("Transaction Date", "21 November 2026 08:03 WIB")])
        + FOOT,
        "Sat, 21 Nov 2026 01:03:52 GMT",
        "cashout-0001",
    )
    mail(
        "card",
        "You have made a transaction using your debit card",
        HEAD
        + greeting("You have recently made a transaction of Rp349.000 using your Jago debit card.")
        + '<p class="transfer-closing">You can view the transaction history in your Pocket Details inside the Jago app.</p>'
        + FOOT,
        "Thu, 22 Oct 2026 04:30:14 +0000",
        "card-0001",
    )
    mail(
        "fee",
        "You've been charged an insufficient funds fee.",
        HEAD
        + f'<p class="transfer-title">Hello {OWNER},</p>'
        + '<p class="transfer-paid">You have been charged a fee of Rp Rp5.000 because the balance in the linked pocket '
        "is insufficient for Visa transactions at EXAMPLE STREAMING &#43;10000000000 US .</p>"
        + '<p class="transfer-closing">You can use the Auto-Budgeting feature to ensure your balance is always sufficient.</p>'
        + FOOT,
        "Wed, 10 Dec 2026 23:33:48 +0000",
        "fee-0001",
    )
    mail(
        "incoming_transfer",
        "Yay! You've received some money💰",
        HEAD
        + greeting("Your Jago Pocket has received some money and here are the details:")
        + table(
            [
                ("From", "ANDI WIJAYA Jago • 4000001111"),
                ("To", "Main • 100000001234"),
                ("Amount", "Rp500.000"),
                ("Transaction Date", "21 November 2026 18:00 WIB"),
            ]
        )
        + FOOT,
        "Fri, 21 Nov 2026 11:00:14 +0000",
        "incoming-0001",
    )
    mail(
        "incoming_ewallet",
        "Your Jago Pocket has received some money from GoPay",
        HEAD
        + f'<p class="transfer-title">Hello {OWNER},</p>'
        + '<p class="transfer-paid">Your Jago Pocket has received Rp250.000 from a GoPay account.</p>'
        + FOOT,
        "Tue, 25 Nov 2026 16:29:30 +0000",
        "incoming-0002",
    )
    mail(
        "sadaqah",
        "Thank you for giving Sadaqah!",
        HEAD
        + f'<p class="transfer-title">Assalaamu&#39;alaikum {OWNER},</p>'
        + "<p>Thank you, you&#39;ve successfully give Sadaqah. Here&#39;s the details:</p>"
        + table(
            [
                ("From Pocket:", f"{OWNER} Main • 100000001234"),
                ("To:", "Contoh Foundation"),
                ("On Behalf of:", ""),
                ("Category:", "Aid Humanity"),
                ("Amount:", "Rp50.000"),
                ("Date &amp; Time:", "15 November 2026 04:48 WIB"),
            ]
        )
        + FOOT,
        "Fri, 14 Nov 2026 21:48:55 +0000",
        "sadaqah-0001",
    )
    mail(
        "contact_added",
        "A new contact was added to your contact list",
        HEAD + greeting("A new contact has been saved to your contact list.") + FOOT,
        "Mon, 01 Dec 2026 10:00:00 +0000",
        "contact-0001",
    )
    mail(
        "unknown_with_amount",
        "You have made a brand new kind of payment",
        HEAD
        + greeting("Here are the details:")
        + table([("Amount", "Rp12.000"), ("Transaction Date", "01 December 2026 10:00 WIB")])
        + FOOT,
        "Mon, 01 Dec 2026 03:00:00 +0000",
        "unknown-0001",
    )
    mail(
        "spoofed_sender",
        "You have made a payment to WARUNG CONTOH JAYA",
        HEAD + table([("Amount", "Rp 45.000"), ("Transaction Date", "06 December 2026, 18:45 WIB")]) + FOOT,
        "Sat, 06 Dec 2026 11:45:19 +0000",
        "spoof-0001",
        sender="noreply@jago-payments.example",
        auth=AUTH_OK.replace("@jago.com", "@jago-payments.example"),
    )
    mail(
        "no_dkim",
        "You have made a payment to WARUNG CONTOH JAYA",
        HEAD + table([("Amount", "Rp 45.000"), ("Transaction Date", "06 December 2026, 18:45 WIB")]) + FOOT,
        "Sat, 06 Dec 2026 11:45:19 +0000",
        "nodkim-0001",
        auth="mx.google.com; dkim=fail header.i=@jago.com; spf=softfail",
    )
    mail(
        "missing_amount",
        "You have made a payment to WARUNG CONTOH JAYA",
        HEAD + table([("To", "WARUNG CONTOH JAYA 9360000000000000001"), ("Transaction Date", "06 December 2026, 18:45 WIB")]) + FOOT,
        "Sat, 06 Dec 2026 11:45:19 +0000",
        "missing-0001",
    )


if __name__ == "__main__":
    main()
