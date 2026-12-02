#!/usr/bin/env bash
set -euo pipefail

_src="${BASH_SOURCE[0]}"
case "$_src" in
    */*) _src_dir="${_src%/*}" ;;
    *) _src_dir="." ;;
esac
SCRIPT_DIR="$(cd "$_src_dir" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
AUTO_DIR="${REPO_ROOT}/.auto-loop"
STOP_FILE="${AUTO_DIR}/STOP"

if [[ "${1:-}" == "--clear" ]]; then
    rm -f "$STOP_FILE"
    echo "Cleared stop sentinel: $STOP_FILE"
    exit 0
fi

mkdir -p "$AUTO_DIR"
printf 'stop requested at %s\n' "$(date -Is 2>/dev/null || date)" > "$STOP_FILE"
echo "Created stop sentinel: $STOP_FILE (active loop will exit cleanly after current iteration)."

