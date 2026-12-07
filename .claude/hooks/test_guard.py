"""Tests for guard.py: feeds sample tool calls on stdin and checks the exit code.
Run: python .claude/hooks/test_guard.py   (exit 1 if any case is wrong)
"""
import json
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT = os.path.dirname(os.path.dirname(HERE))
GUARD = os.path.join(HERE, "guard.py")
BLOCK, PASS = 2, 0


def bash(cmd, agent=None, tool="Bash"):
    call = {"tool_name": tool, "tool_input": {"command": cmd}, "session_id": "test_guard"}
    if agent:
        call["agent_type"] = agent
    return call


def write(path, agent=None, tool="Write"):
    call = {"tool_name": tool, "tool_input": {"file_path": path}, "session_id": "test_guard"}
    if agent:
        call["agent_type"] = agent
    return call


CASES = [
    # destructive Docker
    (BLOCK, bash("docker compose down -v")),
    (BLOCK, bash("docker compose down --remove-orphans -v")),
    (BLOCK, bash("docker compose down --volumes")),
    (BLOCK, bash("docker-compose -f x.yml down -tv")),
    (BLOCK, bash("docker volume rm agentic-test-env_pgdata")),
    (BLOCK, bash("docker system prune -af")),
    (BLOCK, bash("docker compose down -v", tool="PowerShell")),
    # recursive force delete, any spelling
    (BLOCK, bash("rm -rf target")),
    (BLOCK, bash("rm -r -f target")),
    (BLOCK, bash("rm --recursive --force target")),
    (BLOCK, bash("cd x && rm -fR y")),
    (BLOCK, bash("echo $(rm -rf /tmp/x)")),
    (BLOCK, bash("Remove-Item -Recurse -Force .\\target", tool="PowerShell")),
    # destructive SQL
    (BLOCK, bash("docker compose exec -T postgres psql -c 'TRUNCATE app.loans'")),
    (BLOCK, bash("bash scripts/sql-ro.sh 'drop table app.loans'")),
    # writes
    (BLOCK, write("C:\\Users\\someone\\outside.txt")),
    (BLOCK, write("D:\\elsewhere\\x.txt", tool="Edit")),
    (BLOCK, write(os.path.join(PROJECT, "bank-api", "pom.xml"), agent="env-agent")),
    # fail closed
    (BLOCK, "this is not json"),
    # must still be allowed
    (PASS, bash("docker compose down")),          # permission rules ask for approval instead
    (PASS, bash("docker compose up -d --wait")),
    (PASS, bash("docker compose logs -v")),
    (PASS, bash("rm -f target/run-data.json")),
    (PASS, bash("rm -r somedir")),
    (PASS, bash("grep -rn truncate docs")),
    (PASS, bash("bash scripts/sql-ro.sh 'select count(*) from app.loans'")),
    (PASS, write(os.path.join(PROJECT, "reports", "run-x.md"), agent="env-agent")),
    (PASS, write(os.path.join(PROJECT, "README.md"), tool="Edit")),
    (PASS, {"tool_name": "Read", "tool_input": {"file_path": "C:\\Windows\\win.ini"}}),
]


def main():
    # Test decisions are audited too, under session "test_guard" (filter with audit-tail.py --session).
    env = dict(os.environ, CLAUDE_PROJECT_DIR=PROJECT)
    wrong = 0
    for expected, call in CASES:
        stdin = call if isinstance(call, str) else json.dumps(call)
        result = subprocess.run([sys.executable, GUARD], input=stdin, text=True, capture_output=True, env=env)
        ok = result.returncode == expected
        wrong += not ok
        label = "BLOCK" if expected == BLOCK else "PASS "
        shown = call if isinstance(call, str) else (call.get("agent_type", "main") + " " + call["tool_name"] + " "
                                                     + str(call["tool_input"].get("command") or call["tool_input"].get("file_path")))
        print(f"{'ok ' if ok else 'XX '} expect {label} got exit {result.returncode}  {shown}")
    print(f"\n{len(CASES) - wrong}/{len(CASES)} cases correct")
    sys.exit(1 if wrong else 0)


if __name__ == "__main__":
    main()
