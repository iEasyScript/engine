#!/usr/bin/env bash
# Usage: setup-prefix.sh [--recreate] [--help]   Provision the Wine prefix that run.sh starts the Windows launcher in.
set -euo pipefail

readonly MIN_JAVA_FEATURE=25
readonly WEBVIEW2_GUID='{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}'
readonly WEBVIEW2_URL='https://go.microsoft.com/fwlink/p/?LinkId=2124701'
readonly WEBVIEW2_INSTALLER_NAME='MicrosoftEdgeWebView2RuntimeInstallerX64.exe'
readonly WEBVIEW2_POLL_TRIES=60
readonly WEBVIEW2_POLL_SECONDS=5
readonly ADOPTIUM_API="https://api.adoptium.net/v3/assets/latest/${MIN_JAVA_FEATURE}/hotspot?architecture=x64&image_type=jdk&os=windows"
readonly ADOPTIUM_WINDOWS_ROOT='C:\Program Files\Eclipse Adoptium'
readonly REQUIRED_TOOLS=(wine wineboot wineserver curl unzip python3 sha256sum awk)

SCRIPT_DIR="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
PREFIX="${PROJECTX_WINEPREFIX:-$HOME/.local/share/projectx-wine}"
CACHE="${PROJECTX_WINE_CACHE:-$HOME/.cache/projectx-wine}"
ADOPTIUM_ROOT="$PREFIX/drive_c/Program Files/Eclipse Adoptium"
RECREATE=false

if [[ -t 1 ]]; then STYLE_HEADING=$'\e[1;36m'; STYLE_OUT_RESET=$'\e[0m'; else STYLE_HEADING=''; STYLE_OUT_RESET=''; fi
if [[ -t 2 ]]; then STYLE_ERROR=$'\e[1;31m'; STYLE_ERR_RESET=$'\e[0m'; else STYLE_ERROR=''; STYLE_ERR_RESET=''; fi

heading() { printf '\n%s==> %s%s\n' "$STYLE_HEADING" "$*" "$STYLE_OUT_RESET"; }
detail() { printf '    %s\n' "$*"; }
die() { printf '%serror: %s%s\n' "$STYLE_ERROR" "$*" "$STYLE_ERR_RESET" >&2; exit 1; }

usage() {
  cat <<EOF
Usage: ${0##*/} [--recreate] [--help]

Creates or completes the Wine prefix used by run.sh: a 64-bit prefix, the WebView2 runtime and a
Windows JDK ${MIN_JAVA_FEATURE}. Re-running only does what is missing.

  --recreate   delete the prefix first and build it again (downloads in the cache are reused)
  --help       show this help

Environment:
  PROJECTX_WINEPREFIX   prefix location   (default \$HOME/.local/share/projectx-wine)
  PROJECTX_WINE_CACHE   download cache    (default \$HOME/.cache/projectx-wine)
  WINEDEBUG             Wine debug channels (default -all)
EOF
}

parse_args() {
  local arg
  for arg in "$@"; do
    case "$arg" in
      --recreate) RECREATE=true ;;
      -h | --help) usage; exit 0 ;;
      *) die "unknown argument '$arg' (see --help)" ;;
    esac
  done
}

require_tools() {
  local tool
  for tool in "${REQUIRED_TOOLS[@]}"; do
    command -v "$tool" >/dev/null 2>&1 || die "$tool is not installed (needed: ${REQUIRED_TOOLS[*]})"
  done
}

export_wine_environment() {
  export WINEPREFIX="$PREFIX"
  export WINEARCH=win64
  export WINEDEBUG="${WINEDEBUG:--all}"
  export WINEDLLOVERRIDES='mscoree,mshtml='
}

filter_wine_noise() {
  awk '
    { line = $0; sub(/\r$/, "", line) }
    line ~ /^[[:space:]]*$/ { next }
    index(line, "libEGL") { next }
    index(tolower(line), "pci id for fd") { next }
    { print line; fflush() }
  '
}

run_filtered() { "$@" 2>&1 | filter_wine_noise; }

prefix_present() { [[ -f "$PREFIX/system.reg" ]]; }

looks_like_wine_prefix() { [[ -f "$1/system.reg" || -d "$1/drive_c" || -d "$1/dosdevices" ]]; }

directory_is_empty() { [[ -z "$(find "$1" -mindepth 1 -maxdepth 1 -print -quit)" ]]; }

remove_prefix() {
  local resolved
  if [[ ! -e "$PREFIX" && ! -L "$PREFIX" ]]; then
    detail "nothing to remove at $PREFIX"
    return
  fi
  [[ -L "$PREFIX" ]] && die "refusing to delete $PREFIX: it is a symbolic link; remove it by hand"
  [[ -d "$PREFIX" ]] || die "refusing to delete $PREFIX: it is not a directory"
  resolved="$(cd "$PREFIX" && pwd -P)"
  [[ "$resolved" == / || "$resolved" == "$(cd "$HOME" && pwd -P)" ]] && die "refusing to delete $resolved"
  if ! looks_like_wine_prefix "$PREFIX" && ! directory_is_empty "$PREFIX"; then
    die "refusing to delete $PREFIX: it is not empty and does not look like a Wine prefix"
  fi
  find "$PREFIX" -xdev -type l -delete
  rm -rf --one-file-system -- "$PREFIX"
}

recreate_prefix() {
  heading "removing the Wine prefix at $PREFIX"
  remove_prefix
}

ensure_prefix() {
  local status=0
  if prefix_present; then
    heading "Wine prefix already exists at $PREFIX"
    return
  fi
  heading "creating a 64-bit Wine prefix at $PREFIX"
  mkdir -p -- "$PREFIX"
  run_filtered wineboot --init || status=$?
  wineserver -w
  (( status == 0 )) || die "wineboot --init failed with status $status; check the prefix at $PREFIX"
  prefix_present || die "wineboot --init finished but $PREFIX/system.reg was never written"
}

webview2_version() {
  [[ -f "$PREFIX/system.reg" ]] || return 0
  awk -v guid="$WEBVIEW2_GUID" '
    BEGIN { guid = toupper(guid) }
    { sub(/\r$/, "") }
    /^\[/ {
      key = toupper($0)
      in_client = index(key, "EDGEUPDATE") && index(key, "CLIENTS") && index(key, guid) && !index(key, "CLIENTSTATE")
      next
    }
    in_client && /^"pv"="/ {
      value = $0
      sub(/^"pv"="/, "", value)
      sub(/"[[:space:]]*$/, "", value)
      if (value != "") { print value; exit }
    }
  ' "$PREFIX/system.reg"
}

download() {
  local url="$1" destination="$2" partial="$2.part"
  rm -f -- "$partial"
  curl --fail --location --progress-bar --output "$partial" "$url"
  mv -f -- "$partial" "$destination"
}

is_windows_executable() { [[ -s "$1" && "$(head -c 2 -- "$1")" == MZ ]]; }

fetch_webview2_installer() {
  local installer="$1"
  if is_windows_executable "$installer"; then
    detail "using the cached installer at $installer"
    return
  fi
  [[ -e "$installer" ]] && detail "the cached installer at $installer is not a Windows executable, downloading it again"
  detail "downloading the WebView2 runtime installer (about 195 MiB)"
  download "$WEBVIEW2_URL" "$installer"
  if ! is_windows_executable "$installer"; then
    rm -f -- "$installer"
    die "the download from $WEBVIEW2_URL is not a Windows executable"
  fi
}

await_webview2_version() {
  local try version
  for (( try = 1; try <= WEBVIEW2_POLL_TRIES; try++ )); do
    version="$(webview2_version)"
    if [[ -n "$version" ]]; then
      break
    fi
    sleep "$WEBVIEW2_POLL_SECONDS"
  done
  wineserver -w
  webview2_version
}

install_webview2() {
  local installer="$CACHE/$WEBVIEW2_INSTALLER_NAME" version status=0
  fetch_webview2_installer "$installer"
  detail "running the installer under Wine, this takes several minutes"
  run_filtered wine "$installer" /silent /install || status=$?
  if (( status == 0 )); then
    version="$(await_webview2_version)"
  else
    wineserver -w
    version="$(webview2_version)"
    [[ -n "$version" ]] || die "the WebView2 installer exited with status $status and registered no runtime; check the prefix at $PREFIX"
    detail "the installer exited with status $status but the runtime registered anyway"
  fi
  [[ -n "$version" ]] || die "WebView2 was installed but never registered a version; check the prefix at $PREFIX"
  detail "registered WebView2 runtime $version"
}

ensure_webview2() {
  local version
  version="$(webview2_version)"
  if [[ -n "$version" ]]; then
    heading "WebView2 runtime already installed ($version)"
    return
  fi
  heading "installing the WebView2 runtime"
  install_webview2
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

adoptium_latest_asset() {
  local response status=0
  response="$(curl --silent --show-error --fail --location "$ADOPTIUM_API")" || die "the Adoptium API query failed: $ADOPTIUM_API"
  python3 -I -c '
import json, sys
try:
    assets = json.loads(sys.stdin.read())
except ValueError as error:
    sys.exit("unreadable response: %s" % error)
if not isinstance(assets, list) or not assets:
    sys.exit(3)
package = assets[0]["binary"]["package"]
print(package["name"], package["link"], package.get("checksum") or "", sep="\t")
' <<<"$response" || status=$?
  (( status != 3 )) || die "no Adoptium asset matched the query: $ADOPTIUM_API"
  (( status == 0 )) || die "could not read the Adoptium API response (status $status)"
}

sha256_matches() {
  local file="$1" expected="${2,,}" actual
  actual="$(sha256sum -- "$file")"
  [[ "${actual%% *}" == "$expected" ]]
}

archive_is_valid() {
  local archive="$1" checksum="$2"
  [[ -s "$archive" ]] || return 1
  [[ -z "$checksum" ]] || sha256_matches "$archive" "$checksum"
}

fetch_jdk_archive() {
  local name="$1" link="$2" checksum="$3" archive="$CACHE/$1"
  if archive_is_valid "$archive" "$checksum"; then
    detail "using the cached archive at $archive"
    return
  fi
  [[ -e "$archive" ]] && detail "the cached archive at $archive is damaged, downloading it again"
  detail "downloading $name"
  download "$link" "$archive"
  if [[ -z "$checksum" ]]; then
    detail "Adoptium published no SHA-256 for $name, so it is not verified"
  elif ! sha256_matches "$archive" "$checksum"; then
    rm -f -- "$archive"
    die "$name does not match its published SHA-256 ($checksum); the download was removed"
  fi
}

install_jdk() {
  local asset name link checksum archive jdk
  asset="$(adoptium_latest_asset)"
  IFS=$'\t' read -r name link checksum <<<"$asset"
  [[ "$name" == *.zip && "$name" != */* && -n "$link" ]] || die "unexpected Adoptium asset: $name $link"
  archive="$CACHE/$name"
  fetch_jdk_archive "$name" "$link" "$checksum"
  mkdir -p -- "$ADOPTIUM_ROOT"
  if ! unzip -q -o "$archive" -d "$ADOPTIUM_ROOT"; then
    rm -f -- "$archive"
    die "could not extract $archive; the cached copy was removed, run this again to download it afresh"
  fi
  jdk="$(newest_jdk_name)" || die "extracted $name but no jvm.dll of a JDK ${MIN_JAVA_FEATURE}+ ended up under $ADOPTIUM_ROOT"
  detail "$ADOPTIUM_ROOT/$jdk"
}

ensure_jdk() {
  local jdk
  if jdk="$(newest_jdk_name)"; then
    heading "Windows JDK already installed"
    detail "$ADOPTIUM_ROOT/$jdk"
    return
  fi
  heading "installing a Windows JDK $MIN_JAVA_FEATURE"
  install_jdk
}

print_summary() {
  local jdk
  jdk="$(newest_jdk_name)"
  heading "prefix ready"
  detail "prefix:   $PREFIX"
  detail "WebView2: $(webview2_version)"
  detail "JDK:      $ADOPTIUM_WINDOWS_ROOT\\$jdk"
  printf '\n'
  detail "launch with $SCRIPT_DIR/run.sh"
  printf '\n'
}

main() {
  parse_args "$@"
  require_tools
  export_wine_environment
  if [[ "$RECREATE" == true ]]; then
    recreate_prefix
  fi
  mkdir -p -- "$CACHE"
  ensure_prefix
  ensure_webview2
  ensure_jdk
  print_summary
}

main "$@"
