"""PostToolUse audit hook: logs every completed tool call to logs/audit.log."""
import json
import os
import sys
from datetime import datetime, timezone

def main():
    data = json.load(sys.stdin)
    tool_input = data.get("tool_input") or {}
    event = {
        "ts": datetime.now(timezone.utc).isoformat(),
        "hook": "PostToolUse",
        "session": data.get("session_id"),
        "tool": data.get("tool_name"),
        "command": tool_input.get("command") or tool_input.get("file_path"),
    }
    try:
        log_dir = os.path.join(os.environ.get("CLAUDE_PROJECT_DIR", os.getcwd()), "logs")
        os.makedirs(log_dir, exist_ok=True)
        with open(os.path.join(log_dir, "audit.log"), "a", encoding="utf-8") as f:
            f.write(json.dumps(event) + "\n")
    except OSError:
        pass
    sys.exit(0)

if __name__ == "__main__":
    main()
