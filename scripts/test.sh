#!/usr/bin/env bash
# Run the test suite. No GPU, no API key, no network needed.
#
#   ./scripts/test.sh              # whole suite
#   ./scripts/test.sh tests/test_session.py -x    # anything else goes straight to pytest
#
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

[[ -x .venv/bin/python ]] || {
  echo "no .venv yet — run ./scripts/setup.sh first" >&2
  exit 1
}
exec .venv/bin/python -m pytest -q "$@"
