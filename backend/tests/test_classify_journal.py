import shutil
import subprocess
from datetime import datetime, timezone

import pytest
from conftest import fixture

from jago.domain.classify import CashMode, classify, merchant_key
from jago.domain.journal import monthly_summary, pocket_account, render_journal
from jago.domain.models import Direction, Method, OwnerProfile, Status, Transaction
from jago.domain.parser import parse_email

OWNER = OwnerProfile(names=["Budi Santoso"], own_account_last4=["9999"])


def c(name, mode=CashMode.ASSET):
    return classify(parse_email(fixture(name)).transaction, OWNER, mode)


def test_spending_needs_category():
    for name in ("qris", "partner", "card", "transfer_external"):
        r = c(name)
        assert r.needs_category and not r.is_internal, name


def test_not_spending():
    assert c("transfer_own").is_internal
    assert c("topup").fixed_account == "assets:ewallet"
    assert c("incoming_ewallet").is_internal  # back from own GoPay
    assert c("incoming_transfer").fixed_account == "income:transfers"


def test_cash_modes():
    assert c("cashout").fixed_account == "assets:cash"
    assert c("cashout", CashMode.SPENDING).needs_category


def test_fee_and_sadaqah():
    assert c("fee").fixed_account == "expenses:fees"
    assert c("sadaqah").auto_category == "Charity"


def test_merchant_key():
    assert merchant_key("Indomaret 123  Kemang") == "indomaret kemang"
    assert merchant_key("") is None


def txn(i, amount, **kw):
    base = dict(
        id=f"t{i}", ledger_id="main", source_message_id=f"<m{i}>", method=Method.QRIS, direction=Direction.OUT,
        amount_idr=amount, occurred_at=datetime(2026, 12, i, 5, 0, tzinfo=timezone.utc), counterparty=f"Shop {i}",
    )
    base.update(kw)
    return Transaction(**base)


CATS = {"food": "expenses:food", "home": "expenses:home"}

SAMPLE = [
    txn(1, 45000, category_id="food", pocket="Main"),
    txn(2, 120000),  # uncategorized
    txn(3, 5000, method=Method.FEE, fixed_account="expenses:fees", counterparty="Insufficient funds fee (X)"),
    txn(4, 500000, method=Method.INCOMING, direction=Direction.IN, fixed_account="income:transfers", counterparty="A; B|C"),
    txn(5, 10000, method=Method.TOPUP, is_internal=True, fixed_account="assets:ewallet", partner="GoPay", counterparty=None),
    txn(6, 99000, status=Status.IGNORED),
    txn(7, 300000, method=Method.TRANSFER, is_internal=True, fixed_account="assets:other-bank", counterparty_bank="BNI"),
    txn(8, 75000, category_id="home", pocket="SMA Fund", note="paint for the gate"),
]


def test_journal_text():
    j = render_journal(SAMPLE, CATS)
    assert "2026-12-01 * Shop 1\n    ; jago:t1, method:qris\n    expenses:food  IDR 45000\n    assets:jago:main" in j
    assert "2026-12-02 ! Shop 2" in j and "expenses:uncategorized  IDR 120000" in j
    assert "assets:ewallet:gopay  IDR 10000" in j
    assert "assets:other-bank:bni  IDR 300000" in j
    assert "A, B/C" in j  # no hledger comment or payee separators leak in
    assert "t6" not in j
    assert "assets:jago:sma-fund" in j and "; paint for the gate" in j


@pytest.mark.skipif(shutil.which("hledger") is None, reason="hledger not installed")
def test_journal_balances_in_hledger(tmp_path):
    p = tmp_path / "jago.journal"
    p.write_text(render_journal(SAMPLE, CATS))
    out = subprocess.run(["hledger", "-f", str(p), "balance", "expenses", "--flat", "-N"], capture_output=True, text=True)
    assert out.returncode == 0, out.stderr
    lines = {l.split()[-1]: l.split()[0:2] for l in out.stdout.strip().splitlines()}
    assert lines["expenses:food"] == ["IDR", "45.000"]
    assert lines["expenses:fees"] == ["IDR", "5.000"]
    check = subprocess.run(["hledger", "-f", str(p), "check", "balanced"], capture_output=True, text=True)
    assert check.returncode == 0, check.stderr


def test_monthly_summary():
    s = monthly_summary(SAMPLE, {"food": "Food", "home": "Home"})
    assert s == {"Uncategorized": 120000, "Home": 75000, "Food": 45000, "Fees": 5000}


def test_pocket_account():
    assert pocket_account(None) == "assets:jago:main"
    assert pocket_account("Dana Darurat") == "assets:jago:dana-darurat"
