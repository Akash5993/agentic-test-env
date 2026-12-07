"""PreToolUse guard hook: blocks destructive commands and out-of-bounds writes BEFORE they run.

Claude Code sends the pending tool call as JSON on stdin, e.g.
  {"tool_name": "Bash", "tool_input": {"command": "docker compose down -v"}, "agent_type": "env-agent", ...}
Exit 0 = allow (permission rules still apply afterwards). Exit 2 = block; stderr goes back to Claude.
Every decision is written to logs/audit.log.

FAILS CLOSED: if this script itself errors, the call is blocked (exit 2), and settings.json
sets "onFailure": "block" so a crash or a missing python also blocks.

This is one layer of several (see docs/DESIGN.md §10.2). Like the Bash permission rules, it
matches text, so it can't see through tricks such as variables or eval. The DB roles and
the approval rules in settings.json are the other layers.
"""
import json
import os
import re
import shlex
import sys
from datetime import datetime, timezone

PROJECT = os.path.realpath(os.environ.get("CLAUDE_PROJECT_DIR", os.getcwd()))
AGENT_WRITE_DIR = os.path.join(PROJECT, "reports")   # the env-agent may only write its reports

# (regex, reason). Checked against each command segment (split on ; & | newlines).
COMMAND_RULES = [
    (r"\bdocker[\s-]+compose\b.*\bdown\b.*\s(-[a-zA-Z]*v[a-zA-Z]*|--volumes)(\s|=|$)",
     "docker compose down with -v/--volumes deletes the database volume"),
    (r"\bdocker\s+volume\s+(rm|prune)\b", "removes Docker volumes (test data)"),
    (r"\bdocker\s+system\s+prune\b", "prunes Docker system resources"),
    (r"\bRemove-Item\b(?=.*-Recurse)(?=.*-Force)", "PowerShell recursive force delete"),
]
# SQL rules apply only when the command talks to a database, so "grep truncate" is fine.
SQL_RULES = [
    (r"\bdrop\s+(table|schema|database|role)\b", "SQL DROP destroys data"),
    (r"\btruncate\b", "SQL TRUNCATE destroys data"),
]


def audit(event):
    try:
        os.makedirs(os.path.join(PROJECT, "logs"), exist_ok=True)
        with open(os.path.join(PROJECT, "logs", "audit.log"), "a", encoding="utf-8") as f:
            f.write(json.dumps(event) + "\n")
    except OSError:
        pass   # logging must never decide the outcome


def is_recursive_force_rm(segment):
    """rm with both recursive and force, in any spelling: -rf, -fr, -r -f, --recursive --force."""
    try:
        words = shlex.split(segment, posix=True)
    except ValueError:
        words = segment.split()
    if not words or os.path.basename(words[0]) != "rm":
        return False
    flags = [w for w in words[1:] if w.startswith("-")]
    short = "".join(f[1:] for f in flags if not f.startswith("--"))
    recursive = "r" in short.lower() or "--recursive" in flags
    force = "f" in short or "--force" in flags
    return recursive and force


def check_command(command):
    for segment in re.split(r"[;&|\n]+|\$\(|`", command):
        segment = segment.strip()
        if is_recursive_force_rm(segment):
            return "recursive force delete (rm -r -f)"
    for pattern, reason in COMMAND_RULES:
        if re.search(pattern, command, re.IGNORECASE):
            return reason
    if re.search(r"\bpsql\b|sql-ro\.sh|\.sql\b", command, re.IGNORECASE):
        for pattern, reason in SQL_RULES:
            if re.search(pattern, command, re.IGNORECASE):
                return reason
    return None


def inside(path, folder):
    try:
        return os.path.commonpath([os.path.realpath(path), folder]) == folder
    except ValueError:   # different drives on Windows
        return False


def check_write(path, agent):
    if not inside(path, PROJECT):
        return f"write outside the project ({path})"
    if agent == "env-agent" and not inside(path, AGENT_WRITE_DIR):
        return f"env-agent may only write under reports/ ({path})"
    return None


def main():
    data = json.load(sys.stdin)
    tool = data.get("tool_name", "")
    tool_input = data.get("tool_input") or {}
    agent = data.get("agent_type") or "main"
    target = tool_input.get("command") or tool_input.get("file_path") or tool_input.get("notebook_path") or ""

    if tool in ("Bash", "PowerShell"):
        reason = check_command(target)
    elif tool in ("Write", "Edit", "NotebookEdit"):
        reason = check_write(target, agent)
    else:
        reason = None

    audit({
        "ts": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "event": "PreToolUse",
        "session": data.get("session_id"),
        "agent": agent,
        "mode": data.get("permission_mode"),
        "tool": tool,
        "target": target,
        "decision": "BLOCKED" if reason else "passed-guard",
        **({"reason": reason} if reason else {}),
    })
    if reason:
        print(f"BLOCKED by guard hook: {reason}. Do not retry or work around this; "
              "ask the human to run it deliberately if it is really needed.", file=sys.stderr)
        sys.exit(2)
    sys.exit(0)


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:   # fail closed: an unreadable call is not allowed through
        print(f"BLOCKED: guard hook error ({e!r}); failing closed.", file=sys.stderr)
        sys.exit(2)
