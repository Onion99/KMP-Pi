#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
ENGINE_PATH="${SCRIPT_DIR}/lib/loop_engine.py"

to_native_path() {
    local p="$1"
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -w "$p"
    else
        printf '%s' "$p"
    fi
}

find_python() {
    if command -v python3 >/dev/null 2>&1; then
        command -v python3
        return 0
    fi
    if command -v python >/dev/null 2>&1; then
        command -v python
        return 0
    fi
    echo "Error: python3 or python is required." >&2
    return 1
}

PYTHON_BIN="$(find_python)"
REPO_NATIVE="$(to_native_path "$REPO_ROOT")"
ENGINE_NATIVE="$(to_native_path "$ENGINE_PATH")"

export PYTHONUTF8=1
export PYTHONIOENCODING=utf-8

exec "$PYTHON_BIN" "$ENGINE_NATIVE" continue-next --repo-root "$REPO_NATIVE" "$@"

