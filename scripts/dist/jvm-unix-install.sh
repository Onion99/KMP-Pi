#!/usr/bin/env sh
set -eu

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
INSTALL_DIR="${PIK_INSTALL_DIR:-$HOME/.pik/bin}"
CLI_ROOT="${PIK_CLI_ROOT:-$HOME/.pik/cli}"
NO_MODIFY_PATH="${PIK_NO_MODIFY_PATH:-0}"

for arg in "$@"; do
  case "$arg" in
    --no-modify-path)
      NO_MODIFY_PATH=1
      ;;
    --dir=*)
      INSTALL_DIR="${arg#--dir=}"
      ;;
    -h|--help)
      cat <<'EOF'
Install portable JVM Pik CLI (requires JDK/JRE 17+) and configure PATH.

Usage:
  ./install.sh [--dir=<path>] [--no-modify-path]

Environment variables:
  PIK_INSTALL_DIR      Destination bin directory (default: $HOME/.pik/bin)
  PIK_CLI_ROOT         Destination lib storage root (default: $HOME/.pik/cli)
  PIK_NO_MODIFY_PATH   Set to 1 to skip modifying shell profile files
EOF
      exit 0
      ;;
    *)
      printf 'Unknown option: %s\n' "$arg" >&2
      exit 2
      ;;
  esac
done

SRC_LIB="$SCRIPT_DIR/lib"
if [ ! -d "$SRC_LIB" ]; then
  printf 'Error: JVM lib directory not found next to install.sh (%s)\n' "$SRC_LIB" >&2
  exit 1
fi

RELEASE_NAME="$(basename "$SCRIPT_DIR")"
RELEASE_LIB="$CLI_ROOT/releases/$RELEASE_NAME/lib"
mkdir -p "$INSTALL_DIR" "$RELEASE_LIB"
rm -f "$RELEASE_LIB"/*.jar
cp "$SRC_LIB"/*.jar "$RELEASE_LIB/"

TMP_SH="$INSTALL_DIR/.pik.tmp.$$"
trap 'rm -f "$TMP_SH"' EXIT
cat > "$TMP_SH" <<EOF
#!/usr/bin/env sh
set -e
PIK_LIB="$RELEASE_LIB"
if [ -n "\${JAVA_HOME:-}" ] && [ -x "\${JAVA_HOME}/bin/java" ]; then
  JAVA_EXE="\${JAVA_HOME}/bin/java"
else
  JAVA_EXE="java"
fi
exec "\$JAVA_EXE" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "\$PIK_LIB/*" dev.pik.coding.cli.MainKt "\$@"
EOF
chmod 0755 "$TMP_SH"
mv -f "$TMP_SH" "$INSTALL_DIR/pik"
trap - EXIT

add_posix_path_block() {
  rc_file="$1"
  marker_start="# >>> pik path >>>"
  marker_end="# <<< pik path <<<"
  if [ -f "$rc_file" ] && grep -Fq "$marker_start" "$rc_file" 2>/dev/null; then
    return 0
  fi
  mkdir -p "$(dirname "$rc_file")"
  {
    printf '\n%s\n' "$marker_start"
    printf 'case ":$PATH:" in\n'
    printf '  *:"%s":*) ;;\n' "$INSTALL_DIR"
    printf '  *) export PATH="%s:$PATH" ;;\n' "$INSTALL_DIR"
    printf 'esac\n'
    printf '%s\n' "$marker_end"
  } >> "$rc_file"
  UPDATED_PROFILES="${UPDATED_PROFILES}${rc_file} "
}

add_fish_path_block() {
  rc_file="$1"
  marker_start="# >>> pik path >>>"
  marker_end="# <<< pik path <<<"
  if [ -f "$rc_file" ] && grep -Fq "$marker_start" "$rc_file" 2>/dev/null; then
    return 0
  fi
  mkdir -p "$(dirname "$rc_file")"
  {
    printf '\n%s\n' "$marker_start"
    printf 'if not contains -- "%s" $PATH\n' "$INSTALL_DIR"
    printf '    set -gx PATH "%s" $PATH\n' "$INSTALL_DIR"
    printf 'end\n'
    printf '%s\n' "$marker_end"
  } >> "$rc_file"
  UPDATED_PROFILES="${UPDATED_PROFILES}${rc_file} "
}

UPDATED_PROFILES=""
if [ "$NO_MODIFY_PATH" != "1" ]; then
  shell_name="$(basename "${SHELL:-}" 2>/dev/null || true)"
  os_name="$(uname -s 2>/dev/null || true)"
  case "$shell_name" in
    zsh)
      add_posix_path_block "$HOME/.zshrc"
      ;;
    bash)
      add_posix_path_block "$HOME/.bashrc"
      if [ "$os_name" = "Darwin" ] || [ -f "$HOME/.bash_profile" ]; then
        add_posix_path_block "$HOME/.bash_profile"
      else
        add_posix_path_block "$HOME/.profile"
      fi
      ;;
    fish)
      add_fish_path_block "$HOME/.config/fish/config.fish"
      ;;
    *)
      add_posix_path_block "$HOME/.profile"
      if [ -f "$HOME/.zshrc" ]; then
        add_posix_path_block "$HOME/.zshrc"
      fi
      if [ -f "$HOME/.bashrc" ]; then
        add_posix_path_block "$HOME/.bashrc"
      fi
      ;;
  esac
fi

if ! command -v java >/dev/null 2>&1 && { [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; }; then
  printf 'Warning: Java 17+ was not found in PATH or JAVA_HOME. Install JDK/JRE 17+ (or use the native Pik package).\n' >&2
  printf 'Installed JVM launcher to %s\n' "$INSTALL_DIR/pik"
else
  INSTALLED_VER="$("$INSTALL_DIR/pik" --version 2>/dev/null || true)"
  printf 'Installed %s (JVM) to %s\n' "${INSTALLED_VER:-pik}" "$INSTALL_DIR/pik"
fi

if [ -n "$UPDATED_PROFILES" ]; then
  printf 'Updated PATH in: %s\n' "$UPDATED_PROFILES"
fi

case ":${PATH:-}:" in
  *":$INSTALL_DIR:"*)
    printf "Ready! Run 'pik' in your terminal to enter Pik TUI.\n"
    ;;
  *)
    printf "Open a new terminal (or run: export PATH=\"%s:\$PATH\"), then run 'pik' to enter Pik TUI.\n" "$INSTALL_DIR"
    ;;
esac
