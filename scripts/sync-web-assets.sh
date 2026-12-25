#!/usr/bin/env bash
#
# sync-web-assets.sh - sync and verify StonyPermsWeb static assets bundled in the Velocity jar.
#
# The canonical copy of StonyPermsWeb lives in stonyperms-gate/web/. The Velocity module bundles
# those exact files under velocity/src/main/resources/stonyperms-web/ alongside a SHA256SUMS
# manifest so CI and release builds verify bundle integrity the same way they verify spec/.
#
# Usage:
#   scripts/sync-web-assets.sh [--from <dir>]            copy from ../stonyperms-gate/web and write SHA256SUMS
#   scripts/sync-web-assets.sh --check                   verify SHA256SUMS and file completeness (CI-safe)
#   scripts/sync-web-assets.sh --check-upstream [--from] also assert byte-for-byte parity with stonyperms-gate/web
#
# Exit status: 0 ok; 1 drift, missing file, or checksum mismatch; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
TARGET_DIR="$REPO_ROOT/velocity/src/main/resources/stonyperms-web"
DEFAULT_SOURCE="$(dirname "$REPO_ROOT")/stonyperms-gate/web"

ASSETS=(
    "index.html"
    "styles.css"
    "app.js"
    "demo-data.js"
    "wiki-data.js"
    "favicon.svg"
    "assets/gem-gate.svg"
    "assets/gem-java.svg"
    "assets/gem-pumpkin.svg"
)

MODE=sync
SOURCE_DIR=$DEFAULT_SOURCE

usage() {
    cat <<'USAGE'
usage: scripts/sync-web-assets.sh [--check | --check-upstream] [--from <gate-web-dir>]

Syncs StonyPermsWeb static assets from stonyperms-gate/web into
velocity/src/main/resources/stonyperms-web/ and maintains SHA256SUMS.

  (default)          copy assets from --from (default ../stonyperms-gate/web) and write SHA256SUMS
  --check            verify SHA256SUMS and required files without needing stonyperms-gate (CI gate)
  --check-upstream   run --check and verify byte-for-byte equality with stonyperms-gate/web
  --from <dir>       override path to stonyperms-gate/web
  -h, --help         show this message
USAGE
}

usage_error() {
    printf 'sync-web-assets: %s\n' "$*" >&2
    printf 'try scripts/sync-web-assets.sh --help\n' >&2
    exit 2
}

fail() {
    printf 'sync-web-assets: %s\n' "$*" >&2
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --check)
            MODE=check
            shift
            ;;
        --check-upstream)
            MODE=check-upstream
            shift
            ;;
        --from)
            [[ $# -ge 2 ]] || usage_error "--from requires a directory argument"
            SOURCE_DIR=$2
            shift 2
            ;;
        *)
            usage_error "unknown argument '$1'"
            ;;
    esac
done

verify_local() {
    [[ -d "$TARGET_DIR" ]] || fail "missing bundled web directory: $TARGET_DIR"
    [[ -f "$TARGET_DIR/SHA256SUMS" ]] || fail "missing $TARGET_DIR/SHA256SUMS; run scripts/sync-web-assets.sh"

    for rel in "${ASSETS[@]}"; do
        [[ -f "$TARGET_DIR/$rel" ]] || fail "missing bundled asset: $rel"
    done

    local expected_count=${#ASSETS[@]}
    local actual_count
    actual_count=$(grep -c . "$TARGET_DIR/SHA256SUMS" || true)
    if [[ "$actual_count" -ne "$expected_count" ]]; then
        fail "SHA256SUMS lists $actual_count entries, expected $expected_count"
    fi

    (cd "$TARGET_DIR" && sha256sum -c SHA256SUMS)
}

case "$MODE" in
    sync)
        [[ -d "$SOURCE_DIR" ]] || fail "source web directory not found: $SOURCE_DIR"
        mkdir -p "$TARGET_DIR/assets"
        for rel in "${ASSETS[@]}"; do
            [[ -f "$SOURCE_DIR/$rel" ]] || fail "missing upstream asset: $SOURCE_DIR/$rel"
            install -m 0644 "$SOURCE_DIR/$rel" "$TARGET_DIR/$rel"
        done
        (
            cd "$TARGET_DIR"
            printf '%s\n' "${ASSETS[@]}" | LC_ALL=C sort | xargs sha256sum >SHA256SUMS
        )
        verify_local
        printf 'sync-web-assets: synced %d assets from %s\n' "${#ASSETS[@]}" "$SOURCE_DIR"
        ;;
    check)
        verify_local
        printf 'sync-web-assets: %d bundled web assets verified\n' "${#ASSETS[@]}"
        ;;
    check-upstream)
        verify_local
        [[ -d "$SOURCE_DIR" ]] || fail "source web directory not found: $SOURCE_DIR"
        drifted=0
        for rel in "${ASSETS[@]}"; do
            [[ -f "$SOURCE_DIR/$rel" ]] || fail "missing upstream asset: $SOURCE_DIR/$rel"
            if ! cmp -s "$SOURCE_DIR/$rel" "$TARGET_DIR/$rel"; then
                printf 'sync-web-assets: DRIFT in %s\n' "$rel" >&2
                drifted=$((drifted + 1))
            fi
        done
        if [[ "$drifted" -gt 0 ]]; then
            fail "$drifted asset(s) differ from $SOURCE_DIR; run scripts/sync-web-assets.sh"
        fi
        printf 'sync-web-assets: %d assets match %s byte-for-byte\n' "${#ASSETS[@]}" "$SOURCE_DIR"
        ;;
esac
