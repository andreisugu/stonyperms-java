#!/usr/bin/env bash
#
# live-smoke.sh - headless real-server boot & end-to-end behavior smoke test for stonyperms-java.
#
# Downloads and caches official headless server runtimes for Velocity, Paper, Fabric, and NeoForge
# matching the exact versions pinned in this repository's Gradle build scripts, installs the built
# StonyPerms jars, boots each server headless (no Minecraft client needed), and exercises:
#   - Velocity 4.4.x standalone SQLite hub, auth tiers (401/403), idempotency replay & 409 conflict,
#     embedded StonyPermsWeb assets + live-save editor session round-trip, wildcard/negation/context
#     evaluation, ETag 304 caching, tracks/promotion, and SQLite persistence across full restart.
#   - Paper 26.4.x live bridge -> Velocity (SSE, cross-server write-back, user/group/search/editor CLI).
#   - Fabric 26.4.x live bridge -> Velocity (Jar-in-Jar, SSE, write-back, editor/log CLI).
#   - NeoForge 26.4.x live bridge -> Velocity (jarJar, active `stonyperms:handler` PermissionAPI,
#     SSE, write-back, tree/search/cross-network audit log CLI).
#
# Usage:
#   scripts/live-smoke.sh [--build] [--keep-workdir] [all|velocity|paper|fabric|neoforge...]
#
# Environment:
#   STONYPERMS_SMOKE_CACHE   cache dir for downloaded server jars (default: ~/.cache/stonyperms-live-smoke)
#   STONYPERMS_SMOKE_TIMEOUT per-server boot timeout in seconds (default: 180)
#
# Exit status: 0 all selected servers passed; 1 test or boot failure; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
CACHE_DIR="${STONYPERMS_SMOKE_CACHE:-$HOME/.cache/stonyperms-live-smoke}"
BOOT_TIMEOUT="${STONYPERMS_SMOKE_TIMEOUT:-180}"
BUILD_FIRST=false
KEEP_WORKDIR=false
TARGETS=()

usage() {
    cat <<'USAGE'
usage: scripts/live-smoke.sh [--build] [--keep-workdir] [all|velocity|paper|fabric|neoforge...]

Boots real headless Velocity, Paper, Fabric, and/or NeoForge servers with the built
StonyPerms jars and verifies startup, SQLite persistence, HTTP/SSE bridge sync,
cross-server writes, permission evaluation, Web UI live-save, and console commands.

  --build          run ./gradlew assemble before starting servers
  --keep-workdir   preserve the temporary runtime directory after completion
  -h, --help       show this message
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --build)
            BUILD_FIRST=true
            shift
            ;;
        --keep-workdir)
            KEEP_WORKDIR=true
            shift
            ;;
        all | velocity | paper | fabric | neoforge)
            TARGETS+=("$1")
            shift
            ;;
        *)
            printf 'live-smoke: unknown argument %s\n' "$1" >&2
            exit 2
            ;;
    esac
done

if [[ ${#TARGETS[@]} -eq 0 ]]; then
    TARGETS=(all)
fi

RUN_VELOCITY=false
RUN_PAPER=false
RUN_FABRIC=false
RUN_NEOFORGE=false
for t in "${TARGETS[@]}"; do
    case "$t" in
        all)
            RUN_VELOCITY=true
            RUN_PAPER=true
            RUN_FABRIC=true
            RUN_NEOFORGE=true
            ;;
        velocity) RUN_VELOCITY=true ;;
        paper) RUN_PAPER=true ;;
        fabric) RUN_FABRIC=true ;;
        neoforge) RUN_NEOFORGE=true ;;
    esac
done

extract_val() {
    local file="$1" key="$2"
    sed -nE "s/^[[:space:]]*val[[:space:]]+${key}[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "$file" | head -n 1
}

extract_dep_ver() {
    local file="$1" coord="$2"
    sed -nE "s/.*\"${coord}:([^\"]+)\".*/\1/p" "$file" | head -n 1
}

VELOCITY_VER=$(extract_val "$REPO_ROOT/velocity/build.gradle.kts" "velocityApiVersion")
PAPER_API_VER=$(extract_val "$REPO_ROOT/paper/build.gradle.kts" "paperApiVersion")
PAPER_MC_VER=$(printf '%s' "$PAPER_API_VER" | sed -E 's/^([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/')
FABRIC_MC_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "minecraftVersion")
FABRIC_LOADER_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "loaderVersion")
FABRIC_API_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "fabricApiVersion")
FABRIC_PERMS_VER=$(extract_dep_ver "$REPO_ROOT/fabric/build.gradle.kts" "me\.lucko:fabric-permissions-api")
NEOFORGE_VER=$(extract_val "$REPO_ROOT/neoforge/build.gradle.kts" "neoForgeVersion")
CURRENT_VER=$("$REPO_ROOT/scripts/git-version.sh")

log() {
    printf '[live-smoke] %s\n' "$*"
}

fail() {
    printf '[live-smoke] FAIL: %s\n' "$*" >&2
    exit 1
}

free_port() {
    python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'
}

find_module_jar() {
    local mod="$1"
    local exact="$REPO_ROOT/$mod/build/libs/stonyperms-java-${mod}-${CURRENT_VER}.jar"
    if [[ -f "$exact" ]]; then
        printf '%s' "$exact"
        return 0
    fi
    local jar
    jar=$(find "$REPO_ROOT/$mod/build/libs" -maxdepth 1 -type f -name "stonyperms-java-${mod}-*.jar" ! -name "*-sources.jar" -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n 1 | cut -d' ' -f2- || true)
    printf '%s' "$jar"
}

if [[ "$BUILD_FIRST" == true ]]; then
    log "Building all modules (./gradlew assemble --no-daemon)..."
    (cd "$REPO_ROOT" && ./gradlew assemble --no-daemon)
fi

for pair in "velocity:$RUN_VELOCITY" "paper:$RUN_PAPER" "fabric:$RUN_FABRIC" "neoforge:$RUN_NEOFORGE"; do
    mod="${pair%%:*}"
    enabled="${pair##*:}"
    if [[ "$enabled" == true && -z "$(find_module_jar "$mod")" ]]; then
        log "Built jar missing for :$mod; running ./gradlew :$mod:assemble --no-daemon..."
        (cd "$REPO_ROOT" && ./gradlew ":$mod:assemble" --no-daemon)
    fi
done

mkdir -p "$CACHE_DIR"
WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/stonyperms-live-smoke.XXXXXX")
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
            printf '\n--- %s log tail ---\n' "$label" >&2
            tail -n 80 "$logfile" >&2 || true
            fail "$label exited before matching /$pattern/"
        fi
        sleep 1
    done
    printf '\n--- %s log tail ---\n' "$label" >&2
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
    printf '\n--- %s last body (%s) ---\n%s\n' "$label" "$url" "$body" >&2
    fail "$label timed out waiting for '$needle' at $url"
}

assert_http_status() {
    local expected="$1" label="$2"
    shift 2
    local code
    code=$(curl -sS -o /dev/null -w '%{http_code}' "$@")
    [[ "$code" == "$expected" ]] || fail "$label: expected HTTP $expected, got HTTP $code"
}

assert_no_stonyperms_errors() {
    local logfile="$1" label="$2"
    if grep -Eiq '(\[.*ERROR.*\].*stonyperms|stonyperms.*(Exception|disabled:|failed to initialize|ClassNotFoundException|NoClassDefFoundError|NoSuchMethodError)|dev\.stonyperms\..*(Exception|Error))' "$logfile"; then
        printf '\n--- %s StonyPerms error lines ---\n' "$label" >&2
        grep -Ein '(stonyperms|dev\.stonyperms|Exception|ERROR)' "$logfile" | tail -n 60 >&2 || true
        fail "$label logged StonyPerms errors"
    fi
}

stop_server() {
    local pid="$1" fifo_path="$2" fifo_fd="$3" stop_cmd="$4" label="$5"
    if kill -0 "$pid" 2>/dev/null; then
        printf '%s\n' "$stop_cmd" >"$fifo_path" 2>/dev/null || true
    fi
    eval "exec ${fifo_fd}>&-" 2>/dev/null || true
    local deadline=$((SECONDS + 30))
    while ((SECONDS < deadline)); do
        if ! kill -0 "$pid" 2>/dev/null; then
            wait "$pid" 2>/dev/null || true
            return 0
        fi
        sleep 1
    done
    log "$label did not exit cleanly within 30s; terminating..."
    kill "$pid" 2>/dev/null || true
    sleep 2
    kill -9 "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
}

download_cached() {
    local url="$1" dest="$2"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    log "Downloading $(basename "$dest")..."
    local tmp="${dest}.part"
    curl -fsSL -H 'User-Agent: stonyperms-live-smoke/1.0' "$url" -o "$tmp"
    mv "$tmp" "$dest"
}

fetch_fill_jar() {
    local project="$1" version="$2" dest="$3"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    local url
    url=$(curl -fsSL -H 'User-Agent: stonyperms-live-smoke/1.0' \
        "https://fill.papermc.io/v3/projects/${project}/versions/${version}/builds/latest" |
        python3 -c "import sys,json; d=json.load(sys.stdin); print(d['downloads']['server:default']['url'])")
    [[ -n "$url" ]] || fail "could not resolve Fill v3 download URL for ${project} ${version}"
    download_cached "$url" "$dest"
}

write_mc_server_properties() {
    local dir="$1" port="$2"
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
motd=StonyPerms Live Smoke
enable-status=false
EOF
}

# -----------------------------------------------------------------------------
# 1. Velocity 4.4.x Proxy Hub (SQLite + Auth + Idempotency + Eval + Web Live-Save)
# -----------------------------------------------------------------------------
HUB_URL=""
HUB_READ_TOKEN="smoke-read-token-0123456789abcdef0123456789abcdef"
HUB_WRITE_TOKEN="smoke-write-token-fedcba9876543210fedcba9876543210"
VEL_PID=""
VEL_DIR=""
VEL_JAR=""
VEL_FIFO=""
SMOKE_USER_UUID=""

if [[ "$RUN_VELOCITY" == true ]]; then
    log "=== 1. Velocity ${VELOCITY_VER} (SQLite + HTTP/SSE Hub + Web UI + Eval + Idempotency) ==="
    VEL_JAR="$CACHE_DIR/velocity-${VELOCITY_VER}.jar"
    fetch_fill_jar velocity "$VELOCITY_VER" "$VEL_JAR"

    VEL_DIR="$WORKDIR/velocity"
    mkdir -p "$VEL_DIR/plugins/stonyperms"
    cp "$(find_module_jar velocity)" "$VEL_DIR/plugins/"

    VEL_BIND_PORT=$(free_port)
    VEL_API_PORT=$(free_port)
    HUB_URL="http://127.0.0.1:${VEL_API_PORT}"

    printf '%s\n' "$HUB_READ_TOKEN" >"$VEL_DIR/plugins/stonyperms/api.token"
    printf '%s\n' "$HUB_WRITE_TOKEN" >"$VEL_DIR/plugins/stonyperms/api-write.token"
    chmod 600 "$VEL_DIR/plugins/stonyperms/api.token" "$VEL_DIR/plugins/stonyperms/api-write.token"
    printf 'smoke-velocity-forwarding-secret\n' >"$VEL_DIR/forwarding.secret"

    cat >"$VEL_DIR/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:${VEL_BIND_PORT}"
motd = "StonyPerms Velocity Smoke"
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

    (cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&3 >"$VEL_DIR/server.log" 2>&1) &
    VEL_PID=$!
    ACTIVE_PIDS+=("$VEL_PID")

    wait_for_log "$VEL_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity"
    assert_no_stonyperms_errors "$VEL_DIR/server.log" "Velocity"

    log "Velocity: checking auth tiers (401 / 403), healthz, and embedded StonyPermsWeb..."
    assert_http_status 200 "Velocity /healthz" "${HUB_URL}/healthz"
    assert_http_status 401 "Velocity unauthenticated /v1/health" "${HUB_URL}/v1/health"
    assert_http_status 403 "Velocity read token on write route" \
        -X POST -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "Content-Type: application/json" \
        -d '{"name":"forbidden","weight":1}' "${HUB_URL}/v1/groups"

    health_body=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/health")
    grep -Fq '"status":"ok"' <<<"$health_body" || fail "Velocity /v1/health unexpected: $health_body"

    editor_html=$(curl -fsS "${HUB_URL}/editor")
    grep -Fq 'window.STONYPERMS_VERSION=' <<<"$editor_html" || fail "Velocity /editor missing injected version"
    [[ -n "$(curl -fsS "${HUB_URL}/app.js")" ]] || fail "Velocity /app.js empty"
    [[ -n "$(curl -fsS "${HUB_URL}/wiki-data.js")" ]] || fail "Velocity /wiki-data.js empty"

    log "Velocity: exercising /sp CLI (groups, wildcards, negation, contexts, prefix, meta, tracks)..."
    printf 'sp status\n' >&3
    wait_for_log "$VEL_DIR/server.log" 'storage=sqlite:' 20 "$VEL_PID" "Velocity"

    {
        printf 'sp group vip create 50\n'
        printf 'sp group vip permission set smoke.vip.* true\n'
        printf 'sp group vip permission set smoke.vip.denied false\n'
        printf 'sp group vip permission set smoke.paper.only true server=paper-smoke\n'
        printf 'sp group vip permission set stonyperms.admin true\n'
        printf 'sp group vip permission set stonyperms.write true\n'
        printf 'sp group vip prefix set 50 &6[VIP]_\n'
        printf 'sp group vip meta set rank gold\n'
        printf 'sp track donors create default vip\n'
    } >&3
    wait_for_api_contains "${HUB_URL}/v1/tracks" "$HUB_READ_TOKEN" '"donors"' 15 "Velocity /v1/tracks"

    log "Velocity: testing Idempotency-Key create, replay, and 409 conflict..."
    SMOKE_EXPECTED_UUID=$(python3 -c 'import hashlib,uuid; d=bytearray(hashlib.md5(b"OfflinePlayer:SmokePlayer").digest()); d[6]=(d[6]&0x0f)|0x30; d[8]=(d[8]&0x3f)|0x80; print(uuid.UUID(bytes=bytes(d)))')
    idem_headers="$WORKDIR/idem.headers"
    user_body=$(curl -fsS -D "$idem_headers" -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -H "X-StonyPerms-Actor: smoke-suite" \
        -H "Idempotency-Key: smoke-create-user-1" \
        -d "{\"uuid\":\"${SMOKE_EXPECTED_UUID}\",\"username\":\"SmokePlayer\",\"primaryGroup\":\"default\",\"createOffline\":true}" \
        "${HUB_URL}/v1/users")
    SMOKE_USER_UUID=$(python3 -c 'import sys,json; d=json.load(sys.stdin); print(d.get("user",{}).get("uuid",""))' <<<"$user_body")
    [[ "$SMOKE_USER_UUID" == "$SMOKE_EXPECTED_UUID" ]] || fail "Velocity POST /v1/users UUID mismatch: got '$SMOKE_USER_UUID', expected '$SMOKE_EXPECTED_UUID' ($user_body)"

    replay_headers="$WORKDIR/replay.headers"
    curl -fsS -D "$replay_headers" -o /dev/null -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -H "X-StonyPerms-Actor: smoke-suite" \
        -H "Idempotency-Key: smoke-create-user-1" \
        -d "{\"uuid\":\"${SMOKE_EXPECTED_UUID}\",\"username\":\"SmokePlayer\",\"primaryGroup\":\"default\",\"createOffline\":true}" \
        "${HUB_URL}/v1/users"
    grep -iq 'X-Idempotency-Replayed: *true' "$replay_headers" ||
        fail "Velocity did not set X-Idempotency-Replayed: true on replay"

    assert_http_status 409 "Velocity Idempotency-Key conflict" \
        -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -H "Idempotency-Key: smoke-create-user-1" \
        -d '{"username":"OtherPlayer","primaryGroup":"default","createOffline":true}' \
        "${HUB_URL}/v1/users"

    log "Velocity: promoting SmokePlayer on track 'donors' and verifying evaluation + ETag 304..."
    printf 'sp user SmokePlayer promote donors\n' >&3
    wait_for_api_contains "${HUB_URL}/v1/users/${SMOKE_USER_UUID}" "$HUB_READ_TOKEN" '"vip"' 15 "Velocity promote"

    check_true=$(curl -fsS -X POST -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"uuid\":\"${SMOKE_USER_UUID}\",\"permission\":\"smoke.vip.fly\",\"contexts\":{\"server\":\"paper-smoke\"}}" \
        "${HUB_URL}/v1/check")
    check_denied=$(curl -fsS -X POST -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"uuid\":\"${SMOKE_USER_UUID}\",\"permission\":\"smoke.vip.denied\",\"contexts\":{\"server\":\"paper-smoke\"}}" \
        "${HUB_URL}/v1/check")
    check_ctx_hit=$(curl -fsS -X POST -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"uuid\":\"${SMOKE_USER_UUID}\",\"permission\":\"smoke.paper.only\",\"contexts\":{\"server\":\"paper-smoke\"}}" \
        "${HUB_URL}/v1/check")
    check_ctx_miss=$(curl -fsS -X POST -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "Content-Type: application/json" \
        -d "{\"uuid\":\"${SMOKE_USER_UUID}\",\"permission\":\"smoke.paper.only\",\"contexts\":{\"server\":\"fabric-smoke\"}}" \
        "${HUB_URL}/v1/check")

    python3 - "$check_true" "$check_denied" "$check_ctx_hit" "$check_ctx_miss" <<'PY'
import json, sys
vals = [json.loads(s)["value"] for s in sys.argv[1:]]
assert vals == ["true", "false", "true", "undefined"], f"unexpected check results: {vals}"
PY

    snap_headers="$WORKDIR/snap.headers"
    snap_body=$(curl -fsS -D "$snap_headers" -H "Authorization: Bearer ${HUB_READ_TOKEN}" \
        "${HUB_URL}/v1/players/${SMOKE_USER_UUID}?server=paper-smoke")
    python3 - "$snap_body" <<'PY'
import json, sys
s = json.loads(sys.argv[1])
assert s["user"]["prefix"] == "&6[VIP]_", f"prefix mismatch: {s['user']}"
assert s["user"]["meta"].get("rank") == "gold", f"meta mismatch: {s['user']}"
PY
    etag=$(awk 'tolower($1)=="etag:" { gsub(/\r/, "", $2); print $2; exit }' "$snap_headers")
    [[ -n "$etag" ]] || fail "Velocity /v1/players snapshot missing ETag header"
    assert_http_status 304 "Velocity ETag 304 Not Modified" \
        -H "Authorization: Bearer ${HUB_READ_TOKEN}" -H "If-None-Match: ${etag}" \
        "${HUB_URL}/v1/players/${SMOKE_USER_UUID}?server=paper-smoke"

    log "Velocity: testing StonyPermsWeb Live-Save editor session round-trip..."
    session_json=$(curl -fsS -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -d '{"actor":"smoke-suite","cmdLabel":"sp","filter":"all"}' \
        "${HUB_URL}/v1/editor/sessions")
    session_token=$(python3 -c 'import sys,json; print(json.load(sys.stdin)["token"])' <<<"$session_json")
    [[ -n "$session_token" ]] || fail "Velocity editor session missing token: $session_json"

    editor_payload=$(curl -fsS "${HUB_URL}/v1/editor/sessions/${session_token}")
    save_payload=$(python3 - "$editor_payload" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
snap = data.get("snapshot") or data
groups = list(snap.get("groups", []))
groups.append({
    "name": "builder",
    "weight": 25,
    "displayName": "&bBuilder",
    "nodes": [{"key": "smoke.websave", "value": True}]
})
print(json.dumps({"groups": groups, "tracks": snap.get("tracks", []), "users": snap.get("users", [])}))
PY
)
    save_resp=$(curl -fsS -X POST -H "Content-Type: application/json" -d "$save_payload" \
        "${HUB_URL}/v1/editor/sessions/${session_token}/save")
    grep -Fq '"applyCode":"sp_' <<<"$save_resp" || fail "Velocity live-save unexpected response: $save_resp"
    wait_for_api_contains "${HUB_URL}/v1/groups/builder" "$HUB_READ_TOKEN" '"smoke.websave"' 10 "Velocity live-save group"

    assert_no_stonyperms_errors "$VEL_DIR/server.log" "Velocity"
    log "PASS: Velocity ${VELOCITY_VER} (SQLite + Auth + Idempotency + Eval + ETag + Web Live-Save)"
fi

# -----------------------------------------------------------------------------
# 2. Paper 26.4.x Real Server (Bridge -> Velocity: SSE, Write-Back, CLI)
# -----------------------------------------------------------------------------
if [[ "$RUN_PAPER" == true ]]; then
    log "=== 2. Paper ${PAPER_MC_VER} ($( [[ -n "$HUB_URL" ]] && echo "Bridge -> Velocity Hub" || echo "Standalone SQLite" )) ==="
    PAPER_JAR="$CACHE_DIR/paper-${PAPER_MC_VER}.jar"
    fetch_fill_jar paper "$PAPER_MC_VER" "$PAPER_JAR"

    PAPER_DIR="$WORKDIR/paper"
    mkdir -p "$PAPER_DIR/plugins/StonyPerms"
    cp "$(find_module_jar paper)" "$PAPER_DIR/plugins/"
    PAPER_PORT=$(free_port)
    write_mc_server_properties "$PAPER_DIR" "$PAPER_PORT"

    if [[ -n "$HUB_URL" ]]; then
        printf '%s\n' "$HUB_READ_TOKEN" >"$PAPER_DIR/plugins/StonyPerms/token"
        printf '%s\n' "$HUB_WRITE_TOKEN" >"$PAPER_DIR/plugins/StonyPerms/write.token"
        chmod 600 "$PAPER_DIR/plugins/StonyPerms/token" "$PAPER_DIR/plugins/StonyPerms/write.token"
        cat >"$PAPER_DIR/plugins/StonyPerms/config.yml" <<EOF
config-version: 2
mode: "bridge"
server-name: "paper-smoke"
api:
  url: "${HUB_URL}"
  token-file: "token"
  write-token-file: "write.token"
write:
  enabled: true
sse:
  enabled: true
EOF
    else
        cat >"$PAPER_DIR/plugins/StonyPerms/config.yml" <<'EOF'
config-version: 2
mode: "standalone"
server-name: "paper-smoke"
standalone:
  storage-type: "sqlite"
  storage-dir: "data"
EOF
    fi

    PAPER_FIFO="$PAPER_DIR/stdin.fifo"
    mkfifo "$PAPER_FIFO"
    exec 4<>"$PAPER_FIFO"

    (cd "$PAPER_DIR" && exec java -Xms256M -Xmx1G -jar "$PAPER_JAR" --nogui <&4 >"$PAPER_DIR/server.log" 2>&1) &
    PAPER_PID=$!
    ACTIVE_PIDS+=("$PAPER_PID")

    wait_for_log "$PAPER_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$PAPER_PID" "Paper"
    sleep 2
    printf 'stonyperms status\n' >&4
    if [[ -n "$HUB_URL" ]]; then
        wait_for_log "$PAPER_DIR/server.log" 'sse: connected' 30 "$PAPER_PID" "Paper"
        printf 'stonyperms group list\n' >&4
        wait_for_log "$PAPER_DIR/server.log" 'builder' 20 "$PAPER_PID" "Paper"

        # Cross-server write-back from Paper -> Velocity
        printf 'stonyperms group vip permission set smoke.from.paper true\n' >&4
        wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"smoke.from.paper"' 15 "Paper -> Velocity write"

        # User info, search, and live editor session from Paper
        printf 'stonyperms user SmokePlayer info\n' >&4
        wait_for_log "$PAPER_DIR/server.log" 'SmokePlayer' 15 "$PAPER_PID" "Paper user info"
        printf 'stonyperms search smoke.from.paper\n' >&4
        wait_for_log "$PAPER_DIR/server.log" 'group.*vip|vip.*smoke\.from\.paper' 15 "$PAPER_PID" "Paper search"
        printf 'stonyperms editor\n' >&4
        wait_for_log "$PAPER_DIR/server.log" '/editor\?session=' 15 "$PAPER_PID" "Paper editor URL"

        # Real MC 26.4.1 headless player login, tablist/team prefix, formatted chat, & non-OP clickable /stonyperms editor
        python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$PAPER_PORT" --expect-click-url ||
            fail "Paper MC 26.4.1 headless player bot test failed"
    else
        wait_for_log "$PAPER_DIR/server.log" 'StonyPerms' 20 "$PAPER_PID" "Paper"
        printf 'sp group solo create 10\n' >&4
        printf 'sp group list\n' >&4
        wait_for_log "$PAPER_DIR/server.log" 'solo' 15 "$PAPER_PID" "Paper standalone /sp"
    fi
    assert_no_stonyperms_errors "$PAPER_DIR/server.log" "Paper"
    stop_server "$PAPER_PID" "$PAPER_FIFO" 4 "stop" "Paper"
    log "PASS: Paper ${PAPER_MC_VER} (Bridge SSE + Write-Back + User/Search/Editor CLI)"
fi

# -----------------------------------------------------------------------------
# 3. Fabric 26.4.x Real Server (Bridge -> Velocity: SSE, Write-Back, CLI)
# -----------------------------------------------------------------------------
if [[ "$RUN_FABRIC" == true ]]; then
    log "=== 3. Fabric ${FABRIC_MC_VER} ($( [[ -n "$HUB_URL" ]] && echo "Bridge -> Velocity Hub" || echo "Standalone SQLite" )) ==="
    FABRIC_INSTALLER_VER=$(curl -fsSL 'https://meta.fabricmc.net/v2/versions/installer' |
        python3 -c 'import sys,json; print(json.load(sys.stdin)[0]["version"])')
    FABRIC_SERVER_JAR="$CACHE_DIR/fabric-server-${FABRIC_MC_VER}-${FABRIC_LOADER_VER}-${FABRIC_INSTALLER_VER}.jar"
    FABRIC_API_JAR="$CACHE_DIR/fabric-api-${FABRIC_API_VER}.jar"
    FABRIC_PERMS_JAR="$CACHE_DIR/fabric-permissions-api-${FABRIC_PERMS_VER}.jar"

    download_cached "https://meta.fabricmc.net/v2/versions/loader/${FABRIC_MC_VER}/${FABRIC_LOADER_VER}/${FABRIC_INSTALLER_VER}/server/jar" "$FABRIC_SERVER_JAR"
    download_cached "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/${FABRIC_API_VER}/fabric-api-${FABRIC_API_VER}.jar" "$FABRIC_API_JAR"
    download_cached "https://repo1.maven.org/maven2/me/lucko/fabric-permissions-api/${FABRIC_PERMS_VER}/fabric-permissions-api-${FABRIC_PERMS_VER}.jar" "$FABRIC_PERMS_JAR"

    FABRIC_DIR="$WORKDIR/fabric"
    mkdir -p "$FABRIC_DIR/mods" "$FABRIC_DIR/config"
    cp "$FABRIC_API_JAR" "$FABRIC_PERMS_JAR" "$(find_module_jar fabric)" "$FABRIC_DIR/mods/"
    FABRIC_PORT=$(free_port)
    write_mc_server_properties "$FABRIC_DIR" "$FABRIC_PORT"

    if [[ -n "$HUB_URL" ]]; then
        printf '%s\n' "$HUB_READ_TOKEN" >"$FABRIC_DIR/config/token"
        printf '%s\n' "$HUB_WRITE_TOKEN" >"$FABRIC_DIR/config/write.token"
        chmod 600 "$FABRIC_DIR/config/token" "$FABRIC_DIR/config/write.token"
        cat >"$FABRIC_DIR/config/stonyperms.json" <<EOF
{
  "configVersion": 2,
  "mode": "bridge",
  "serverName": "fabric-smoke",
  "api": {
    "url": "${HUB_URL}",
    "tokenFile": "token",
    "writeTokenFile": "write.token"
  },
  "write": { "enabled": true },
  "sse": { "enabled": true }
}
EOF
    else
        cat >"$FABRIC_DIR/config/stonyperms.json" <<'EOF'
{
  "configVersion": 2,
  "mode": "standalone",
  "serverName": "fabric-smoke",
  "standalone": {
    "storageType": "sqlite",
    "storageDir": "stonyperms/data"
  }
}
EOF
    fi

    FABRIC_FIFO="$FABRIC_DIR/stdin.fifo"
    mkfifo "$FABRIC_FIFO"
    exec 5<>"$FABRIC_FIFO"

    (cd "$FABRIC_DIR" && exec java -Xms256M -Xmx1G -jar "$FABRIC_SERVER_JAR" nogui <&5 >"$FABRIC_DIR/server.log" 2>&1) &
    FABRIC_PID=$!
    ACTIVE_PIDS+=("$FABRIC_PID")

    wait_for_log "$FABRIC_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$FABRIC_PID" "Fabric"
    sleep 2
    printf 'stonyperms status\n' >&5
    if [[ -n "$HUB_URL" ]]; then
        wait_for_log "$FABRIC_DIR/server.log" 'sse=connected.*lastError=none|lastError=none.*sse=connected' 30 "$FABRIC_PID" "Fabric"
        printf 'stonyperms group list\n' >&5
        wait_for_log "$FABRIC_DIR/server.log" 'builder' 20 "$FABRIC_PID" "Fabric"

        # Cross-server write-back from Fabric -> Velocity
        printf 'stonyperms group vip permission set smoke.from.fabric true\n' >&5
        wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"smoke.from.fabric"' 15 "Fabric -> Velocity write"

        # User info, search, editor, and audit log CLI
        printf 'stonyperms user SmokePlayer info\n' >&5
        wait_for_log "$FABRIC_DIR/server.log" 'SmokePlayer' 15 "$FABRIC_PID" "Fabric user info"
        printf 'stonyperms editor\n' >&5
        wait_for_log "$FABRIC_DIR/server.log" '/editor\?session=' 15 "$FABRIC_PID" "Fabric editor URL"
        printf 'stonyperms log 10\n' >&5
        wait_for_log "$FABRIC_DIR/server.log" 'smoke\.from\.paper|smoke\.from\.fabric' 15 "$FABRIC_PID" "Fabric audit log"

        # Real MC 26.4.1 headless player login, scoreboard team prefix, formatted chat, & non-OP clickable /stonyperms editor
        python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$FABRIC_PORT" --expect-click-url ||
            fail "Fabric MC 26.4.1 headless player bot test failed"
    else
        wait_for_log "$FABRIC_DIR/server.log" 'lastError=none' 20 "$FABRIC_PID" "Fabric"
        printf 'sp group solo create 10\n' >&5
        printf 'sp group list\n' >&5
        wait_for_log "$FABRIC_DIR/server.log" 'solo' 15 "$FABRIC_PID" "Fabric standalone /sp"
    fi
    assert_no_stonyperms_errors "$FABRIC_DIR/server.log" "Fabric"
    stop_server "$FABRIC_PID" "$FABRIC_FIFO" 5 "stop" "Fabric"
    log "PASS: Fabric ${FABRIC_MC_VER} (Bridge SSE + Write-Back + Editor/Log CLI)"
fi

# -----------------------------------------------------------------------------
# 4. NeoForge 26.4.x Real Server (stonyperms:handler + Bridge -> Velocity)
# -----------------------------------------------------------------------------
if [[ "$RUN_NEOFORGE" == true ]]; then
    log "=== 4. NeoForge ${NEOFORGE_VER} (stonyperms:handler + $( [[ -n "$HUB_URL" ]] && echo "Bridge -> Velocity Hub" || echo "Standalone SQLite" )) ==="
    NEO_INSTALLER="$CACHE_DIR/neoforge-${NEOFORGE_VER}-installer.jar"
    NEO_BASE="$CACHE_DIR/neoforge-server-${NEOFORGE_VER}"
    download_cached "https://maven.neoforged.net/releases/net/neoforged/neoforge/${NEOFORGE_VER}/neoforge-${NEOFORGE_VER}-installer.jar" "$NEO_INSTALLER"

    if [[ ! -x "$NEO_BASE/run.sh" ]]; then
        log "Installing NeoForge ${NEOFORGE_VER} headless server into cache..."
        mkdir -p "$NEO_BASE"
        (cd "$NEO_BASE" && java -jar "$NEO_INSTALLER" --installServer >"$NEO_BASE/install.log" 2>&1) || {
            tail -n 60 "$NEO_BASE/install.log" >&2 || true
            fail "NeoForge --installServer failed"
        }
        chmod +x "$NEO_BASE/run.sh"
    fi

    NEO_DIR="$WORKDIR/neoforge"
    mkdir -p "$NEO_DIR/mods" "$NEO_DIR/config"
    ln -s "$NEO_BASE/libraries" "$NEO_DIR/libraries"
    cp "$NEO_BASE/run.sh" "$NEO_DIR/run.sh"
    printf '%s\n' "-Xms256M" "-Xmx1G" >"$NEO_DIR/user_jvm_args.txt"
    cp "$(find_module_jar neoforge)" "$NEO_DIR/mods/"
    NEO_PORT=$(free_port)
    write_mc_server_properties "$NEO_DIR" "$NEO_PORT"

    # Activate StonyPerms as NeoForge's PermissionAPI handler (MC 26.4.1 uses config/neoforge-synced.toml)
    cat >"$NEO_DIR/config/neoforge-synced.toml" <<'EOF'
permissionHandler = "stonyperms:handler"
EOF

    if [[ -n "$HUB_URL" ]]; then
        printf '%s\n' "$HUB_READ_TOKEN" >"$NEO_DIR/config/token"
        printf '%s\n' "$HUB_WRITE_TOKEN" >"$NEO_DIR/config/write.token"
        chmod 600 "$NEO_DIR/config/token" "$NEO_DIR/config/write.token"
        cat >"$NEO_DIR/config/stonyperms.json" <<EOF
{
  "configVersion": 2,
  "mode": "bridge",
  "serverName": "neoforge-smoke",
  "api": {
    "url": "${HUB_URL}",
    "tokenFile": "token",
    "writeTokenFile": "write.token"
  },
  "write": { "enabled": true },
  "sse": { "enabled": true }
}
EOF
    else
        cat >"$NEO_DIR/config/stonyperms.json" <<'EOF'
{
  "configVersion": 2,
  "mode": "standalone",
  "serverName": "neoforge-smoke",
  "standalone": {
    "storageType": "sqlite",
    "storageDir": "stonyperms/data"
  }
}
EOF
    fi

    NEO_FIFO="$NEO_DIR/stdin.fifo"
    mkfifo "$NEO_FIFO"
    exec 6<>"$NEO_FIFO"

    (cd "$NEO_DIR" && exec ./run.sh nogui <&6 >"$NEO_DIR/server.log" 2>&1) &
    NEO_PID=$!
    ACTIVE_PIDS+=("$NEO_PID")

    wait_for_log "$NEO_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$NEO_PID" "NeoForge"
    wait_for_log "$NEO_DIR/server.log" 'Successfully initialized permission handler stonyperms:handler' 20 "$NEO_PID" "NeoForge"
    sleep 2
    printf 'stonyperms status\n' >&6
    if [[ -n "$HUB_URL" ]]; then
        wait_for_log "$NEO_DIR/server.log" 'sse=connected.*lastError=none|lastError=none.*sse=connected' 30 "$NEO_PID" "NeoForge"
        printf 'stonyperms group list\n' >&6
        wait_for_log "$NEO_DIR/server.log" 'builder' 20 "$NEO_PID" "NeoForge"

        # Cross-server write-back from NeoForge -> Velocity
        printf 'stonyperms group vip permission set smoke.from.neoforge true\n' >&6
        wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"smoke.from.neoforge"' 15 "NeoForge -> Velocity write"

        # User info, search, permission tree (includes registered NeoForge PermissionNodes), and audit log
        printf 'stonyperms user SmokePlayer info\n' >&6
        wait_for_log "$NEO_DIR/server.log" 'SmokePlayer' 15 "$NEO_PID" "NeoForge user info"
        printf 'stonyperms search smoke.from.neoforge\n' >&6
        wait_for_log "$NEO_DIR/server.log" 'group.*vip|vip.*smoke\.from\.neoforge' 15 "$NEO_PID" "NeoForge search"
        printf 'stonyperms tree\n' >&6
        wait_for_log "$NEO_DIR/server.log" '/tree\?session=' 15 "$NEO_PID" "NeoForge tree URL"
        printf 'stonyperms log 15\n' >&6
        wait_for_log "$NEO_DIR/server.log" 'smoke\.from\.neoforge' 15 "$NEO_PID" "NeoForge audit log"

        # Real MC 26.4.1 headless player login, scoreboard team prefix, formatted chat, & non-OP clickable /stonyperms editor
        python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$NEO_PORT" --expect-click-url ||
            fail "NeoForge MC 26.4.1 headless player bot test failed"
    else
        wait_for_log "$NEO_DIR/server.log" 'lastError=none' 20 "$NEO_PID" "NeoForge"
        printf 'sp group solo create 10\n' >&6
        printf 'sp group list\n' >&6
        wait_for_log "$NEO_DIR/server.log" 'solo' 15 "$NEO_PID" "NeoForge standalone /sp"
    fi
    assert_no_stonyperms_errors "$NEO_DIR/server.log" "NeoForge"
    stop_server "$NEO_PID" "$NEO_FIFO" 6 "stop" "NeoForge"
    log "PASS: NeoForge ${NEOFORGE_VER} (stonyperms:handler + Bridge SSE + Write-Back + Tree/Log CLI)"
fi

# -----------------------------------------------------------------------------
# 5. Velocity SQLite Restart Persistence Check
# -----------------------------------------------------------------------------
if [[ -n "$VEL_PID" ]]; then
    stop_server "$VEL_PID" "$VEL_FIFO" 3 "end" "Velocity"
    VEL_PID=""

    log "=== 5. Velocity ${VELOCITY_VER} Restart Persistence Check (SQLite durability) ==="
    rm -f "$VEL_DIR/server2.log" "$VEL_FIFO"
    mkfifo "$VEL_FIFO"
    exec 7<>"$VEL_FIFO"

    (cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&7 >"$VEL_DIR/server2.log" 2>&1) &
    VEL_PID=$!
    ACTIVE_PIDS+=("$VEL_PID")

    wait_for_log "$VEL_DIR/server2.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity (restart)"
    assert_no_stonyperms_errors "$VEL_DIR/server2.log" "Velocity (restart)"

    vip_after=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/groups/vip")
    builder_after=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/groups/builder")
    user_after=$(curl -fsS -H "Authorization: Bearer ${HUB_READ_TOKEN}" "${HUB_URL}/v1/users/by-name/SmokePlayer")
    logs_after=$(curl -fsS -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" "${HUB_URL}/v1/logs?limit=50")

    python3 - "$vip_after" "$builder_after" "$user_after" "$logs_after" "$RUN_PAPER" "$RUN_FABRIC" "$RUN_NEOFORGE" <<'PY'
import json, sys
vip_raw = json.loads(sys.argv[1])
builder_raw = json.loads(sys.argv[2])
user_raw = json.loads(sys.argv[3])
logs = json.loads(sys.argv[4])
run_paper, run_fabric, run_neoforge = sys.argv[5] == "true", sys.argv[6] == "true", sys.argv[7] == "true"

vip = vip_raw.get("group", vip_raw)
builder = builder_raw.get("group", builder_raw)
user = user_raw.get("user", user_raw)

vip_keys = {n["key"] for n in vip.get("nodes", [])}
assert "smoke.vip.*" in vip_keys, f"missing smoke.vip.* after restart: {vip_keys}"
assert "smoke.vip.denied" in vip_keys, f"missing smoke.vip.denied after restart: {vip_keys}"
if run_paper:
    assert "smoke.from.paper" in vip_keys, f"missing Paper write after restart: {vip_keys}"
if run_fabric:
    assert "smoke.from.fabric" in vip_keys, f"missing Fabric write after restart: {vip_keys}"
if run_neoforge:
    assert "smoke.from.neoforge" in vip_keys, f"missing NeoForge write after restart: {vip_keys}"

builder_keys = {n["key"] for n in builder.get("nodes", [])}
assert "smoke.websave" in builder_keys, f"missing live-save builder group after restart: {builder_keys}"
assert user.get("username") == "SmokePlayer", f"missing SmokePlayer after restart: {user}"

entries = logs.get("logs", logs if isinstance(logs, list) else [])
assert len(entries) >= 10, f"expected persisted audit log entries, got {len(entries)}"
blob = json.dumps(entries)
if run_paper:
    assert "smoke.from.paper" in blob, "missing Paper write in persisted audit logs"
if run_fabric:
    assert "smoke.from.fabric" in blob, "missing Fabric write in persisted audit logs"
if run_neoforge:
    assert "smoke.from.neoforge" in blob, "missing NeoForge write in persisted audit logs"
PY

    stop_server "$VEL_PID" "$VEL_FIFO" 7 "end" "Velocity (restart)"
    VEL_PID=""
    log "PASS: Velocity SQLite persistence survived full restart (CLI + Web Live-Save + Paper + Fabric + NeoForge writes)"
fi

log "ALL LIVE SMOKE TESTS PASSED"
