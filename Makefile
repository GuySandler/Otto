# Otto — common tasks. Everything here is also runnable by hand; see docs/SETUP.md.
.PHONY: help doctor env setup setup-tts setup-all tts tts-mock server dev test google-auth smoke clean android

PY  := .venv/bin/python
TTS_PY := tts/.venv/bin/python
UV  := uv
PYTHON_VERSION := 3.12

help:
	@echo "Otto — voice assistant harness"
	@echo ""
	@echo "  make doctor       check this machine has what Otto needs (python, uv, ffmpeg, GPU)"
	@echo "  make env          create .env from .env.example if it does not exist yet"
	@echo "  make setup        app venv + deps (fast: no torch, no GPU needed)"
	@echo "  make setup-tts    GPU TTS venv (chatterbox/qwen + cu128 torch, ~7 GB)"
	@echo "  make setup-all    setup + setup-tts"
	@echo ""
	@echo "  make tts          run the local TTS service on :8801 (GPU 1)"
	@echo "  make tts-mock     run the TTS service with a synthetic voice (no GPU)"
	@echo "  make server       run the Otto server on :8800 (reload)"
	@echo "  make dev          run the TTS service and the server together"
	@echo ""
	@echo "  make test         run the test suite (no GPU / API key needed)"
	@echo "  make google-auth  one-time Google OAuth for Gmail + Calendar"
	@echo "  make smoke        end-to-end headless smoke test (needs API key)"
	@echo "  make android      build the Android debug APK (needs JDK 17+)"
	@echo "  make clean        remove caches and build artifacts (keeps venvs and data)"

doctor:
	@echo "python3:  $$(python3 --version 2>&1 || echo MISSING)  (Otto needs >= 3.11; the venvs are pinned to $(PYTHON_VERSION))"
	@if [ -x $(PY) ]; then echo "app venv: $$($(PY) --version 2>&1)  ($(PY))"; else echo "app venv: MISSING → run 'make setup'"; fi
	@if [ -x $(TTS_PY) ]; then echo "tts venv: $$($(TTS_PY) --version 2>&1)  ($(TTS_PY))"; else echo "tts venv: MISSING → run 'make setup-tts' (only needed for the local voice)"; fi
	@$(UV) --version 2>/dev/null || echo "uv:       MISSING  → https://docs.astral.sh/uv/getting-started/installation/"
	@ffmpeg -version >/dev/null 2>&1 && echo "ffmpeg:   $$(ffmpeg -version | head -1 | cut -d' ' -f1-3)" || echo "ffmpeg:   MISSING (only needed for scripts/voice_check.py)"
	@if command -v nvidia-smi >/dev/null 2>&1; then \
		echo "gpus:     $$(nvidia-smi --query-gpu=index,name --format=csv,noheader | tr '\n' ' ')"; \
	else \
		echo "gpus:     none (the local voice needs a CUDA GPU; use OTTO_TTS_ENABLED=false or 'make tts-mock')"; \
	fi
	@test -f .env && echo ".env:     present" || echo ".env:     MISSING → make env"
	@test -f .env && grep -q '^LUNAROUTE_API_KEY=.\+' .env && echo "api key:  set" || echo "api key:  LUNAROUTE_API_KEY is empty → add it to .env"

env:
	@test -f .env && echo ".env already exists — not touching it" || \
		{ cp .env.example .env && echo "created .env — now add LUNAROUTE_API_KEY (and Google/Slack if you want those tools)"; }

setup:
	@command -v $(UV) >/dev/null || { echo "uv is required: https://docs.astral.sh/uv/getting-started/installation/"; exit 1; }
	$(UV) venv --python $(PYTHON_VERSION) .venv
	$(UV) pip install --python $(PY) -e ".[dev]"
	@echo "Done. Next: make env  →  add LUNAROUTE_API_KEY  →  make dev"

setup-tts:
	@command -v $(UV) >/dev/null || { echo "uv is required: https://docs.astral.sh/uv/getting-started/installation/"; exit 1; }
	$(UV) venv --python $(PYTHON_VERSION) tts/.venv
	$(UV) pip install --python $(TTS_PY) -r tts/requirements.txt

setup-all: setup setup-tts

tts:
	./scripts/run_tts.sh

tts-mock:
	OTTO_TTS_MOCK=1 ./scripts/run_tts.sh

server:
	$(PY) -m uvicorn otto.main:app --host $${OTTO_HOST:-127.0.0.1} --port $${OTTO_PORT:-8800} --reload

dev:
	./scripts/run_all.sh

test:
	$(PY) -m pytest -q

google-auth:
	$(PY) scripts/google_auth.py

smoke:
	$(PY) scripts/smoke_test.py

android:
	cd android && ./gradlew :app:assembleDebug

clean:
	find . \( -path ./.venv -o -path ./tts/.venv -o -path ./.git \) -prune -o -name __pycache__ -type d -print0 | xargs -0 -r rm -rf
	rm -rf .pytest_cache .ruff_cache .mypy_cache build dist
	@echo "cleaned caches and build artifacts (venvs, data/ and secrets/ untouched)"
