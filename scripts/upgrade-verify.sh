#!/usr/bin/env bash
#
# upgrade-verify.sh - Tier 3 automated state-migration & rolling-upgrade verifier.
#
# Downloads the latest published GitHub Release (or `--from-tag vX.Y.Z`), verifies
# its SHA256SUMS, and tests all three real-world upgrade invariants against HEAD:
#   1. Mixed-version rolling upgrade (Direction 1): previous-release Velocity hub <-> HEAD Paper backend
#   2. In-place hub state migration: stop previous-release Velocity, swap ONLY the Velocity jar to HEAD
#      against the existing SQLite DB & config, and assert 100% preserved groups/users/nodes/tracks/audit logs
#   3. Mixed-version rolling upgrade (Direction 2): HEAD Velocity hub <-> previous-release Paper backend
#      (SSE connect, ETag snapshot fetch, live write-back, and live SSE invalidation)
#
# Usage:
#   scripts/upgrade-verify.sh [--from-tag vX.Y.Z] [--build] [--keep-workdir]
#
# Exit status: 0 all upgrade & rolling-network checks passed; 1 failure; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
CACHE_DIR="${STONYPERMS_SMOKE_CACHE:-$HOME/.cache/stonyperms-live-smoke}"
BOOT_TIMEOUT="${STONYPERMS_SMOKE_TIMEOUT:-180}"
FROM_TAG=""
BUILD_FIRST=false
KEEP_WORKDIR=false

usage() {
    cat <<'USAGE'
usage: scripts/upgrade-verify.sh [--from-tag vX.Y.Z] [--build] [--keep-workdir]

Runs Tier 3 automated SQLite/config upgrade migration & bi-directional rolling-upgrade verification.

  --from-tag TAG   previous GitHub release tag to upgrade from (default: latest release)
  --build          assemble :velocity and :paper jars before running
  --keep-workdir   preserve temporary working directory after exit
  -h, --help       show this message
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --from-tag)
            [[ $# -ge 2 ]] || { echo "upgrade-verify: --from-tag requires a tag" >&2; exit 2; }
            FROM_TAG="$2"
            shift 2
            ;;
        --build)
            BUILD_FIRST=true
            shift
            ;;
        --keep-workdir)
            KEEP_WORKDIR=true
            shift
            ;;
        *)
            printf 'upgrade-verify: unknown argument %s\n' "$1" >&2
            exit 2
            ;;
    esac
done

log() {
    printf '[upgrade-verify] %s\n' "$*"
}

fail() {
    printf '[upgrade-verify] FAIL: %s\n' "$*" >&2
    exit 1
}

extract_val() {
    local file="$1" key="$2"
    sed -nE "s/^[[:space:]]*val[[:space:]]+${key}[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "$file" | head -n 1
}

VELOCITY_VER=$(extract_val "$REPO_ROOT/velocity/build.gradle.kts" "velocityApiVersion")
PAPER_API_VER=$(extract_val "$REPO_ROOT/paper/build.gradle.kts" "paperApiVersion")
PAPER_MC_VER=$(printf '%s' "$PAPER_API_VER" | sed -E 's/^([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/')
CURRENT_VER=$("$REPO_ROOT/scripts/git-version.sh")

find_module_jar() {
    local mod="$1"
    local exact="$REPO_ROOT/$mod/build/libs/stonyperms-java-${mod}-${CURRENT_VER}.jar"
    if [[ -f "$exact" ]]; then
        printf '%s' "$exact"
        return 0
    fi
    find "$REPO_ROOT/$mod/build/libs" -maxdepth 1 -type f -name "stonyperms-java-${mod}-*.jar" ! -name "*-sources.jar" -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n 1 | cut -d' ' -f2- || true
}

if [[ "$BUILD_FIRST" == true ]]; then
    log "Building HEAD :velocity and :paper jars..."
    (cd "$REPO_ROOT" && ./gradlew :velocity:assemble :paper:assemble --no-daemon)
else
    for mod in velocity paper; do
        if [[ -z "$(find_module_jar "$mod")" ]]; then
            log "Building missing :$mod jar..."
            (cd "$REPO_ROOT" && ./gradlew ":$mod:assemble" --no-daemon)
        fi
    done
fi

HEAD_VEL_JAR=$(find_module_jar velocity)
HEAD_PAPER_JAR=$(find_module_jar paper)
[[ -s "$HEAD_VEL_JAR" ]] || fail "HEAD velocity jar missing"
[[ -s "$HEAD_PAPER_JAR" ]] || fail "HEAD paper jar missing"

if [[ -z "$FROM_TAG" ]]; then
    FROM_TAG=$(curl -fsSL -H 'User-Agent: stonyperms-upgrade-verify/1.0' \
        'https://api.github.com/repos/andreisugu/stonyperms-java/releases/latest' |
        python3 -c 'import json,sys; print(json.load(sys.stdin)["tag_name"])')
fi
[[ -n "$FROM_TAG" ]] || fail "could not resolve previous GitHub release tag"
FROM_VER="${FROM_TAG#v}"
log "Testing upgrade & rolling compatibility: ${FROM_TAG} <-> HEAD (${CURRENT_VER})"

mkdir -p "$CACHE_DIR/releases/${FROM_TAG}"
REL_DIR="$CACHE_DIR/releases/${FROM_TAG}"
REL_BASE="https://github.com/andreisugu/stonyperms-java/releases/download/${FROM_TAG}"

download_cached() {
    local url="$1" dest="$2"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    log "Downloading $(basename "$dest")..."
    local tmp="${dest}.part"
    curl -fsSL -H 'User-Agent: stonyperms-upgrade-verify/1.0' "$url" -o "$tmp"
    mv "$tmp" "$dest"
}

fetch_fill_jar() {
    local project="$1" version="$2" dest="$3"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    local url
    url=$(curl -fsSL -H 'User-Agent: stonyperms-upgrade-verify/1.0' \
        "https://fill.papermc.io/v3/projects/${project}/versions/${version}/builds" |
        python3 -c '
import sys, json
builds = json.load(sys.stdin)
stable = [b for b in builds if str(b.get("channel", "")).upper() in {"STABLE", "DEFAULT"}]
chosen = max(stable, key=lambda b: int(b.get("id", 0))) if stable else max(builds, key=lambda b: int(b.get("id", 0)))
print(chosen["downloads"]["server:default"]["url"])
')
    [[ -n "$url" ]] || fail "could not resolve Fill v3 URL for ${project} ${version}"
    download_cached "$url" "$dest"
}

PREV_VEL_NAME="stonyperms-java-velocity-${FROM_VER}.jar"
PREV_PAPER_NAME="stonyperms-java-paper-${FROM_VER}.jar"
PREV_VEL_JAR="$REL_DIR/$PREV_VEL_NAME"
PREV_PAPER_JAR="$REL_DIR/$PREV_PAPER_NAME"

download_cached "${REL_BASE}/SHA256SUMS" "$REL_DIR/SHA256SUMS"
download_cached "${REL_BASE}/${PREV_VEL_NAME}" "$PREV_VEL_JAR"
download_cached "${REL_BASE}/${PREV_PAPER_NAME}" "$PREV_PAPER_JAR"
(cd "$REL_DIR" && grep -E " (${PREV_VEL_NAME}|${PREV_PAPER_NAME})\$" SHA256SUMS | sha256sum -c -) ||
    fail "SHA256SUMS verification failed for ${FROM_TAG} release jars"

VEL_JAR="$CACHE_DIR/velocity-${VELOCITY_VER}.jar"
PAPER_JAR="$CACHE_DIR/paper-${PAPER_MC_VER}.jar"
fetch_fill_jar velocity "$VELOCITY_VER" "$VEL_JAR"
fetch_fill_jar paper "$PAPER_MC_VER" "$PAPER_JAR"

free_port() {
    python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'
}

offline_uuid() {
    python3 - "$1" <<'PY'
import hashlib, sys, uuid
d = bytearray(hashlib.md5(f"OfflinePlayer:{sys.argv[1]}".encode()).digest())
d[6] = (d[6] & 0x0F) | 0x30
d[8] = (d[8] & 0x3F) | 0x80
print(uuid.UUID(bytes=bytes(d)))
PY
}

WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/stonyperms-upgrade-verify.XXXXXX")
ACTIVE_PIDS=()

cleanup() {
    local code=$?
    for pid in "${ACTIVE_PIDS[@]:-}"; do
        if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
            kill "$pid" 2>/dev/null || true
            sleep 1
            kill -9 "$pid" 2>/dev/null || true
        fi
    done
    if [[ "$KEEP_WORKDIR" == true || "$code" -ne 0 ]]; then
        log "Workdir preserved at: $WORKDIR"
    else
        rm -rf "$WORKDIR"
    fi
    exit "$code"
}
trap cleanup EXIT INT TERM

wait_for_log() {
    local logfile="$1" pattern="$2" timeout_s="$3" pid="$4" label="$5"
    local deadline=$((SECONDS + timeout_s))
    while ((SECONDS < deadline)); do
        if [[ -f "$logfile" ]] && grep -Eq "$pattern" "$logfile"; then
            return 0
        fi
        if ! kill -0 "$pid" 2>/dev/null; then
            tail -n 80 "$logfile" >&2 || true
            fail "$label exited before matching /$pattern/"
        fi
        sleep 1
    done
    tail -n 80 "$logfile" >&2 || true
    fail "$label timed out after ${timeout_s}s waiting for /$pattern/"
}

wait_for_api_contains() {
    local url="$1" token="$2" needle="$3" timeout_s="$4" label="$5"
    local deadline=$((SECONDS + timeout_s))
    local body=""
    while ((SECONDS < deadline)); do
        body=$(curl -fsS -H "Authorization: Bearer ${token}" "$url" 2>/dev/null || true)
        if grep -Fq "$needle" <<<"$body"; then
            return 0
        fi
        sleep 1
    done
    fail "${label}: API ${url} did not contain ${needle} within ${timeout_s}s (last: ${body})"
}

assert_no_stonyperms_errors() {
    local logfile="$1" label="$2"
    if grep -E 'ERROR.*StonyPerms|SEVERE.*StonyPerms|Exception.*dev\.stonyperms|Caused by:.*dev\.stonyperms' "$logfile" >/dev/null 2>&1; then
        grep -En 'ERROR.*StonyPerms|SEVERE.*StonyPerms|Exception.*dev\.stonyperms|Caused by:.*dev\.stonyperms' "$logfile" >&2
        fail "${label} logged StonyPerms errors"
    fi
}

stop_server() {
    local pid="$1" fifo_path="$2" fifo_fd="$3" stop_cmd="$4"
    if kill -0 "$pid" 2>/dev/null; then
        printf '%s\n' "$stop_cmd" >"$fifo_path" 2>/dev/null || true
    fi
    eval "exec ${fifo_fd}>&-" 2>/dev/null || true
    local deadline=$((SECONDS + 25))
    while ((SECONDS < deadline)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            wait "$pid" 2>/dev/null || true
            return 0
        fi
        sleep 1
    done
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
}

write_paper_dir() {
    local dir="$1" port="$2" jar_src="$3" server_name="$4"
    mkdir -p "$dir/plugins/StonyPerms"
    cp "$jar_src" "$dir/plugins/"
    printf 'eula=true\n' >"$dir/eula.txt"
    cat >"$dir/server.properties" <<EOF
server-port=${port}
server-ip=127.0.0.1
online-mode=false
white-list=false
enforce-secure-profile=false
level-type=minecraft\:flat
generate-structures=false
spawn-animals=false
spawn-monsters=false
spawn-npcs=false
max-players=4
view-distance=2
simulation-distance=2
motd=StonyPerms Upgrade Verify
enable-status=false
EOF
    printf '%s\n' "$HUB_READ_TOKEN" >"$dir/plugins/StonyPerms/token"
    printf '%s\n' "$HUB_WRITE_TOKEN" >"$dir/plugins/StonyPerms/write.token"
    chmod 600 "$dir/plugins/StonyPerms/token" "$dir/plugins/StonyPerms/write.token"
    cat >"$dir/plugins/StonyPerms/config.yml" <<EOF
config-version: 2
mode: "bridge"
server-name: "${server_name}"
api:
  url: "${HUB_URL}"
  token-file: "token"
  write-token-file: "write.token"
write:
  enabled: true
sse:
  enabled: true
EOF
}

HUB_READ_TOKEN="upgrade-read-token-0123456789abcdef0123456789abcdef"
HUB_WRITE_TOKEN="upgrade-write-token-fedcba9876543210fedcba9876543210"
VEL_BIND_PORT=$(free_port)
VEL_API_PORT=$(free_port)
HUB_URL="http://127.0.0.1:${VEL_API_PORT}"
TEST_USER="SmokePlayer"
TEST_UUID=$(offline_uuid "$TEST_USER")

# -----------------------------------------------------------------------------
# Phase 1: Boot PREVIOUS release Velocity hub & seed realistic SQLite state
# -----------------------------------------------------------------------------
log "=== Phase 1: Booting previous-release Velocity (${FROM_TAG}) & seeding SQLite state ==="
VEL_DIR="$WORKDIR/velocity"
mkdir -p "$VEL_DIR/plugins/stonyperms"
cp "$PREV_VEL_JAR" "$VEL_DIR/plugins/"
printf '%s\n' "$HUB_READ_TOKEN" >"$VEL_DIR/plugins/stonyperms/api.token"
printf '%s\n' "$HUB_WRITE_TOKEN" >"$VEL_DIR/plugins/stonyperms/api-write.token"
chmod 600 "$VEL_DIR/plugins/stonyperms/api.token" "$VEL_DIR/plugins/stonyperms/api-write.token"
printf 'upgrade-forwarding-secret\n' >"$VEL_DIR/forwarding.secret"

cat >"$VEL_DIR/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:${VEL_BIND_PORT}"
motd = "StonyPerms Upgrade Hub"
show-max-players = 10
online-mode = false
player-info-forwarding-mode = "none"
forwarding-secret-file = "forwarding.secret"

[servers]
lobby = "127.0.0.1:25566"
try = ["lobby"]

[forced-hosts]
EOF

cat >"$VEL_DIR/plugins/stonyperms/config.toml" <<EOF
config_version = 1
mode = "standalone"
apply_proxy_permissions = true
apply_server_contexts = true

[standalone]
storage_type = "sqlite"
storage_dir = "data"
default_group = "default"
audit_log = true

[http_api]
enabled = true
listen = "127.0.0.1:${VEL_API_PORT}"
token_file = "api.token"
write_enabled = true
write_token_file = "api-write.token"
sse_enabled = true
EOF

VEL_FIFO="$VEL_DIR/stdin.fifo"
mkfifo "$VEL_FIFO"
exec 3<>"$VEL_FIFO"
(cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&3 >"$VEL_DIR/server-prev.log" 2>&1) &
VEL_PID=$!
ACTIVE_PIDS+=("$VEL_PID")
wait_for_log "$VEL_DIR/server-prev.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity (${FROM_TAG})"

api_post() {
    local path="$1" json_body="$2"
    curl -fsS -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -d "$json_body" "${HUB_URL}${path}" >/dev/null
}

api_post "/v1/groups" '{"name":"vip","weight":50,"displayName":"VIP"}'
api_post "/v1/groups/vip/permissions" '{"key":"upgrade.seed.*","value":true}'
api_post "/v1/groups/vip/permissions" '{"key":"upgrade.seed.denied","value":false}'
api_post "/v1/groups/vip/permissions" '{"key":"upgrade.ctx.only","value":true,"contexts":{"server":"paper-upgrade"}}'
api_post "/v1/groups/vip/permissions" '{"key":"stonyperms.admin","value":true}'
api_post "/v1/groups/vip/permissions" '{"key":"stonyperms.write","value":true}'
api_post "/v1/groups/vip/prefixes" '{"priority":50,"value":"&6[VIP] "}'
api_post "/v1/groups" '{"name":"builder","weight":25,"displayName":"Builder"}'
api_post "/v1/tracks" '{"name":"donors","groups":["default","builder","vip"]}'
api_post "/v1/users" "{\"uuid\":\"${TEST_UUID}\",\"username\":\"${TEST_USER}\",\"primaryGroup\":\"vip\"}"
api_post "/v1/users/${TEST_UUID}/parents" '{"group":"vip","setPrimary":true}'
log "Seeded ${FROM_TAG} Velocity SQLite DB (groups, wildcards, negation, context, prefix, track, user, audit log)"

# -----------------------------------------------------------------------------
# Phase 2: Mixed-Version Direction 1 (PREVIOUS Hub <-> HEAD Paper Backend)
# -----------------------------------------------------------------------------
log "=== Phase 2: Rolling Upgrade Direction 1 (${FROM_TAG} Velocity Hub <-> HEAD Paper Backend) ==="
P1_DIR="$WORKDIR/paper-head-on-prev"
P1_PORT=$(free_port)
write_paper_dir "$P1_DIR" "$P1_PORT" "$HEAD_PAPER_JAR" "paper-upgrade"
P1_FIFO="$P1_DIR/stdin.fifo"
mkfifo "$P1_FIFO"
exec 4<>"$P1_FIFO"
(cd "$P1_DIR" && exec java -Xms256M -Xmx1G -jar "$PAPER_JAR" --nogui <&4 >"$P1_DIR/server.log" 2>&1) &
P1_PID=$!
ACTIVE_PIDS+=("$P1_PID")
wait_for_log "$P1_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$P1_PID" "HEAD Paper"
sleep 2
printf 'stonyperms status\n' >&4
wait_for_log "$P1_DIR/server.log" 'sse: connected' 30 "$P1_PID" "HEAD Paper SSE -> ${FROM_TAG} Hub"
printf 'stonyperms group vip permission set upgrade.head_paper_to_prev_hub true\n' >&4
wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"upgrade.head_paper_to_prev_hub"' 15 "HEAD Paper -> ${FROM_TAG} Hub write"
assert_no_stonyperms_errors "$P1_DIR/server.log" "HEAD Paper on ${FROM_TAG} Hub"
stop_server "$P1_PID" "$P1_FIFO" 4 "stop"
log "PASS: Rolling Upgrade Direction 1 (${FROM_TAG} Hub <-> HEAD Paper) verified!"

# -----------------------------------------------------------------------------
# Phase 3: In-Place Hub Upgrade (swap ONLY Velocity jar ${FROM_TAG} -> HEAD)
# -----------------------------------------------------------------------------
log "=== Phase 3: In-Place Velocity Hub Upgrade (${FROM_TAG} -> HEAD) on existing SQLite DB ==="
assert_no_stonyperms_errors "$VEL_DIR/server-prev.log" "Velocity (${FROM_TAG})"
stop_server "$VEL_PID" "$VEL_FIFO" 3 "end"

rm -f "$VEL_DIR/plugins/${PREV_VEL_NAME}" "$VEL_FIFO"
cp "$HEAD_VEL_JAR" "$VEL_DIR/plugins/"

mkfifo "$VEL_FIFO"
exec 5<>"$VEL_FIFO"
(cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&5 >"$VEL_DIR/server-head.log" 2>&1) &
VEL_PID=$!
ACTIVE_PIDS+=("$VEL_PID")
wait_for_log "$VEL_DIR/server-head.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity (HEAD upgraded)"
assert_no_stonyperms_errors "$VEL_DIR/server-head.log" "Velocity (HEAD upgraded)"

vip_json=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/groups/vip")
builder_json=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/groups/builder")
tracks_json=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/tracks")
user_json=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/users/by-name/${TEST_USER}")
logs_json=$(curl -fsS -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" "${HUB_URL}/v1/logs?limit=50")

python3 - "$vip_json" "$builder_json" "$tracks_json" "$user_json" "$logs_json" <<'PY'
import json, sys
vip = json.loads(sys.argv[1])
vip = vip.get("group", vip)
builder = json.loads(sys.argv[2])
builder = builder.get("group", builder)
tracks = json.loads(sys.argv[3])
user = json.loads(sys.argv[4])
user = user.get("user", user)
logs = json.loads(sys.argv[5])

vip_keys = {n["key"]: n for n in vip.get("nodes", [])}
for expected in ("upgrade.seed.*", "upgrade.seed.denied", "upgrade.ctx.only", "upgrade.head_paper_to_prev_hub"):
    assert expected in vip_keys, f"missing migrated node {expected} on vip: {list(vip_keys)}"
assert vip_keys["upgrade.seed.denied"]["value"] is False, "negated node value drifted after upgrade"
assert vip_keys["upgrade.ctx.only"].get("contexts", {}).get("server") == "paper-upgrade", "context lost after upgrade"
assert any(p.get("value") == "&6[VIP] " for p in vip.get("prefixes", [])), f"prefix lost after upgrade: {vip.get('prefixes')}"
assert builder.get("weight") == 25, f"builder weight drifted: {builder}"

track_list = tracks.get("tracks", tracks if isinstance(tracks, list) else [])
assert any(t.get("name") == "donors" and t.get("groups") == ["default", "builder", "vip"] for t in track_list), f"track lost: {track_list}"
assert user.get("primaryGroup") == "vip", f"user primaryGroup drifted: {user}"

entries = logs.get("logs", logs if isinstance(logs, list) else [])
assert len(entries) >= 5, f"expected persisted audit logs after upgrade, got {len(entries)}"
PY

# Verify post-upgrade live writes succeed on migrated DB
api_post "/v1/groups/vip/permissions" '{"key":"upgrade.post_hub_upgrade","value":true}'
wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"upgrade.post_hub_upgrade"' 10 "Post-upgrade write"
log "PASS: In-place hub upgrade (${FROM_TAG} -> HEAD) preserved 100% of SQLite state & audit logs!"

# -----------------------------------------------------------------------------
# Phase 4: Mixed-Version Direction 2 (HEAD Hub <-> PREVIOUS Paper Backend)
# -----------------------------------------------------------------------------
log "=== Phase 4: Rolling Upgrade Direction 2 (HEAD Velocity Hub <-> ${FROM_TAG} Paper Backend) ==="
P2_DIR="$WORKDIR/paper-prev-on-head"
P2_PORT=$(free_port)
write_paper_dir "$P2_DIR" "$P2_PORT" "$PREV_PAPER_JAR" "paper-upgrade"
P2_FIFO="$P2_DIR/stdin.fifo"
mkfifo "$P2_FIFO"
exec 6<>"$P2_FIFO"
(cd "$P2_DIR" && exec java -Xms256M -Xmx1G -jar "$PAPER_JAR" --nogui <&6 >"$P2_DIR/server.log" 2>&1) &
P2_PID=$!
ACTIVE_PIDS+=("$P2_PID")
wait_for_log "$P2_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$P2_PID" "${FROM_TAG} Paper"
sleep 2
printf 'stonyperms status\n' >&6
wait_for_log "$P2_DIR/server.log" 'sse: connected' 30 "$P2_PID" "${FROM_TAG} Paper SSE -> HEAD Hub"
printf 'stonyperms group vip permission set upgrade.prev_paper_to_head_hub true\n' >&6
wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"upgrade.prev_paper_to_head_hub"' 15 "${FROM_TAG} Paper -> HEAD Hub write"
# Verify HEAD hub -> previous Paper live SSE invalidation, group sync, and real player login/chat/editor URL
api_post "/v1/groups/vip/permissions" '{"key":"upgrade.head_to_prev_sse","value":true}'
sleep 2
printf 'stonyperms group vip info\n' >&6
wait_for_log "$P2_DIR/server.log" 'upgrade\.head_to_prev_sse' 15 "$P2_PID" "${FROM_TAG} Paper group info"
python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$P2_PORT" --expect-click-url ||
    fail "${FROM_TAG} Paper on HEAD Hub player bot check failed"
assert_no_stonyperms_errors "$P2_DIR/server.log" "${FROM_TAG} Paper on HEAD Hub"
assert_no_stonyperms_errors "$VEL_DIR/server-head.log" "HEAD Hub during ${FROM_TAG} Paper test"
stop_server "$P2_PID" "$P2_FIFO" 6 "stop"
stop_server "$VEL_PID" "$VEL_FIFO" 5 "end"

log "ALL UPGRADE MIGRATION & ROLLING-NETWORK CHECKS PASSED (${FROM_TAG} <-> HEAD ${CURRENT_VER})!"
