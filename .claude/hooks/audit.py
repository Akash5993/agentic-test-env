"""Audit hook: records what happened to every tool call in logs/audit.log (JSON lines).

Registered for three events (see .claude/settings.json):
  PostToolUse        -> outcome "ok"                     (the call ran and succeeded)
  PostToolUseFailure -> outcome "FAILED" + exit code     (the call ran and failed)
  PermissionRequest  -> outcome "approval-requested"     (a human was asked to approve)
Together with guard.py's PreToolUse lines, each call leaves: attempt -> (approval) -> outcome.
A call with "approval-requested" and no outcome was denied by the human (Claude Code has no
event for a dialog denial). A call blocked by a deny rule has an attempt line and nothing else.
"""
import json
import os
import re
import sys
from datetime import datetime, timezone

OUTCOME = {"PostToolUse": "ok", "PostToolUseFailure": "FAILED", "PermissionRequest": "approval-requested"}


def main():
    data = json.load(sys.stdin)
    event_name = data.get("hook_event_name", "")
    tool_input = data.get("tool_input") or {}
    event = {
        "ts": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "event": event_name,
        "session": data.get("session_id"),
        "agent": data.get("agent_type") or "main",
        "mode": data.get("permission_mode"),
        "tool": data.get("tool_name"),
        "target": tool_input.get("command") or tool_input.get("file_path") or tool_input.get("notebook_path"),
        "outcome": OUTCOME.get(event_name, event_name),
    }
    if "duration_ms" in data:
        event["duration_ms"] = data["duration_ms"]
    if event_name == "PostToolUseFailure":
        error = str(data.get("error") or "")
        code = re.match(r"Exit code (\d+)", error)
        if code:
            event["exit_code"] = int(code.group(1))
        event["error"] = error.splitlines()[0][:200] if error else ""
    try:
        log_dir = os.path.join(os.environ.get("CLAUDE_PROJECT_DIR", os.getcwd()), "logs")
        os.makedirs(log_dir, exist_ok=True)
        with open(os.path.join(log_dir, "audit.log"), "a", encoding="utf-8") as f:
            f.write(json.dumps(event) + "\n")
    except OSError:
        pass
    sys.exit(0)   # auditing never blocks


if __name__ == "__main__":
    main()
