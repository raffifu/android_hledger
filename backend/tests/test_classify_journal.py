import os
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
    txn(8, 75000, category_id="home", pocket="SMA Fund", note="paint for the gate", source_account="100000005678"),
]


def test_journal_text():
    j = render_journal(SAMPLE, CATS)
    assert j.startswith('option "operating_currency" "IDR"\n')
    assert "2000-01-01 open Expenses:Food\n" in j and "2000-01-01 open Assets:Jago:Main\n" in j
    assert (
        '2026-12-01 * "Shop 1" ""\n  jago: "t1"\n  method: "qris"\n'
        "  Expenses:Food  45000 IDR\n  Assets:Jago:Main"
    ) in j
    assert '2026-12-02 ! "Shop 2" ""' in j and "Expenses:Uncategorized  120000 IDR" in j
    assert "Assets:Ewallet:Gopay  10000 IDR" in j
    assert "Assets:Other-bank:Bni  300000 IDR" in j
    assert '"A; B|C" ""' in j  # beancount strings take ; and | as they are
    assert "Assets:Jago:Sma-fund" in j and '"Shop 8" "paint for the gate"' in j
    assert '  jago: "t8"\n  method: "qris"\n  source: "100000005678"\n' in j
    assert j.count("source:") == 1  # only entries that know their pocket number
    assert "t6" not in j


ODD = txn(9, 1000, counterparty='Toko "Q" \\ B', note="line\ntwo")


def test_empty_partner_or_bank_slug_falls_back_to_the_parent_account():
    t = [
        txn(1, 1000, fixed_account="assets:ewallet", partner="!!!"),
        txn(2, 1000, fixed_account="assets:other-bank", counterparty_bank="--"),
    ]
    j = render_journal(t, CATS)
    assert "  Assets:Ewallet  1000 IDR" in j and "  Assets:Other-bank  1000 IDR" in j
    assert "Ewallet:\n" not in j and "Other-bank:\n" not in j
    assert "Ewallet:  " not in j and "Other-bank:  " not in j


def test_journal_escapes_strings():
    assert '"Toko \\"Q\\" \\\\ B" "line two"' in render_journal([ODD], CATS)


def _rledger() -> str | None:
    path = os.environ.get("RLEDGER_TEST_BINARY") or shutil.which("rledger")
    return path if path and os.access(path, os.X_OK) else None


RLEDGER = _rledger()


@pytest.mark.skipif(RLEDGER is None, reason="rledger not installed or not executable (set RLEDGER_TEST_BINARY)")
def test_journal_passes_rledger_check(tmp_path):
    assert RLEDGER is not None
    p = tmp_path / "jago.beancount"
    p.write_text(render_journal(SAMPLE + [ODD], CATS))
    check = subprocess.run([RLEDGER, "check", str(p)], capture_output=True, text=True)
    assert check.returncode == 0, check.stdout + check.stderr


def test_monthly_summary():
    s = monthly_summary(SAMPLE, {"food": "Food", "home": "Home"})
    assert s == {"Uncategorized": 120000, "Home": 75000, "Food": 45000, "Fees": 5000}


def test_pocket_account():
    assert pocket_account(None) == "assets:jago:main"
    assert pocket_account("Dana Darurat") == "assets:jago:dana-darurat"
