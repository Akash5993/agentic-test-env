"""PreToolUse guard hook: blocks destructive Bash commands before they run.

Claude Code sends the pending tool call as JSON on stdin, e.g.
  {"tool_name": "Bash", "tool_input": {"command": "docker compose down -v"}, ...}
Exit 0 = allow. Exit 2 = block; stderr is sent back to Claude as the reason.
Every decision (allowed or blocked) is written to logs/audit.log.
"""
import json
import os
import re
import sys
from datetime import datetime, timezone

# Each rule: (regex, reason). Checked against the WHOLE command, so reordered
# flags such as "docker compose down --remove-orphans -v" are still caught.
RULES = [
    (r"docker[\s-]+compose\b[^;&|]*\bdown\b[^;&|]*\s(-v|--volumes)\b",
     "docker compose down with -v/--volumes deletes the database volumes"),
    (r"docker\s+volume\s+(rm|prune)\b", "removes Docker volumes (test data)"),
    (r"docker\s+system\s+prune\b", "prunes Docker system resources"),
    (r"\brm\s+-[a-z]*r[a-z]*f|\brm\s+-[a-z]*f[a-z]*r", "recursive force delete"),
    (r"\bdrop\s+(table|schema|database)\b", "SQL DROP destroys data"),
    (r"\btruncate\b", "SQL TRUNCATE destroys data"),
]

def project_dir():
    return os.environ.get("CLAUDE_PROJECT_DIR", os.getcwd())

def audit(event):
    try:
        log_dir = os.path.join(project_dir(), "logs")
        os.makedirs(log_dir, exist_ok=True)
        with open(os.path.join(log_dir, "audit.log"), "a", encoding="utf-8") as f:
            f.write(json.dumps(event) + "\n")
    except OSError:
        pass  # never let logging failure break the hook

def main():
    data = json.load(sys.stdin)
    command = (data.get("tool_input") or {}).get("command", "")
    event = {
        "ts": datetime.now(timezone.utc).isoformat(),
        "hook": "PreToolUse",
        "session": data.get("session_id"),
        "tool": data.get("tool_name"),
        "command": command,
    }
    for pattern, reason in RULES:
        if re.search(pattern, command, re.IGNORECASE):
            event["decision"] = "BLOCKED"
            event["reason"] = reason
            audit(event)
            print(f"BLOCKED by guard hook: {reason}. "
                  "This needs a human to run it deliberately. "
                  "Suggest a non-destructive alternative (e.g. 'docker compose down' "
                  "without -v, or POST /tdaas/reset).", file=sys.stderr)
            sys.exit(2)
    event["decision"] = "allowed"
    audit(event)
    sys.exit(0)

if __name__ == "__main__":
    main()
