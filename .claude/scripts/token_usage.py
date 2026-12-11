"""One line of token usage for the newest (or given) Claude Code session of this project."""
import glob
import json
import os
import sys

root = os.path.expanduser("~/.claude/projects/D--bank-run-simulator")
path = sys.argv[1] if len(sys.argv) > 1 else max(glob.glob(root + "/*.jsonl"), key=os.path.getmtime)

calls = {}
for file in [path] + glob.glob(path[:-6] + "/subagents/*.jsonl"):
    with open(file, encoding="utf-8", errors="ignore") as lines:
        for line in lines:
            message = json.loads(line).get("message") or {}
            if isinstance(message, dict) and message.get("usage") and message.get("id"):
                usage = message["usage"]
                if usage.get("output_tokens") or usage.get("input_tokens"):
                    calls[message["id"]] = (file == path, usage)


def context(u):
    return sum(u.get(k) or 0 for k in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"))


main = [context(u) for is_main, u in calls.values() if is_main]


def total(key):
    return sum(u.get(key) or 0 for _, u in calls.values())


print(f"session={os.path.basename(path)[:8]} calls={len(calls)} subagent_calls={len(calls) - len(main)} "
      f"first_context={main[0] if main else 0} median={sorted(main)[len(main) // 2] if main else 0} "
      f"max={max(main, default=0)} cache_read={total('cache_read_input_tokens')} "
      f"cache_write={total('cache_creation_input_tokens')} output={total('output_tokens')}")
