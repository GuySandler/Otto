# Otto — thin wrappers around scripts/. The scripts are the source of truth
# (they also work without make); see ./scripts/*.sh --help and docs/SETUP.md.
.PHONY: help doctor env setup setup-tts setup-all tts tts-mock server dev test google-auth smoke clean android

PY      := .venv/bin/python
TTS_PY  := tts/.venv/bin/python
PYTHON_VERSION := 3.12

help:            ## show this help
	@echo "Otto — voice assistant harness"
	@echo ""
	@echo "  setup        app env + deps + .env, and the GPU voice env   (scripts/setup.sh)"
	@echo "  setup-tts    only the GPU voice env                          (scripts/setup.sh --tts-only)"
	@echo "  setup-all    same as setup"
	@echo "  dev          voice service + server/web UI  → :8800          (scripts/start.sh)"
	@echo "  server       only the server (:8800, reload)"
	@echo "  tts          only the voice service (:8801)                  (scripts/run_tts.sh)"
	@echo "  tts-mock     the voice service with a synthetic voice (no GPU)"
	@echo "  doctor       check this machine can run Otto                 (scripts/doctor.sh)"
	@echo "  test         the test suite (no GPU, no API key)"
	@echo "  smoke        end-to-end test against a running server"
	@echo "  google-auth  one-time Google OAuth for Gmail + Calendar"
	@echo "  android      build the debug APK (needs JDK 17+)"
	@echo "  clean        remove caches and build artifacts (keeps envs, data/, secrets/)"
	@echo ""
	@echo "  Everything also runs without make: ./scripts/setup.sh, ./scripts/start.sh, ..."

env:             ## create .env from .env.example if missing
	@test -f .env && echo ".env already exists — not touching it" || \
		{ cp .env.example .env; echo "created .env — add LUNAROUTE_API_KEY"; }

setup:           ## app env + deps + .env + voice env
	./scripts/setup.sh

setup-tts:       ## only the GPU voice env
	./scripts/setup.sh --tts-only

setup-all: setup

doctor:
	./scripts/doctor.sh

tts:
	./scripts/run_tts.sh

tts-mock:
	OTTO_TTS_MOCK=1 ./scripts/run_tts.sh

server:
	$(PY) -m uvicorn otto.main:app --host $${OTTO_HOST:-127.0.0.1} --port $${OTTO_PORT:-8800} --reload

dev:
	./scripts/start.sh

test:
	./scripts/test.sh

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
