#!/usr/bin/env bash
# Otto preflight: what this machine has, what is missing. Installs nothing.
#
#   ./scripts/doctor.sh          # human output, exit 1 if a hard requirement is missing
#   ./scripts/doctor.sh --quiet  # only the problems
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

ROOT="$(pwd)"
APP_PY=".venv/bin/python"
TTS_PY="${OTTO_TTS_PYTHON:-tts/.venv/bin/python}"
QUIET=0
case "${1:-}" in
  --quiet) QUIET=1 ;;
  -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
  "") ;;
  *) echo "unknown option: $1 (try --help)" >&2; exit 2 ;;
esac

# .env first, so the port/key checks look at the values Otto will actually use
# shellcheck source=load_env.sh
. ./scripts/load_env.sh
otto_load_env .env

if [[ -t 1 ]]; then
  G=$'\033[32m'; R=$'\033[31m'; Y=$'\033[33m'; D=$'\033[2m'; N=$'\033[0m'
else
  G=''; R=''; Y=''; D=''; N=''
fi

ok()   { [[ $QUIET == 1 ]] || printf "  ${G}ok${N}    %s\n" "$*"; }
warn() { printf "  ${Y}warn${N}  %s\n" "$*"; }
bad()  { printf "  ${R}MISSING${N} %s\n" "$*"; HARD=$((HARD + 1)); }
HARD=0

# --- python -----------------------------------------------------------------
PY_BIN="$(command -v python3 || true)"
if [[ -n "$PY_BIN" ]]; then
  PY_VER="$("$PY_BIN" -c 'import sys; print("%d.%d.%d" % sys.version_info[:3])' 2>/dev/null || echo 0.0.0)"
  if "$PY_BIN" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)' 2>/dev/null; then
    ok "python3 $PY_VER ($PY_BIN)"
  else
    warn "python3 $PY_VER is too old — Otto needs >= 3.11 (3.12 recommended)"
  fi
else
  warn "no python3 on PATH (uv can still download one)"
fi

# --- toolchain --------------------------------------------------------------
if command -v uv >/dev/null 2>&1; then
  ok "uv $(uv --version 2>/dev/null | awk '{print $2}')"
elif [[ -x "$APP_PY" ]]; then
  ok "no uv (not needed — .venv already exists)"
else
  warn "no uv and no .venv — ./scripts/setup.sh falls back to python -m venv + pip"
fi

if ffmpeg -version >/dev/null 2>&1; then
  ok "ffmpeg ($(ffmpeg -version | head -1 | cut -d' ' -f3)) ${D}— only used by scripts/voice_check.py${N}"
else
  warn "no ffmpeg ${D}— optional, only scripts/voice_check.py needs it${N}"
fi

# --- envs -------------------------------------------------------------------
if [[ -x "$APP_PY" ]]; then
  if "$APP_PY" -c 'import fastapi, uvicorn, httpx' 2>/dev/null; then
    ok "app env (.venv) has the dependencies"
  else
    bad "app env (.venv) is missing dependencies → ./scripts/setup.sh"
  fi
else
  bad "app env (.venv) does not exist → ./scripts/setup.sh"
fi

VOICE=none
if [[ -x "$TTS_PY" ]]; then
  VOICE=mock
  ok "voice env ($TTS_PY)"
  if "$TTS_PY" -c 'import torch, sys; sys.exit(0 if torch.cuda.is_available() else 1)' 2>/dev/null; then
    VOICE=voice
    ok "torch sees a CUDA GPU ($("$TTS_PY" -c 'import torch; print(torch.cuda.get_device_name(0))' 2>/dev/null))"
  elif "$TTS_PY" -c 'import torch' 2>/dev/null; then
    warn "torch is installed but sees no CUDA GPU → run the voice in mock mode: ./scripts/start.sh --mock"
  else
    warn "this env has no torch (mock voice only) → ./scripts/start.sh --mock, or ./scripts/setup.sh for the real voice"
  fi
else
  warn "no voice env ($TTS_PY) → text-only only: ./scripts/start.sh --text-only (or ./scripts/setup.sh --cpu)"
fi

# --- config -----------------------------------------------------------------
if [[ -f .env ]]; then
  ok ".env present"
  if grep -qE '^LUNAROUTE_API_KEY=.+' .env; then
    ok "LUNAROUTE_API_KEY is set"
  else
    warn "LUNAROUTE_API_KEY is empty in .env → the server starts but nothing will answer"
  fi
else
  warn "no .env → ./scripts/setup.sh creates one from .env.example"
fi

if [[ -f secrets/google_client.json ]] || ls secrets/client_secret*.json >/dev/null 2>&1; then
  ok "Google OAuth client found in secrets/ ${D}— optional, for Gmail/Calendar${N}"
else
  [[ $QUIET == 1 ]] || printf "  ${D}--${N}    no Google OAuth client ${D}(optional — docs/AUTH.md)${N}\n"
fi

# --- ports ------------------------------------------------------------------
port_busy() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null && { exec 3>&-; return 0; } || return 1; }
for p in "${OTTO_PORT:-8800}" "${OTTO_TTS_PORT:-8801}"; do
  if port_busy "$p"; then
    warn "port $p is busy — Otto already running? ${D}(curl 127.0.0.1:$p/api/health)${N}"
  else
    ok "port $p free"
  fi
done

# --- verdict ----------------------------------------------------------------
echo
if [[ "$HARD" -eq 0 ]]; then
  case "$VOICE" in
    voice) [[ $QUIET == 1 ]] || printf "Ready. Start it with ${G}./scripts/start.sh${N} (or ${G}make dev${N}).\n" ;;
    mock)  [[ $QUIET == 1 ]] || printf "Ready for a mock voice: ${G}./scripts/start.sh --mock${N} ${D}(or ./scripts/setup.sh for the real voice)${N}\n" ;;
    none)  [[ $QUIET == 1 ]] || printf "Ready for text-only: ${G}./scripts/start.sh --text-only${N} ${D}(or ./scripts/setup.sh --cpu for a mock voice)${N}\n" ;;
  esac
  exit 0
fi
printf "%d blocking problem(s) above. ${G}./scripts/setup.sh${N} fixes the usual ones.\n" "$HARD"
exit 1
