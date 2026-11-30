#!/usr/bin/env bash
# Kept for muscle memory: this is now ./scripts/start.sh.
#   ./scripts/run_all.sh [--mock|--text-only|--no-browser|--reload|--host H|--port P]
set -euo pipefail
exec "$(dirname "${BASH_SOURCE[0]}")/start.sh" "$@"
