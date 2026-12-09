#!/usr/bin/env bash
# Preflight checks before starting a milestone of the Bank Run Simulator.
# Usage: bash .claude/skills/start-milestone/scripts/preflight.sh
# Prints one line per check: OK / WARN / FAIL, and exits 1 if any FAIL.

cd "$(git rev-parse --show-toplevel 2>/dev/null || pwd)" || exit 1

fails=0
ok()   { printf 'OK    %s\n' "$1"; }
warn() { printf 'WARN  %s\n' "$1"; }
fail() { printf 'FAIL  %s\n' "$1"; fails=$((fails+1)); }

# 1. Disk space (C: was full once; D: hosts repo, JDK, caches)
free_mb() { powershell.exe -NoProfile -Command "[math]::Floor((Get-PSDrive $1).Free/1MB)" 2>/dev/null | tr -d '\r'; }
c=$(free_mb C); d=$(free_mb D)
if [ -n "$c" ]; then
  if   [ "$c" -lt 1024 ]; then fail "C: free ${c}MB (<1GB) - free space before building"
  elif [ "$c" -lt 5120 ]; then warn "C: free ${c}MB (<5GB)"
  else ok "C: free ${c}MB"; fi
fi
if [ -n "$d" ]; then
  if [ "$d" -lt 5120 ]; then fail "D: free ${d}MB (<5GB)"; else ok "D: free ${d}MB"; fi
fi

# 2. JDK 21
if /d/Tools/jdk-21/bin/java -version 2>&1 | grep -q '"21'; then ok "JDK 21 at D:/Tools/jdk-21"
else fail "JDK 21 missing at D:/Tools/jdk-21"; fi

# 3. Node / npm
if node -v >/dev/null 2>&1; then ok "node $(node -v), npm $(npm -v 2>/dev/null)"; else fail "node not found"; fi

# 4. Docker daemon
if docker info --format '{{.ServerVersion}}' >/dev/null 2>&1; then ok "Docker $(docker info --format '{{.ServerVersion}}')"
else fail "Docker daemon not running - start Docker Desktop"; fi

# 5. DB host port (compose default 5433)
port="${POSTGRES_PORT:-5433}"
owner=$(docker ps --format '{{.Names}} {{.Ports}}' 2>/dev/null | grep -E "[:.]${port}->" | awk '{print $1}' | head -1)
if [ -z "$owner" ]; then
  if netstat -ano 2>/dev/null | grep -qE "[:.]${port} .*LISTENING"; then fail "port ${port} used by a non-Docker process"
  else ok "port ${port} free (compose Postgres not running)"; fi
elif [ "$owner" = "bankrun-postgres-1" ]; then ok "port ${port}: bankrun Postgres already running"
else fail "port ${port} taken by container '${owner}' - set POSTGRES_PORT"; fi

# 6. Git state
branch=$(git branch --show-current 2>/dev/null)
if [ -z "$(git status --porcelain 2>/dev/null)" ]; then ok "git clean on '${branch}'"
else warn "git has uncommitted changes on '${branch}' ($(git status --porcelain | wc -l) files)"; fi
if git remote get-url origin >/dev/null 2>&1; then ok "remote origin: $(git remote get-url origin)"
else warn "no git remote - CI cannot run until the repo is pushed to GitHub"; fi

# 7. Next milestone from STATUS.md
next=$(grep -E '^\| M[0-9]+ ' docs/milestones/STATUS.md 2>/dev/null | awk -F'|' '$4 !~ /done/ {gsub(/ /,"",$2); n=$3; gsub(/^ +| +$/,"",n); print $2" - "n" ("$4")"; exit}')
if [ -n "$next" ]; then ok "next milestone: ${next}"; else warn "no pending milestone in STATUS.md"; fi

echo "----"
if [ "$fails" -gt 0 ]; then echo "PREFLIGHT FAILED ($fails)"; exit 1; else echo "PREFLIGHT OK"; fi
