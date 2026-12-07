"""Prove the stub answers match the data: call the credit-check stub for EVERY row in
stubs/credit-scenarios.csv and compare decision and delay. Exit code 1 on any mismatch.

Works against any credit-check stub: WireMock (default) or RIT (--url http://localhost:8089).
Delayed rows are checked in parallel, so a few 5-second scenarios don't add up.
"""
import argparse
import csv
import json
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

CSV_FILE = Path(__file__).resolve().parent.parent / "stubs" / "credit-scenarios.csv"


def check(url, row):
    ssn, want, delay = row["ssn"], row["decision"], int(row["delayMs"])
    body = json.dumps({"ssn": ssn, "amount": 1000}).encode()
    req = urllib.request.Request(url + "/credit-checks", data=body,
                                 headers={"Content-Type": "application/json"}, method="POST")
    start = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=delay / 1000 + 5) as r:
            got = json.load(r).get("decision")
    except (urllib.error.URLError, TimeoutError) as e:
        return f"{ssn}: request failed: {e}"
    elapsed_ms = (time.monotonic() - start) * 1000
    if got != want:
        return f"{ssn}: expected {want}, stub said {got}"
    if elapsed_ms < delay:
        return f"{ssn}: expected delay >= {delay} ms, took {elapsed_ms:.0f} ms"
    return None


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--url", default="http://localhost:8081")
    url = p.parse_args().url

    with CSV_FILE.open(newline="") as f:
        rows = list(csv.DictReader(f))
    with ThreadPoolExecutor(max_workers=8) as pool:
        problems = [m for m in pool.map(lambda r: check(url, r), rows) if m]

    delayed = sum(1 for r in rows if int(r["delayMs"]) > 0)
    print(f"Checked {len(rows)} scenarios against {url} ({delayed} delayed): "
          f"{len(rows) - len(problems)} match, {len(problems)} mismatch")
    for m in problems:
        print("  MISMATCH", m)
    raise SystemExit(1 if problems else 0)


if __name__ == "__main__":
    main()
