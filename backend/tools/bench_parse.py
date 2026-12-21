"""Times the mail parser. Run it with Pyodide to see what a Python Worker spends per mail:

    pywrangler sync   # once, creates .venv-workers
    .venv-workers/pyodide-venv/bin/python tools/bench_parse.py
"""
import sys, time
from pathlib import Path
t_imp = time.perf_counter()
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
from jago.domain.parser import parse_email
from jago.domain.classify import classify, CashMode
from jago.domain.models import OwnerProfile
from jago.domain import journal
t_imp = (time.perf_counter() - t_imp) * 1000
FX = [p.read_bytes() for p in sorted((Path(__file__).resolve().parents[1] / "tests" / "fixtures").glob("*.eml"))]
BIG = FX[0].replace(b"<style>", b"<style>" + b".x{color:red;margin:0;padding:0}\n" * 600).replace(
    b"</body>", b"<table><tr><td>footer text</td></tr></table>" * 150 + b"</body>")
owner = OwnerProfile(names=["BUDI SANTOSO"], own_account_last4=["1234"])
n = 40
for raw in FX: parse_email(raw)  # warm
t0 = time.perf_counter(); txns = []
for _ in range(n):
    for i, raw in enumerate(FX):
        r = parse_email(raw, fallback_id=str(i))
        if getattr(r, "transaction", None): txns.append(r.transaction); classify(r.transaction, owner, CashMode.ASSET) if hasattr(CashMode, "ASSET") else None
t1 = time.perf_counter()
for _ in range(n): parse_email(BIG)
t2 = time.perf_counter()
print(f"import ms {t_imp:.1f}")
print(f"small mail ({len(FX[0])} B) ms/mail {(t1-t0)*1000/(n*len(FX)):.2f}")
print(f"big mail ({len(BIG)} B) ms/mail {(t2-t1)*1000/n:.2f}")
print("parsed txns", len(txns)//n)
