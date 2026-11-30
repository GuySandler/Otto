#!/usr/bin/env bash
# One-shot, idempotent installer for Otto. Safe to re-run.
#
#   ./scripts/setup.sh              # app env + deps, .env, and the GPU voice env (~7 GB)
#   ./scripts/setup.sh --no-tts     # app env only — text-only mode, tests, tools
#   ./scripts/setup.sh --cpu        # app env + a mock voice env (no torch, no GPU)
#   ./scripts/setup.sh --force      # rebuild the envs even if they look fine
#   ./scripts/setup.sh --tts-only   # only the voice env (app env assumed to exist)
#
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

PY_VERSION=3.12
APP_PY=".venv/bin/python"
TTS_PY="${OTTO_TTS_PYTHON:-tts/.venv/bin/python}"
WANT_TTS=1
CPU_ONLY=0
FORCE=0
TTS_ONLY=0

if [[ -t 1 ]]; then
  G=$'\033[32m'; Y=$'\033[33m'; R=$'\033[31m'; B=$'\033[1m'; D=$'\033[2m'; N=$'\033[0m'
else
  G=''; Y=''; R=''; B=''; D=''; N=''
fi
step() { printf "\n${B}==> %s${N}\n" "$*"; }
ok()   { printf "    ${G}ok${N}   %s\n" "$*"; }
note() { printf "    ${D}%s${N}\n" "$*"; }
fail() { printf "\n${R}error:${N} %s\n" "$*" >&2; exit 1; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-tts) WANT_TTS=0 ;;
    --cpu)    CPU_ONLY=1 ;;
    --force)  FORCE=1 ;;
    --tts-only) TTS_ONLY=1 ;;
    -h|--help) usage; exit 0 ;;
    *) fail "unknown option: $1 (try --help)" ;;
  esac
  shift
done

USE_UV=0
command -v uv >/dev/null 2>&1 && USE_UV=1

py_ok() { "$1" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)' 2>/dev/null; }

# --- 1. python ----------------------------------------------------------------
step "python"
if [[ $USE_UV == 1 ]]; then
  ok "uv $(uv --version | awk '{print $2}') will create the envs (python $PY_VERSION)"
elif PY_BIN="$(command -v python3)" && py_ok "$PY_BIN"; then
  ok "$("$PY_BIN" --version 2>&1) at $PY_BIN"
else
  fail "need uv (recommended) or python >= 3.11 on PATH.
       uv: https://docs.astral.sh/uv/getting-started/installation/"
fi

make_venv() {  # make_venv <dir> <python-exe-for-checks>
  local dir="$1"
  if [[ $FORCE == 1 && -d "$dir" ]]; then
    note "removing $dir (--force)"
    rm -rf "$dir"
  fi
  if [[ -d "$dir" ]]; then
    note "$dir exists — reusing"
  elif [[ $USE_UV == 1 ]]; then
    uv venv --python "$PY_VERSION" "$dir" >/dev/null
    ok "created $dir"
  else
    python3 -m venv "$dir"
    ok "created $dir"
  fi
}

pip_install() {  # pip_install <python> <args...>
  local py="$1"; shift
  if [[ $USE_UV == 1 ]]; then
    uv pip install --python "$py" "$@"
  else
    "$py" -m pip install --upgrade pip >/dev/null
    "$py" -m pip install "$@"
  fi
}

# --- 2. app env ---------------------------------------------------------------
if [[ $TTS_ONLY == 1 ]]; then
  step "app env (.venv) — skipped (--tts-only)"
else
  step "app env (.venv) — the server, the web UI, the tools, the tests"
  make_venv .venv
  if [[ $FORCE == 0 ]] && "$APP_PY" -c 'import fastapi, uvicorn, httpx, pytest' 2>/dev/null; then
    ok "dependencies already installed"
  else
    note "installing otto[dev] ..."
    pip_install "$APP_PY" -e ".[dev]" >/dev/null
    ok "installed"
  fi
fi

# --- 3. .env ------------------------------------------------------------------
step "config (.env)"
if [[ -f .env ]]; then
  ok ".env exists — left untouched"
else
  cp .env.example .env
  ok "created .env from .env.example"
fi
mkdir -p secrets data
ok "secrets/ and data/ exist (git-ignored, safe to write into)"
if grep -qE '^LUNAROUTE_API_KEY=.+' .env; then
  ok "LUNAROUTE_API_KEY is set"
else
  printf "    ${Y}todo${N} add your key:  ${B}LUNAROUTE_API_KEY=...${N}  in .env\n"
  note "(https://gw.lunaroute.com — without it the server runs but nothing answers)"
fi

# --- 4. voice env -------------------------------------------------------------
if [[ $WANT_TTS == 0 ]]; then
  step "voice env — skipped (--no-tts)"
  note "text-only mode: ./scripts/start.sh --text-only"
else
  if [[ $CPU_ONLY == 1 ]]; then
    step "voice env (mock only, ~50 MB — no torch, no GPU)"
    make_venv tts/.venv
    if "$TTS_PY" -c 'import fastapi, uvicorn, numpy' 2>/dev/null; then
      ok "mock dependencies already installed"
    else
      pip_install "$TTS_PY" fastapi "uvicorn[standard]" numpy >/dev/null
      ok "installed (mock mode only — drop --cpu and re-run on a CUDA box for the real voice)"
    fi
  else
    step "voice env (tts/.venv, ~7 GB — torch cu128 + chatterbox/qwen3-tts)"
    make_venv tts/.venv
    if [[ $FORCE == 0 ]] && "$TTS_PY" -c 'import torch, chatterbox' 2>/dev/null; then
      ok "dependencies already installed"
    else
      note "downloading wheels, this takes a while ..."
      pip_install "$TTS_PY" -r tts/requirements.txt >/dev/null
      ok "installed"
    fi
  fi
fi

# --- 5. next steps ------------------------------------------------------------
step "done"
./scripts/doctor.sh --quiet || true
case "$( [[ $WANT_TTS == 0 ]] && echo text || { [[ $CPU_ONLY == 1 ]] && echo mock || echo voice; } )" in
  text) START="${B}./scripts/start.sh --text-only${N}   # no voice service (install --no-tts)" ;;
  mock) START="${B}./scripts/start.sh --mock${N}        # synthetic voice (install --cpu)" ;;
  *)    START="${B}./scripts/start.sh${N}               # voice + web UI on http://127.0.0.1:8800" ;;
esac
cat <<EOF

  Next:
    $START
    ${B}./scripts/doctor.sh${N}                # re-check the environment any time
    ${B}./scripts/test.sh${N}                  # the test suite (no GPU, no API key)

  Everything else — Google/Slack, the phone app, troubleshooting: docs/SETUP.md
EOF
