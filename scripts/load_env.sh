#!/usr/bin/env bash
# Shared by run_all.sh / run_tts.sh: load .env WITHOUT overriding variables that
# are already set in the environment, so `OTTO_HOST=0.0.0.0 ./scripts/run_all.sh`
# means what it says. (otto/settings.py behaves the same way.)

otto_load_env() {
  local file="${1:-.env}" line key value
  [[ -f "$file" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
    key="${line%%=*}"
    value="${line#*=}"
    key="${key//[[:space:]]/}"
    [[ "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || continue
    [[ -n "${!key+x}" ]] && continue      # caller already set it → keep theirs
    value="${value#"${value%%[![:space:]]*}"}"   # ltrim
    value="${value%"${value##*[![:space:]]}"}"   # rtrim
    value="${value%\"}"; value="${value#\"}"
    value="${value%\'}"; value="${value#\'}"
    export "$key=$value"
  done < "$file"
}
