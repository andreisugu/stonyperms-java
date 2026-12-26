#!/usr/bin/env bash
#
# write-release-body.sh - write the markdown body both Java release channels publish.
#
# The versioned `v*` release (release.yml) and the rolling `nightly` (ci.yml) describe
# themselves the same way in all three StonyPerms repositories: the commit and its subject,
# when the job built it, the workflow run that built it, and a table of assets with their
# SHA-256 digests. The two channels differ only in their first and last paragraph, so both
# bodies come from here and cannot drift into different shapes.
#
# Usage: scripts/write-release-body.sh <versioned|nightly> <version> <SHA256SUMS> <body-file>
#                                     [previous-tag]
#
# The versioned body ends with a compare link between `previous-tag` and this release, which is
# the change history `--generate-notes` used to supply; without a previous tag the line is left
# out rather than left empty. The nightly has no previous tag and no line.
#
# This runs inside GitHub Actions and reads what the runner provides: GITHUB_SHA,
# GITHUB_SERVER_URL, GITHUB_REPOSITORY, GITHUB_RUN_ID, GITHUB_EVENT_NAME and, when the event
# carries one, GITHUB_EVENT_PATH. It calls `gh` only to fetch the commit subject when the
# payload does not carry it, which is the case for a tag push.
#
# The subject is read with jq and printed as an argument, never interpolated into this
# script, so a commit message containing backticks or $( ) cannot execute anything. A pipe
# would end a markdown table cell early, so pipes are escaped.
#
# Exit status: 0 the body was written; 1 a required variable is missing, the sums file is
# empty or unreadable, or there is no commit subject to be had; 2 bad usage.

set -euo pipefail

usage() {
    cat <<'USAGE'
usage: scripts/write-release-body.sh <versioned|nightly> <version> <SHA256SUMS> <body-file>
                                     [previous-tag]

Writes the release body shared by the versioned and the nightly channel. Reads the
GITHUB_* variables the Actions runner sets; needs `jq` and `gh`.

A previous tag adds the versioned body's compare link; without one the line is omitted.

Exit status: 0 the body was written; 1 an input or variable is missing; 2 bad usage.
USAGE
}

usage_error() {
    printf 'write-release-body: %s\n' "$*" >&2
    printf 'try scripts/write-release-body.sh --help\n' >&2
    exit 2
}

fail() {
    printf 'write-release-body: %s\n' "$*" >&2
    exit 1
}

case "${1:-}" in
    -h | --help)
        usage
        exit 0
        ;;
    "") usage_error "expected a kind, a version, a SHA256SUMS file and a body file" ;;
esac

if [[ $# -lt 4 || $# -gt 5 ]]; then
    usage_error "expected <versioned|nightly> <version> <SHA256SUMS> <body-file> [previous-tag], got $# argument(s)"
fi

KIND=$1
VERSION=$2
SUMS=$3
BODY=$4
PREVIOUS_TAG=${5:-}

case "$KIND" in
    versioned | nightly) ;;
    *) usage_error "kind '$KIND' is not 'versioned' or 'nightly'" ;;
esac

if [[ ! "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?([+][0-9A-Za-z.-]+)?$ ]]; then
    fail "version '$VERSION' is not MAJOR.MINOR.PATCH"
fi
if [[ -n "$PREVIOUS_TAG" && ! "$PREVIOUS_TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?([+][0-9A-Za-z.-]+)?$ ]]; then
    fail "previous tag '$PREVIOUS_TAG' is not vMAJOR.MINOR.PATCH"
fi
[[ -f "$SUMS" ]] || fail "no $SUMS to take asset digests from"
[[ -s "$SUMS" ]] || fail "$SUMS is empty"

for variable in GITHUB_SHA GITHUB_SERVER_URL GITHUB_REPOSITORY GITHUB_RUN_ID GITHUB_EVENT_NAME; do
    [[ -n "${!variable:-}" ]] || fail "$variable is not set; this runs in Actions, not by hand"
done

# github.sha is the ref the run came from: on a rebuild dispatched from main that is main's
# tip, not the tag the checkout put on disk. Describe what was built.
if built_sha=$(git rev-parse HEAD 2>/dev/null) && [[ -n "$built_sha" ]]; then
    GITHUB_SHA=$built_sha
fi

if [[ ${#GITHUB_SHA} -ge 7 ]]; then
    short_sha=${GITHUB_SHA:0:7}
else
    short_sha=$GITHUB_SHA
fi
built_at=$(date -u '+%Y-%m-%d %H:%M:%S UTC')
run_url="$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID"

# Only push events carry head_commit, and a tag push carries one without a message, so the
# payload is tried first and the API answers for everything else.
subject=
if [[ -n "${GITHUB_EVENT_PATH:-}" && -f "$GITHUB_EVENT_PATH" ]]; then
    subject=$(jq -r '(.head_commit.message // "") | split("\n")[0] // ""' "$GITHUB_EVENT_PATH")
fi
if [[ -z "$subject" ]]; then
    subject=$(gh api "repos/$GITHUB_REPOSITORY/commits/$GITHUB_SHA" --jq '(.commit.message // "") | split("\n")[0] // ""')
fi
[[ -n "$subject" ]] || fail "no commit subject for $GITHUB_SHA"
subject=${subject//|/\\|}

# The body is markdown, so its backticks are code spans: they are escaped here to stay
# literal.
SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
{
    case "$KIND" in
        versioned)
            if [[ -x "$SCRIPT_DIR/generate-release-notes.sh" ]]; then
                "$SCRIPT_DIR/generate-release-notes.sh" "v${VERSION}" "$PREVIOUS_TAG" "$GITHUB_REPOSITORY" "$GITHUB_SHA"
            fi
            printf "### Choosing the Right JAR (\`StonyPerms Java v%s\`)\n\n" "$VERSION"
            printf -- "- **Paper / Folia:** \`stonyperms-java-paper-%s.jar\` -> \`plugins/\`\n" "$VERSION"
            printf -- "- **Fabric / Quilt:** \`stonyperms-java-fabric-%s.jar\` -> \`mods/\` *(bundles \`fabric-permissions-api\`)*\n" "$VERSION"
            printf -- "- **NeoForge:** \`stonyperms-java-neoforge-%s.jar\` -> \`mods/\`\n" "$VERSION"
            printf -- "- **Velocity Proxy:** \`stonyperms-java-velocity-%s.jar\` -> \`plugins/\`\n\n" "$VERSION"
            printf "> **Do not install \`stonyperms-java-core-%s.jar\`** into \`plugins/\` or \`mods/\` — it is a developer library already bundled inside every platform jar above.\n\n" "$VERSION"
            ;;
        nightly)
            printf "Rolling \`nightly\` build of the StonyPerms Java modules, from the tip of \`main\`.\n\n"
            ;;
    esac

    printf '### Assets & Checksums\n\n'
    printf '| Asset | SHA-256 |\n'
    printf '| :--- | :--- |\n'
    while read -r sum name; do
        [[ -n "${name:-}" ]] || continue
        printf "| \`%s\` | \`%s\` |\n" "$name" "$sum"
    done <"$SUMS"

    printf '\n<details>\n<summary>Build metadata</summary>\n\n'
    printf '| Field | Value |\n'
    printf '| :--- | :--- |\n'
    printf "| Commit | \`%s\` |\n" "$short_sha"
    printf '| Subject | %s |\n' "$subject"
    printf '| Built | %s |\n' "$built_at"
    printf '| Workflow run | [%s](%s) |\n' "$GITHUB_RUN_ID" "$run_url"
    printf "| Trigger | \`%s\` |\n" "$GITHUB_EVENT_NAME"
    printf '\n</details>\n\n'

    case "$KIND" in
        versioned)
            printf "Verify downloads with \`sha256sum -c SHA256SUMS\`.\n"
            ;;
        nightly)
            printf "This is a prerelease rebuilt by CI on every successful \`main\` build: the assets\n"
            printf 'and this body are replaced on every run. It is not for production use.\n'
            ;;
    esac

    # The change history `--generate-notes` used to supply, one click away, and only for a
    # released version: the nightly's tag is a rolling name with no predecessor.
    if [[ "$KIND" == versioned && -n "$PREVIOUS_TAG" ]]; then
        printf '\n**Full changelog**: %s/%s/compare/%s...v%s\n' \
            "$GITHUB_SERVER_URL" "$GITHUB_REPOSITORY" "$PREVIOUS_TAG" "$VERSION"
    fi
} >"$BODY"

cat "$BODY"
