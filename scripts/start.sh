#!/usr/bin/env bash
# Start Otto: the local voice service (:8801) + the harness and web UI (:8800).
#
#   ./scripts/start.sh                # what most people want — Ctrl-C stops both
#   ./scripts/start.sh --text-only    # no voice service at all (fastest start)
#   ./scripts/start.sh --mock         # synthetic tone instead of a model (no GPU needed)
#   ./scripts/start.sh --no-browser   # do not open a browser
#   ./scripts/start.sh --reload       # restart the server on code changes
#   ./scripts/start.sh --host 0.0.0.0 # bind to the LAN (for the phone app)
#   ./scripts/start.sh --port 9000 --tts-port 9001   # run a second instance
#
# Ctrl-C in a terminal stops both services. From a script, send SIGTERM: bash
# ignores SIGINT for background jobs, so `kill -INT` would leave Otto running.
#
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

APP_PY=".venv/bin/python"
MOCK=0
TEXT_ONLY=0
OPEN_BROWSER=1
RELOAD=0
ARGS_HOST=""
ARGS_PORT=""
ARGS_TTS_PORT=""

# shellcheck source=load_env.sh
. ./scripts/load_env.sh
otto_load_env .env

if [[ -t 1 ]]; then
  G=$'\033[32m'; Y=$'\033[33m'; R=$'\033[31m'; B=$'\033[1m'; D=$'\033[2m'; N=$'\033[0m'
else
  G=''; Y=''; R=''; B=''; D=''; N=''
fi
say()  { printf "%s\n" "$*"; }
note() { printf "  ${D}%s${N}\n" "$*"; }
warn() { printf "  ${Y}!${N} %s\n" "$*"; }
die()  { printf "\n${R}error:${N} %s\n" "$*" >&2; exit 1; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mock)        MOCK=1 ;;
    --text-only)   TEXT_ONLY=1 ;;
    --no-browser)  OPEN_BROWSER=0 ;;
    --reload)      RELOAD=1 ;;
    --host)        ARGS_HOST="${2:?--host needs a value}"; shift ;;
    --port)        ARGS_PORT="${2:?--port needs a value}"; shift ;;
    --tts-port)    ARGS_TTS_PORT="${2:?--tts-port needs a value}"; shift ;;
    -h|--help)     awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) die "unknown option: $1 (try --help)" ;;
  esac
  shift
done

HOST="${ARGS_HOST:-${OTTO_HOST:-127.0.0.1}}"
PORT="${ARGS_PORT:-${OTTO_PORT:-8800}}"
TTS_PORT="${ARGS_TTS_PORT:-${OTTO_TTS_PORT:-8801}}"
TTS_URL="http://127.0.0.1:${TTS_PORT}"
[[ "$HOST" == "0.0.0.0" ]] && DISPLAY_HOST="$(hostname -I 2>/dev/null | awk '{print $1}')" || DISPLAY_HOST="$HOST"
DISPLAY_HOST="${DISPLAY_HOST:-$HOST}"

# --- preflight ---------------------------------------------------------------
[[ -x "$APP_PY" ]] || die "no .venv yet — run ./scripts/setup.sh first"
if ! "$APP_PY" -c 'import fastapi, uvicorn' 2>/dev/null; then
  die ".venv is missing dependencies — run ./scripts/setup.sh"
fi
if [[ -z "${LUNAROUTE_API_KEY:-}" ]]; then
  warn "LUNAROUTE_API_KEY is empty — Otto will start, but nothing will answer."
  note "add it to .env (see .env.example)"
fi

mkdir -p data/logs
TTS_LOG="data/logs/tts.log"
SERVER_LOG="data/logs/server.log"
SERVER_PID=""
TTS_PID=""
TAIL_PID=""
STARTED=0""

cleanup() {
  trap - EXIT INT TERM
  for pid in "${TAIL_PID:-}" "$SERVER_PID" "$TTS_PID"; do
    [[ -n "$pid" ]] || continue
    if kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      wait "$pid" 2>/dev/null || true
    fi
  done
  if [[ $STARTED == 1 ]]; then
    say ""
    say "stopped."
  fi
}
trap cleanup EXIT INT TERM

http_ok() { curl -fsS "$1" >/dev/null 2>&1; }
port_free() { ! (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

# --- voice -------------------------------------------------------------------
if [[ $TEXT_ONLY == 1 ]]; then
  export OTTO_TTS_ENABLED=false
  say "${B}Otto${N} — text-only (no voice service)"
else
  if [[ $MOCK == 1 ]]; then export OTTO_TTS_MOCK=1; fi

  # which python runs the voice service: the tts env, or the app env in mock mode
  TTS_RUN_PY="${OTTO_TTS_PYTHON:-tts/.venv/bin/python}"
  if [[ ! -x "$TTS_RUN_PY" ]]; then
    if [[ $MOCK == 1 && -x "$APP_PY" ]]; then
      TTS_RUN_PY="$APP_PY"
    else
      die "no voice env at $TTS_RUN_PY.
       ./scripts/setup.sh          # real GPU voice (~7 GB)
       ./scripts/setup.sh --cpu    # mock voice, no GPU
       or start without a voice: ./scripts/start.sh --text-only"
    fi
  fi
  if [[ $MOCK == 0 ]] && ! "$TTS_RUN_PY" -c 'import torch' 2>/dev/null; then
    die "$TTS_RUN_PY has no torch — the real voice needs the GPU env:
       ./scripts/setup.sh     (or use ./scripts/start.sh --mock to skip the model)"
  fi
  port_free "$TTS_PORT" || die "port $TTS_PORT is already in use (another Otto? see data/logs/tts.log)"

  export OTTO_TTS_URL="$TTS_URL" OTTO_TTS_PORT="$TTS_PORT"
  say "${B}Otto${N} — starting the voice service on $TTS_URL"
  OTTO_TTS_PYTHON="$TTS_RUN_PY" OTTO_TTS_PORT="$TTS_PORT" ./scripts/run_tts.sh >"$TTS_LOG" 2>&1 &
  TTS_PID=$!

  printf "  loading"
  ready=0
  for _ in $(seq 1 150); do
    if ! kill -0 "$TTS_PID" 2>/dev/null; then
      printf "\n"
      say "${R}the voice service died${N} — last lines of $TTS_LOG:"
      tail -15 "$TTS_LOG" | sed 's/^/    /'
      die "fix the above, or run ./scripts/start.sh --mock / --text-only"
    fi
    if http_ok "$TTS_URL/health"; then ready=1; break; fi
    printf "."
    sleep 2
  done
  printf "\n"
  if [[ $ready == 1 ]]; then
    say "  ${G}voice ready${N}  ${D}log: $TTS_LOG${N}"
  else
    warn "the voice service is not healthy after 5 minutes — carrying on anyway (check $TTS_LOG)"
  fi
fi

# --- server ------------------------------------------------------------------
port_free "$PORT" || die "port $PORT is already in use (another Otto? curl 127.0.0.1:$PORT/api/health)"
RELOAD_ARGS=()
[[ $RELOAD == 1 ]] && RELOAD_ARGS=(--reload)

say "${B}Otto${N} — server on http://$DISPLAY_HOST:$PORT  ${D}(log: $SERVER_LOG)${N}"
"$APP_PY" -m uvicorn otto.main:app \
  --host "$HOST" --port "$PORT" \
  --log-level "${OTTO_LOG_LEVEL:-info}" "${RELOAD_ARGS[@]}" >"$SERVER_LOG" 2>&1 &
SERVER_PID=$!

# wait for the server to answer, then open the browser once
for _ in $(seq 1 60); do
  http_ok "http://127.0.0.1:$PORT/api/health" && break
  kill -0 "$SERVER_PID" 2>/dev/null || die "the server exited — see $SERVER_LOG"
  sleep 1
done

if [[ $OPEN_BROWSER == 1 ]] && http_ok "http://127.0.0.1:$PORT/api/health"; then
  URL="http://$DISPLAY_HOST:$PORT"
  if command -v xdg-open >/dev/null 2>&1; then xdg-open "$URL" >/dev/null 2>&1 || true
  elif command -v open >/dev/null 2>&1; then open "$URL" >/dev/null 2>&1 || true
  fi
fi

STARTED=1
say ""
say "  ${B}${G}open${N} ${B}http://$DISPLAY_HOST:$PORT${N}   ${D}(Ctrl-C stops everything)${N}"
say ""

# tail the server log into this terminal, then keep the pair alive
tail -n +1 -f "$SERVER_LOG" 2>/dev/null &
TAIL_PID=$!

while kill -0 "$SERVER_PID" 2>/dev/null; do
  if [[ -n "$TTS_PID" ]] && ! kill -0 "$TTS_PID" 2>/dev/null; then
    say ""
    say "${R}the voice service died${N} — last lines of $TTS_LOG:"
    tail -15 "$TTS_LOG" | sed 's/^/    /'
    exit 1
  fi
  sleep 2
done

kill "$TAIL_PID" 2>/dev/null || true
