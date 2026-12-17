#!/usr/bin/env bash
#
# collect-release-assets.sh - gather one jar per Gradle module into a release directory.
#
# The list of modules is the build's, not a list kept here or in a workflow: it is read from
# `./gradlew -q projects`. Every module that the build reports has to have produced exactly
# one jar named <module>/build/libs/*-<version>.jar before this script writes anything, so a
# module added to settings.gradle.kts cannot silently ship no jar - the collection fails
# instead, in CI and at tag time.
#
# Run it after `./gradlew build`. This collects; it does not build.
#
# Usage: scripts/collect-release-assets.sh <version> <dist-directory>
#
# Output: <dist-directory>/stonyperms-java-<module>-<version>.jar for every module, plus
# <dist-directory>/SHA256SUMS naming those files. The jars are renamed on the way in: a
# module names its own archive (`core-0.4.0.jar`), and an asset called `core-0.4.0.jar` does
# not say whose it is, so the published name carries the product and the module instead.
#
# Exit status: 0 every module produced its jar; 1 a module did not, or produced more than
# one, or the version is not MAJOR.MINOR.PATCH; 2 bad usage.

set -euo pipefail

PRODUCT=stonyperms-java

usage() {
    cat <<'USAGE'
usage: scripts/collect-release-assets.sh <version> <dist-directory>

Collects one jar per Gradle module into <dist-directory>, renames each to
stonyperms-java-<module>-<version>.jar, and writes SHA256SUMS beside them.

Run it after ./gradlew build: the module list comes from the build itself, and a
module without a jar stops the collection instead of shipping nothing.

Exit status: 0 every module produced a jar; 1 one did not, or the version is not
MAJOR.MINOR.PATCH; 2 bad usage.
USAGE
}

usage_error() {
    printf 'collect-release-assets: %s\n' "$*" >&2
    printf 'try scripts/collect-release-assets.sh --help\n' >&2
    exit 2
}

fail() {
    printf 'collect-release-assets: %s\n' "$*" >&2
    exit 1
}

case "${1:-}" in
    -h | --help)
        usage
        exit 0
        ;;
    "") usage_error "expected a version and a dist directory" ;;
esac

if [[ $# -ne 2 ]]; then
    usage_error "expected <version> and <dist-directory>, got $# argument(s)"
fi

VERSION=$1
DIST=$2

# The version is derived from git, so it can be a release, a -dev.N+g<sha> build or a -dirty
# one; `+` is written in a bracket expression because it is a quantifier in ERE.
if [[ ! "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?([+][0-9A-Za-z.-]+)?$ ]]; then
    fail "version '$VERSION' is not MAJOR.MINOR.PATCH"
fi
if [[ -z "$DIST" ]]; then
    usage_error "the dist directory is empty"
fi

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$REPO_ROOT"

[[ -x ./gradlew ]] || fail "no executable ./gradlew at $REPO_ROOT"

# `projects` prints the hierarchy as `+--- Project ':core'`, so the project path is what
# separates a module line from the rest of the report. A nested module (`:a:b`) writes to
# a/b/build/libs, which is why the path, not the last segment, becomes the directory.
modules=$(
    ./gradlew -q --no-daemon projects |
        grep -o "Project ':[^']*'" |
        tr -d "'" |
        sed -e 's/^Project ://' |
        LC_ALL=C sort
)
[[ -n "$modules" ]] ||
    fail "the build reported no modules; expected the list from ./gradlew -q projects"

module_count=$(printf '%s\n' "$modules" | grep -c .)
[[ "$module_count" -gt 0 ]] || fail "the build reported no modules"

mkdir -p "$DIST"
rm -f "$DIST"/*.jar "$DIST"/SHA256SUMS

missing=()
ambiguous=()
collected=()

while IFS= read -r module; do
    [[ -n "$module" ]] || continue
    shopt -s nullglob
    jars=("$module/build/libs/"*"-$VERSION.jar")
    shopt -u nullglob
    case ${#jars[@]} in
        0)
            missing+=("$module")
            ;;
        1)
            asset="$PRODUCT-${module//\//-}-$VERSION.jar"
            install -m 0644 "${jars[0]}" "$DIST/$asset"
            collected+=("$asset")
            ;;
        *)
            ambiguous+=("$module (${jars[*]})")
            ;;
    esac
done <<<"$modules"

if [[ ${#missing[@]} -gt 0 ]]; then
    printf 'collect-release-assets: %d of %d modules produced no jar named <module>/build/libs/*-%s.jar\n' \
        "${#missing[@]}" "$module_count" "$VERSION" >&2
    for module in "${missing[@]}"; do
        printf '  %s\n' "$module" >&2
    done
    fail "a module without a jar would ship nothing; run ./gradlew build, and name the jar <archivesName>-$VERSION.jar"
fi

if [[ ${#ambiguous[@]} -gt 0 ]]; then
    printf 'collect-release-assets: %d module(s) produced more than one jar ending in -%s.jar\n' \
        "${#ambiguous[@]}" "$VERSION" >&2
    for module in "${ambiguous[@]}"; do
        printf '  %s\n' "$module" >&2
    done
    fail "cannot tell which jar to publish; leave one archive per module, or teach this script which one wins"
fi

if compgen -G "$DIST/*SNAPSHOT*" >/dev/null; then
    fail "a SNAPSHOT artifact reached $DIST"
fi

(cd "$DIST" && sha256sum -- *.jar | LC_ALL=C sort -k2 >SHA256SUMS)
cat "$DIST/SHA256SUMS"
printf 'collect-release-assets: %d jars from %d modules in %s\n' \
    "${#collected[@]}" "$module_count" "$DIST"
