#!/usr/bin/env bash
# Usage: run.sh [launcher args...]   Run the Windows project-x-launcher under Wine in the prefix made by setup-prefix.sh.
set -euo pipefail

readonly MIN_JAVA_FEATURE=25
readonly ADOPTIUM_WINDOWS_ROOT='C:\Program Files\Eclipse Adoptium'
readonly BOOTSTRAP_DLL='projectxbootstrap.dll'
readonly SUPERVISOR_JAR='projectx-supervisor.jar'
readonly ENGINE_JAR_PATTERN='com.projectx-*-all.jar'

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
PREFIX="${PROJECTX_WINEPREFIX:-$HOME/.local/share/projectx-wine}"
LAUNCHER="${PROJECTX_LAUNCHER_EXE:-${LAUNCHER_EXE:-$REPO_ROOT/client/launcher/target/x86_64-pc-windows-gnu/release/project-x-launcher.exe}}"
ENGINE_HOME="$REPO_ROOT/client-plugin-engine/build/libs"
CROSS_BUILT_BOOTSTRAP="$REPO_ROOT/client-plugin-engine/native-bootstrap/build-windows-mingw/$BOOTSTRAP_DLL"
ADOPTIUM_ROOT="$PREFIX/drive_c/Program Files/Eclipse Adoptium"

if [[ -t 2 ]]; then
  STYLE_ERROR=$'\e[1;31m'; STYLE_WARNING=$'\e[1;33m'; STYLE_RESET=$'\e[0m'
else
  STYLE_ERROR=''; STYLE_WARNING=''; STYLE_RESET=''
fi

die() { printf '%serror: %s%s\n' "$STYLE_ERROR" "$*" "$STYLE_RESET" >&2; exit 1; }
warn() { printf '%swarning: %s%s\n' "$STYLE_WARNING" "$*" "$STYLE_RESET" >&2; }

require_wine() { command -v wine >/dev/null 2>&1 || die "wine is not installed"; }

absolute_path() {
  if [[ "$1" == /* ]]; then printf '%s\n' "$1"; else printf '%s/%s\n' "${PWD%/}" "$1"; fi
}

check_prefix() {
  [[ -f "$PREFIX/system.reg" ]] || die "no Wine prefix at $PREFIX; run $SCRIPT_DIR/setup-prefix.sh"
}

check_launcher() {
  [[ -f "$LAUNCHER" ]] || die "no launcher at $LAUNCHER; build it with:
    cd $REPO_ROOT/client/launcher && cargo build --release --target x86_64-pc-windows-gnu"
}

newest_jdk_name() {
  local dir name feature
  local -a names=()
  for dir in "$ADOPTIUM_ROOT"/jdk-*; do
    [[ -f "$dir/bin/server/jvm.dll" && -f "$dir/bin/java.exe" ]] || continue
    name="${dir##*/}"
    feature="${name#jdk-}"
    feature="${feature%%[!0-9]*}"
    [[ -n "$feature" ]] && (( 10#$feature >= MIN_JAVA_FEATURE )) || continue
    names+=("$name")
  done
  (( ${#names[@]} > 0 )) || return 1
  printf '%s\n' "${names[@]}" | sort -V | tail -n 1
}

windows_path() {
  local unix_path="$1" converted=''
  if command -v winepath >/dev/null 2>&1; then
    converted="$(winepath -w "$unix_path" 2>/dev/null)" || converted=''
  fi
  if [[ -n "$converted" ]]; then
    printf '%s\n' "$converted"
  else
    printf 'Z:%s\n' "${unix_path//\//\\}"
  fi
}

export_launcher_environment() {
  local jdk_name="$1"
  export WINEPREFIX="$PREFIX"
  export WINEDEBUG="${WINEDEBUG:--all}"
  export JAVA_HOME="$ADOPTIUM_WINDOWS_ROOT\\$jdk_name"
  PROJECTX_HOME_DIR="$(windows_path "$ENGINE_HOME")"
  export PROJECTX_HOME_DIR
}

refresh_bootstrap_dll() {
  local installed="$ENGINE_HOME/$BOOTSTRAP_DLL"
  [[ -f "$CROSS_BUILT_BOOTSTRAP" && -d "$ENGINE_HOME" ]] || return 0
  if [[ ! -e "$installed" || "$CROSS_BUILT_BOOTSTRAP" -nt "$installed" ]]; then
    cp -f -- "$CROSS_BUILT_BOOTSTRAP" "$installed"
  fi
}

engine_jar_present() { compgen -G "$ENGINE_HOME/$ENGINE_JAR_PATTERN" >/dev/null; }

warn_about_missing_artifacts() {
  local artifact
  for artifact in "$BOOTSTRAP_DLL" "$SUPERVISOR_JAR"; do
    [[ -f "$ENGINE_HOME/$artifact" ]] || warn "$artifact is missing from $ENGINE_HOME; engine injection will fail"
  done
  engine_jar_present || warn "no engine jar ($ENGINE_JAR_PATTERN) in $ENGINE_HOME; engine injection will fail"
}

main() {
  local jdk_name
  require_wine
  LAUNCHER="$(absolute_path "$LAUNCHER")"
  check_prefix
  check_launcher
  jdk_name="$(newest_jdk_name)" || die "the prefix at $PREFIX has no Windows JDK $MIN_JAVA_FEATURE+; run $SCRIPT_DIR/setup-prefix.sh"
  export_launcher_environment "$jdk_name"
  refresh_bootstrap_dll
  warn_about_missing_artifacts
  cd -- "$REPO_ROOT"
  exec wine "$LAUNCHER" "$@"
}

main "$@"
