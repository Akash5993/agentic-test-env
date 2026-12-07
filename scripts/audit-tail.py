"""Show the end of logs/audit.log as a readable table.

Usage: python scripts/audit-tail.py [N] [--agent env-agent] [--session ID]
"""
import argparse
import json
from pathlib import Path

LOG = Path(__file__).resolve().parent.parent / "logs" / "audit.log"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("n", nargs="?", type=int, default=30)
    p.add_argument("--agent")
    p.add_argument("--session")
    args = p.parse_args()

    rows = []
    for line in LOG.read_text(encoding="utf-8").splitlines():
        try:
            e = json.loads(line)
        except json.JSONDecodeError:
            continue
        if "event" not in e:          # entries written by the first (pre-Phase 5) hook version
            continue
        if args.agent and e.get("agent") != args.agent:
            continue
        if args.session and e.get("session") != args.session:
            continue
        rows.append(e)

    for e in rows[-args.n:]:
        result = e.get("decision") or e.get("outcome") or ""
        if "exit_code" in e:
            result += f" (exit {e['exit_code']})"
        if "reason" in e:
            result += f": {e['reason']}"
        target = (e.get("target") or "").replace("\n", " ")
        print(f"{e['ts'][11:19]}  {e.get('agent', ''):<9} {e['event']:<18} {e.get('tool', ''):<10} "
              f"{result:<40} {target[:90]}")


if __name__ == "__main__":
    main()
