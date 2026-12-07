"""Generate WireMock mappings from stubs/credit-scenarios.csv, then make WireMock reload.

One mapping per SSN: POST /credit-checks whose JSON body has that ssn ->
200 {ssn, decision, score, reference}, delayed by delayMs. Unknown SSNs fall through
to the static 404 UNKNOWN_SSN mapping (lower priority), so a missing scenario is loud.

Usage: python scripts/gen-stubs.py [--no-reload]
"""
import csv
import json
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CSV_FILE = ROOT / "stubs" / "credit-scenarios.csv"
OUT_DIR = ROOT / "stubs" / "wiremock" / "mappings" / "generated"
WIREMOCK_ADMIN = "http://localhost:8081/__admin"


def mapping(ssn, decision, delay_ms):
    response = {
        "status": 200,
        "headers": {"Content-Type": "application/json"},
        "jsonBody": {
            "ssn": ssn,
            "decision": decision,
            "score": 720 if decision == "APPROVED" else 540,
            "reference": "WM-" + ssn,
        },
    }
    if delay_ms > 0:
        response["fixedDelayMilliseconds"] = delay_ms
    return {
        "priority": 5,   # beats the unknown-SSN fallback (priority 10)
        "request": {
            "method": "POST",
            "urlPath": "/credit-checks",
            "bodyPatterns": [{"matchesJsonPath": f"$[?(@.ssn == '{ssn}')]"}],
        },
        "response": response,
    }


def main():
    with CSV_FILE.open(newline="") as f:
        rows = list(csv.DictReader(f))

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    for old in OUT_DIR.glob("credit-check-*.json"):   # stale SSNs must not linger
        old.unlink()
    for row in rows:
        body = mapping(row["ssn"], row["decision"], int(row["delayMs"]))
        (OUT_DIR / f"credit-check-{row['ssn']}.json").write_text(json.dumps(body, indent=2) + "\n")
    print(f"Wrote {len(rows)} mappings to {OUT_DIR.relative_to(ROOT)}")

    if "--no-reload" not in sys.argv:
        req = urllib.request.Request(WIREMOCK_ADMIN + "/mappings/reset", method="POST")
        urllib.request.urlopen(req, timeout=10).read()
        with urllib.request.urlopen(WIREMOCK_ADMIN + "/mappings", timeout=10) as r:
            total = json.load(r)["meta"]["total"]
        print(f"WireMock reloaded: {total} mappings loaded")


if __name__ == "__main__":
    main()
