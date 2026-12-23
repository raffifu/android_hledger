from datetime import datetime, timezone

import pytest
from conftest import fixture

from jago.domain.models import Direction, Method
from jago.domain.parser import (
    Outcome,
    account_number,
    dkim_passes,
    parse_amount,
    parse_email,
    parse_jakarta_datetime,
    split_account,
    strip_merchant_id,
)


def utc(*a):
    return datetime(*a, tzinfo=timezone.utc)


@pytest.mark.parametrize(
    "name, method, direction, amount",
    [
        ("qris", Method.QRIS, Direction.OUT, 45000),
        ("qris_named", Method.QRIS, Direction.OUT, 55500),
        ("transfer_external", Method.TRANSFER, Direction.OUT, 150000),
        ("transfer_own", Method.TRANSFER, Direction.OUT, 300000),
        ("partner", Method.PARTNER, Direction.OUT, 23750),
        ("topup", Method.TOPUP, Direction.OUT, 10000),
        ("cashout", Method.CASHOUT, Direction.OUT, 300000),
        ("card", Method.CARD, Direction.OUT, 349000),
        ("fee", Method.FEE, Direction.OUT, 5000),
        ("incoming_transfer", Method.INCOMING, Direction.IN, 500000),
        ("incoming_ewallet", Method.INCOMING, Direction.IN, 250000),
        ("sadaqah", Method.SADAQAH, Direction.OUT, 50000),
    ],
)
def test_transaction_mails(name, method, direction, amount):
    r = parse_email(fixture(name))
    assert r.outcome == Outcome.TRANSACTION, r.reason
    t = r.transaction
    assert (t.method, t.direction, t.amount_idr) == (method, direction, amount)
    assert t.occurred_at.tzinfo is not None


def test_qris_details():
    t = parse_email(fixture("qris")).transaction
    assert t.counterparty == "WARUNG CONTOH JAYA"  # merchant id stripped
    assert t.occurred_at == utc(2026, 12, 6, 11, 45)  # 18:45 WIB
    assert t.local_date == "2026-12-06"


@pytest.mark.parametrize(
    "name, source, pocket",
    [
        ("qris", "100000001234", None),  # newer QRIS mails: a bare pocket number
        ("qris_named", "100000005678", "SDC"),  # older ones: "SDC • number"
        ("transfer_external", "100000001234", "Main"),
        ("partner", "100000001234", "Main"),
        ("topup", "100000001234", None),
        ("incoming_transfer", "100000001234", "Main"),  # money in: the "To" row is the owner's pocket
        ("sadaqah", "100000001234", "Main"),
        ("cashout", None, None),
        ("card", None, None),
        ("fee", None, None),
        ("incoming_ewallet", None, None),
    ],
)
def test_source_pocket(name, source, pocket):
    t = parse_email(fixture(name)).transaction
    assert (t.source_account, t.pocket) == (source, pocket)


def test_qris_named_details():
    t = parse_email(fixture("qris_named")).transaction
    assert t.counterparty == "KEDAI CONTOH & DIMSUM"
    assert t.own_account_last4 == "5678"


def test_account_number():
    assert account_number("SDC • 100000005678") == "100000005678"
    assert account_number("100000001234") == "100000001234"
    assert account_number("Pocket 2025 • 100000001234") == "100000001234"  # digits in the name don't count
    assert account_number("Main") is None
    assert account_number("12345") is None
    assert account_number(None) is None


def test_transfer_keeps_only_last4():
    t = parse_email(fixture("transfer_external")).transaction
    assert (t.counterparty, t.counterparty_bank, t.account_last4) == ("SITI RAHAYU", "BCA", "5678")
    assert t.pocket == "Main"
    assert "2000005678" not in repr(t)  # never the other side's full number


def test_card_uses_date_header():
    t = parse_email(fixture("card")).transaction
    assert t.date_from_header


def test_fee_names_merchant():
    t = parse_email(fixture("fee")).transaction
    assert t.counterparty == "Insufficient funds fee (EXAMPLE STREAMING)"


def test_incoming_from_ewallet():
    t = parse_email(fixture("incoming_ewallet")).transaction
    assert t.partner == "GoPay"


def test_sadaqah():
    t = parse_email(fixture("sadaqah")).transaction
    assert (t.counterparty, t.pocket) == ("Contoh Foundation", "Main")


@pytest.mark.parametrize(
    "name, outcome",
    [
        ("contact_added", Outcome.SKIPPED),
        ("unknown_with_amount", Outcome.NEEDS_REVIEW),
        ("missing_amount", Outcome.NEEDS_REVIEW),
        ("spoofed_sender", Outcome.REJECTED),
        ("no_dkim", Outcome.REJECTED),
    ],
)
def test_non_transactions(name, outcome):
    assert parse_email(fixture(name)).outcome == outcome


def test_dkim_ignores_headers_not_from_google():
    assert not dkim_passes(["evil.example; dkim=pass header.i=@jago.com"])
    assert not dkim_passes(["mx.google.com; dkim=pass header.i=@notjago.com"])
    assert not dkim_passes(["mx.google.com; dkim=pass header.i=@jago.com.evil.example"])
    assert dkim_passes(["mx.google.com;\r\n  dkim=pass header.i=@jago.com header.s=x"])


@pytest.mark.parametrize(
    "text, value",
    [("Rp 1.000", 1000), ("Rp1.250.000", 1250000), ("Rp Rp5.000", 5000), ("Rp 10.000,00", 10000), (None, None), ("abc", None)],
)
def test_parse_amount(text, value):
    assert parse_amount(text) == value


def test_parse_dates():
    assert parse_jakarta_datetime("06 December 2026, 18:45 WIB") == utc(2026, 12, 6, 11, 45)
    assert parse_jakarta_datetime("6 Desember 2026 08.05") == utc(2026, 12, 6, 1, 5)
    assert parse_jakarta_datetime("garbage") is None


def test_helpers():
    assert split_account("SITI RAHAYU BCA • 1234567890") == ("SITI RAHAYU", "BCA", "7890")
    assert strip_merchant_id("WARUNG CONTOH JAYA 93600123456789") == "WARUNG CONTOH JAYA"
