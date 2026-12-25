#!/data/data/com.termux/files/usr/bin/bash
# Hosting Deployer Termux bootstrap. Runs only after explicit user action.
set -Eeuo pipefail
umask 077
BASE="$HOME/.hosting-deployer"
PROJECT="$BASE/project"
LOG="$BASE/server.log"
PIDFILE="$BASE/server.pid"
PORT="8765"
BUILD_TIMEOUT=900
mkdir -p "$BASE"

emit() { printf 'HD_STATUS|%s|%s\n' "$1" "${2:-}"; }
fail() { emit ERROR "$1"; exit "${2:-1}"; }

if [[ "${1:-}" == "--stop" ]]; then
  if [[ -f "$PIDFILE" ]]; then
    oldpid="$(cat "$PIDFILE" 2>/dev/null || true)"
    if [[ "$oldpid" =~ ^[0-9]+$ ]] && kill -0 "$oldpid" 2>/dev/null; then kill "$oldpid" 2>/dev/null || true; fi
    rm -f "$PIDFILE"
  fi
  emit STOPPED "Server stop requested"
  exit 0
fi

REPO="${1:-}"
[[ "$REPO" =~ ^https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(\.git)?/?$ ]] || fail "Invalid GitHub HTTPS repository URL"
for bin in git bash; do command -v "$bin" >/dev/null 2>&1 || fail "Missing required command: $bin (install it in Termux)"; done
export CI=1 GIT_TERMINAL_PROMPT=0 GIT_ASKPASS=/bin/false
export npm_config_yes=true npm_config_audit=false npm_config_fund=false
export PIP_NO_INPUT=1 PIP_DISABLE_PIP_VERSION_CHECK=1 DEBIAN_FRONTEND=noninteractive
export PORT HOST=127.0.0.1

# Global watchdog bounds clone + dependency installation + server startup.
watchdog_parent=$$
(sleep "$BUILD_TIMEOUT"; kill -TERM "$watchdog_parent" 2>/dev/null || true) >/dev/null 2>&1 &
watchdog=$!
cleanup_watchdog() { kill "$watchdog" 2>/dev/null || true; }
trap cleanup_watchdog EXIT

rm -rf "$PROJECT.tmp"
if ! git clone --depth 1 -- "$REPO" "$PROJECT.tmp"; then fail "Git clone failed; check URL, network, or repository access"; fi
rm -rf "$PROJECT"
mv "$PROJECT.tmp" "$PROJECT"
cd "$PROJECT"

if [[ -f package.json ]]; then
  command -v node >/dev/null 2>&1 || fail "Node.js missing in Termux; install nodejs"
  command -v npm >/dev/null 2>&1 || fail "npm missing in Termux; install nodejs"
  if [[ -f package-lock.json ]]; then
    if ! npm ci --no-audit --no-fund --ignore-scripts=false; then
      echo "Known recovery: npm ci failed; retrying once with npm install" >&2
      npm install --no-audit --no-fund --ignore-scripts=false || fail "npm dependency installation failed after 2 bounded attempts"
    fi
  elif [[ -f yarn.lock ]] && command -v yarn >/dev/null 2>&1; then
    yarn install --non-interactive || fail "Yarn dependency installation failed"
  else
    npm install --no-audit --no-fund --ignore-scripts=false || fail "npm dependency installation failed"
  fi
  if node -e "process.exit(require('./package.json').scripts?.start ? 0 : 1)"; then
    SERVER_CMD=(npm start)
  else
    entry="$(node -e "const p=require('./package.json');process.stdout.write(p.main||'')" 2>/dev/null || true)"
    [[ -n "$entry" && -f "$entry" ]] || { for candidate in index.js server.js app.js main.js; do if [[ -f "$candidate" ]]; then entry="$candidate"; break; fi; done; }
    [[ -n "$entry" && -f "$entry" ]] || fail "No npm start script or Node entry file found"
    SERVER_CMD=(node "$entry")
  fi
elif [[ -f requirements.txt || -f pyproject.toml ]]; then
  command -v python >/dev/null 2>&1 || fail "Python missing in Termux; install python"
  if [[ -f requirements.txt ]]; then
    if ! python -m pip install --disable-pip-version-check --no-input -r requirements.txt; then
      echo "Known recovery: pip install failed; retrying once preferring binary wheels" >&2
      python -m pip install --disable-pip-version-check --no-input --prefer-binary -r requirements.txt || fail "Python dependency installation failed after 2 bounded attempts"
    fi
  else
    python -m pip install --disable-pip-version-check --no-input . || fail "Python project installation failed"
  fi
  appfile=""
  for candidate in app.py main.py server.py; do if [[ -f "$candidate" ]]; then appfile="$candidate"; break; fi; done
  [[ -n "$appfile" ]] || fail "Python dependencies installed, but no supported app.py/main.py/server.py entry was found"
  if python -c "import flask" >/dev/null 2>&1; then
    SERVER_CMD=(python -m flask --app "$appfile" run --host 127.0.0.1 --port "$PORT")
  else
    SERVER_CMD=(python "$appfile")
  fi
else
  fail "Unsupported repository: expected package.json, requirements.txt, or pyproject.toml"
fi

# Replace any previous server from this engine only.
if [[ -f "$PIDFILE" ]]; then
  oldpid="$(cat "$PIDFILE" 2>/dev/null || true)"
  if [[ "$oldpid" =~ ^[0-9]+$ ]] && kill -0 "$oldpid" 2>/dev/null; then kill "$oldpid" 2>/dev/null || true; fi
fi
: > "$LOG"
( cd "$PROJECT" && nohup env PORT="$PORT" HOST=127.0.0.1 BIND=127.0.0.1 "${SERVER_CMD[@]}" >>"$LOG" 2>&1 </dev/null & echo $! > "$PIDFILE" )
server_pid="$(cat "$PIDFILE" 2>/dev/null || true)"
[[ "$server_pid" =~ ^[0-9]+$ ]] || fail "Could not start server process"

# Wait up to 45 seconds for localhost. No interactive prompt polling.
ready=0
for _ in $(seq 1 45); do
  if ! kill -0 "$server_pid" 2>/dev/null; then break; fi
  if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") >/dev/null 2>&1; then ready=1; break; fi
  sleep 1
done
if [[ "$ready" -eq 1 ]]; then
  cleanup_watchdog
  trap - EXIT
  emit READY "http://127.0.0.1:$PORT"
  exit 0
fi
kill "$server_pid" 2>/dev/null || true
rm -f "$PIDFILE"
fail "Server did not open port $PORT within 45 seconds; check project port configuration and server.log"
