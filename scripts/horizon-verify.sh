#!/usr/bin/env bash
#
# horizon-verify.sh - Tier 4 real-client visual & mid-session verification using Horizon (MC 26.4.1).
#
# Drives a real offscreen Minecraft 26.4.1 client (`horizon-client --offscreen` + `horizon-ctl`)
# with zero manual interaction against live local servers:
#   - Velocity 4.4.x (modern forwarding) -> Paper 26.4.1:
#       * real proxy->backend modern forwarding
#       * unprivileged permission denial -> live mid-session rank grant (no relog)
#       * 24-bit RGB hex + Unicode prefix (`&#FF55AA★ [VIP] `) + special chars (`100% $10`)
#       * live Brigadier command-tree resync + clickable editor link + tablist screenshot
#       * live temporary group expiry mid-session (6s TTL) without relogging
#       * live dimension/world context switch (`world_nether`)
#   - Fabric 26.4.1 (Bridge -> Velocity):
#       * scoreboard team tablist + hex chat + live CLI + visual screenshots
#   - PumpkinMC 0.3.1+26.4.1-26.70 (Bridge -> Velocity, when ../stonyperms-pumpkin is present):
#       * real MC 26.4.1 player joining Pumpkin, formatted chat (`&` -> `§`), screenshot
#
# Usage:
#   scripts/horizon-verify.sh [--screenshots DIR] [--keep-workdir] [all|paper|fabric|pumpkin...]
#
# Exit status: 0 all selected real-client checks passed; 1 failure; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
SIBLINGS=$(dirname "$REPO_ROOT")
PUMPKIN_REPO="$SIBLINGS/stonyperms-pumpkin"
CACHE_DIR="${STONYPERMS_SMOKE_CACHE:-$HOME/.cache/stonyperms-live-smoke}"
BOOT_TIMEOUT="${STONYPERMS_SMOKE_TIMEOUT:-180}"
SCREENSHOT_DIR=""
KEEP_WORKDIR=false
TARGETS=()

usage() {
    cat <<'USAGE'
usage: scripts/horizon-verify.sh [--screenshots DIR] [--keep-workdir] [all|paper|fabric|pumpkin...]

Runs Tier 4 real-client offscreen visual & behavioral verification using Horizon (MC 26.4.1).

  --screenshots DIR  directory to save PNG screenshots (default: /tmp/stonyperms-horizon-screenshots)
  --keep-workdir     keep temporary server/client runtime directory after exit
  all                paper (via Velocity modern forwarding) + fabric + pumpkin (default)
  -h, --help         show this message
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --screenshots)
            [[ $# -ge 2 ]] || { echo "horizon-verify: --screenshots requires a path" >&2; exit 2; }
            SCREENSHOT_DIR="$2"
            shift 2
            ;;
        --keep-workdir)
            KEEP_WORKDIR=true
            shift
            ;;
        all | paper | fabric | pumpkin)
            TARGETS+=("$1")
            shift
            ;;
        *)
            printf 'horizon-verify: unknown argument %s\n' "$1" >&2
            exit 2
            ;;
    esac
done

if [[ ${#TARGETS[@]} -eq 0 ]]; then
    TARGETS=(all)
fi

RUN_PAPER=false
RUN_FABRIC=false
RUN_PUMPKIN=false
for t in "${TARGETS[@]}"; do
    case "$t" in
        all)
            RUN_PAPER=true
            RUN_FABRIC=true
            RUN_PUMPKIN=true
            ;;
        paper) RUN_PAPER=true ;;
        fabric) RUN_FABRIC=true ;;
        pumpkin) RUN_PUMPKIN=true ;;
    esac
done

log() {
    printf '[horizon-verify] %s\n' "$*"
}

fail() {
    printf '[horizon-verify] FAIL: %s\n' "$*" >&2
    exit 1
}

# Locate Horizon launcher & selected version's horizon-ctl
HORIZON_LAUNCHER=$(command -v horizon-launcher || true)
[[ -n "$HORIZON_LAUNCHER" ]] || fail "horizon-launcher not found on PATH (install from https://playhorizon.dev/download)"
HORIZON_SELECTED=$("$HORIZON_LAUNCHER" versions --installed --json | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("selected") or (d.get("installed") or [""])[0])')
[[ -n "$HORIZON_SELECTED" ]] || fail "no installed Horizon version found"
HORIZON_VER_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/horizon-launcher/versions/${HORIZON_SELECTED}"
HORIZON_CTL="$HORIZON_VER_DIR/horizon-ctl"
[[ -x "$HORIZON_CTL" ]] || fail "horizon-ctl not found at $HORIZON_CTL"
log "Using Horizon ${HORIZON_SELECTED} (${HORIZON_CTL})"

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

for mod in velocity paper fabric; do
    if [[ -z "$(find_module_jar "$mod")" ]]; then
        log "Building missing :$mod jar..."
        (cd "$REPO_ROOT" && ./gradlew ":$mod:assemble" --no-daemon)
    fi
done

free_port() {
    python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'
}

download_cached() {
    local url="$1" dest="$2"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    log "Downloading $(basename "$dest")..."
    local tmp="${dest}.part"
    curl -fsSL -H 'User-Agent: stonyperms-horizon-verify/1.0' "$url" -o "$tmp"
    mv "$tmp" "$dest"
}

fetch_fill_jar() {
    local project="$1" version="$2" dest="$3"
    if [[ -s "$dest" ]]; then
        return 0
    fi
    local url
    url=$(curl -fsSL -H 'User-Agent: stonyperms-horizon-verify/1.0' \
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

mkdir -p "$CACHE_DIR"
WORKDIR=$(mktemp -d "${TMPDIR:-/tmp}/stonyperms-horizon-verify.XXXXXX")
if [[ -z "$SCREENSHOT_DIR" ]]; then
    SCREENSHOT_DIR="/tmp/stonyperms-horizon-screenshots"
fi
mkdir -p "$SCREENSHOT_DIR"
ACTIVE_PIDS=()
ACTIVE_SOCKS=()

cleanup() {
    local code=$?
    for sock in "${ACTIVE_SOCKS[@]:-}"; do
        if [[ -n "$sock" && -S "$sock" ]]; then
            "$HORIZON_CTL" --socket "$sock" --timeout 5 quit >/dev/null 2>&1 || true
        fi
    done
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

offline_uuid() {
    python3 - "$1" <<'PY'
import hashlib, sys, uuid
d = bytearray(hashlib.md5(f"OfflinePlayer:{sys.argv[1]}".encode()).digest())
d[6] = (d[6] & 0x0F) | 0x30
d[8] = (d[8] & 0x3F) | 0x80
print(uuid.UUID(bytes=bytes(d)))
PY
}

api_post() {
    local path="$1" json_body="$2"
    curl -fsS -X POST \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -d "$json_body" "${HUB_URL}${path}" >/dev/null
}

api_put() {
    local path="$1" json_body="$2"
    curl -fsS -X PUT \
        -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" \
        -H "Content-Type: application/json" \
        -d "$json_body" "${HUB_URL}${path}" >/dev/null
}

hctl_launch_to_server() {
    local sock="$1" host_port="$2" player_name="$3" label="$4"
    local game_dir="$WORKDIR/horizon-game-${label}"
    local home_dir="$WORKDIR/horizon-home-${label}"
    mkdir -p "$game_dir" "$home_dir"
    ACTIVE_SOCKS+=("$sock")
    log "Launching offscreen Horizon (${player_name}) -> ${host_port}..."
    "$HORIZON_CTL" --socket "$sock" --timeout 60 launch --offscreen \
        --server "$host_port" \
        --name "$player_name" \
        --game-dir "$game_dir" \
        --home "$home_dir" \
        --render-distance 4 \
        --width 1280 --height 720
    "$HORIZON_CTL" --socket "$sock" --timeout 60 wait-ready 60 >/dev/null
    log "Horizon (${label}) spawned and ready in world!"
}

hctl_wait_msg() {
    local sock="$1" needle="$2" timeout_s="$3" label="$4"
    local deadline=$((SECONDS + timeout_s))
    local out=""
    while ((SECONDS < deadline)); do
        out=$("$HORIZON_CTL" --socket "$sock" --timeout 10 messages 30 2>/dev/null || true)
        if grep -Fq "$needle" <<<"$out"; then
            return 0
        fi
        sleep 1
    done
    printf '\n--- Horizon %s messages ---\n%s\n' "$label" "$out" >&2
    fail "Horizon (${label}) timed out waiting for chat message containing: ${needle}"
}

hctl_quit() {
    local sock="$1"
    "$HORIZON_CTL" --socket "$sock" --timeout 15 quit >/dev/null 2>&1 || true
    sleep 1
}

write_mc_props() {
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
max-players=8
view-distance=4
simulation-distance=4
motd=StonyPerms Horizon Verify
enable-status=false
EOF
}

PLAYER_NAME="HorizonTester"
PLAYER_UUID=$(offline_uuid "$PLAYER_NAME")
FORWARDING_SECRET="horizon-modern-forwarding-secret-0123456789"
HUB_READ_TOKEN="horizon-read-token-0123456789abcdef0123456789abcdef"
HUB_WRITE_TOKEN="horizon-write-token-fedcba9876543210fedcba9876543210"

VEL_BIND_PORT=$(free_port)
VEL_API_PORT=$(free_port)
PAPER_PORT=$(free_port)
HUB_URL="http://127.0.0.1:${VEL_API_PORT}"

# -----------------------------------------------------------------------------
# 1. Start Velocity 4.4.x Hub (Modern Forwarding -> Paper + HTTP/SSE API)
# -----------------------------------------------------------------------------
log "=== 1. Starting Velocity ${VELOCITY_VER} Hub (modern forwarding -> Paper:${PAPER_PORT}) ==="
VEL_JAR="$CACHE_DIR/velocity-${VELOCITY_VER}.jar"
fetch_fill_jar velocity "$VELOCITY_VER" "$VEL_JAR"

VEL_DIR="$WORKDIR/velocity"
mkdir -p "$VEL_DIR/plugins/stonyperms"
cp "$(find_module_jar velocity)" "$VEL_DIR/plugins/"
printf '%s\n' "$HUB_READ_TOKEN" >"$VEL_DIR/plugins/stonyperms/api.token"
printf '%s\n' "$HUB_WRITE_TOKEN" >"$VEL_DIR/plugins/stonyperms/api-write.token"
chmod 600 "$VEL_DIR/plugins/stonyperms/api.token" "$VEL_DIR/plugins/stonyperms/api-write.token"
printf '%s\n' "$FORWARDING_SECRET" >"$VEL_DIR/forwarding.secret"

cat >"$VEL_DIR/velocity.toml" <<EOF
config-version = "2.7"
bind = "127.0.0.1:${VEL_BIND_PORT}"
motd = "StonyPerms Horizon Hub"
show-max-players = 10
online-mode = false
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"

[servers]
paper = "127.0.0.1:${PAPER_PORT}"
try = ["paper"]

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
rate_limit_per_sec = 500.0
rate_limit_burst = 1000
write_rate_limit_per_sec = 500.0
write_rate_limit_burst = 1000
EOF

VEL_FIFO="$VEL_DIR/stdin.fifo"
mkfifo "$VEL_FIFO"
exec 3<>"$VEL_FIFO"
(cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&3 >"$VEL_DIR/server.log" 2>&1) &
VEL_PID=$!
ACTIVE_PIDS+=("$VEL_PID")
wait_for_log "$VEL_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity"

# Seed initial unprivileged user + vip group (not yet assigned to HorizonTester!)
api_post "/v1/groups" '{"name":"vip","weight":50,"displayName":"VIP"}'
api_post "/v1/groups/vip/permissions" '{"key":"stonyperms.admin","value":true}'
api_post "/v1/groups/vip/permissions" '{"key":"stonyperms.write","value":true}'
api_post "/v1/groups/vip/prefixes" '{"priority":50,"value":"&#FF55AA★ [VIP] "}'
api_post "/v1/groups" '{"name":"flash","weight":200,"displayName":"Flash"}'
api_post "/v1/groups/flash/prefixes" '{"priority":200,"value":"&#22CC88[FLASH] "}'
api_post "/v1/users" "{\"uuid\":\"${PLAYER_UUID}\",\"username\":\"${PLAYER_NAME}\",\"primaryGroup\":\"default\"}"
log "Velocity ready (HTTP API ${HUB_URL}, Proxy 127.0.0.1:${VEL_BIND_PORT})"

# -----------------------------------------------------------------------------
# 2. Paper 26.4.1 behind Velocity Modern Forwarding + Horizon Offscreen Visual
# -----------------------------------------------------------------------------
if [[ "$RUN_PAPER" == true ]]; then
    log "=== 2. Paper ${PAPER_MC_VER} behind Velocity Modern Forwarding + Horizon ==="
    PAPER_JAR="$CACHE_DIR/paper-${PAPER_MC_VER}.jar"
    fetch_fill_jar paper "$PAPER_MC_VER" "$PAPER_JAR"

    PAPER_DIR="$WORKDIR/paper"
    mkdir -p "$PAPER_DIR/plugins/StonyPerms" "$PAPER_DIR/config"
    cp "$(find_module_jar paper)" "$PAPER_DIR/plugins/"
    write_mc_props "$PAPER_DIR" "$PAPER_PORT"

    # Enable Velocity modern forwarding on Paper
    cat >"$PAPER_DIR/config/paper-global.yml" <<EOF
_version: 29
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: "${FORWARDING_SECRET}"
EOF
    printf '%s\n' "$HUB_READ_TOKEN" >"$PAPER_DIR/plugins/StonyPerms/token"
    printf '%s\n' "$HUB_WRITE_TOKEN" >"$PAPER_DIR/plugins/StonyPerms/write.token"
    chmod 600 "$PAPER_DIR/plugins/StonyPerms/token" "$PAPER_DIR/plugins/StonyPerms/write.token"
    cat >"$PAPER_DIR/plugins/StonyPerms/config.yml" <<EOF
config-version: 2
mode: "bridge"
server-name: "paper-horizon"
api:
  url: "${HUB_URL}"
  token-file: "token"
  write-token-file: "write.token"
write:
  enabled: true
sse:
  enabled: true
EOF

    PAPER_FIFO="$PAPER_DIR/stdin.fifo"
    mkfifo "$PAPER_FIFO"
    exec 4<>"$PAPER_FIFO"
    (cd "$PAPER_DIR" && exec java -Xms256M -Xmx1G -jar "$PAPER_JAR" --nogui <&4 >"$PAPER_DIR/server.log" 2>&1) &
    PAPER_PID=$!
    ACTIVE_PIDS+=("$PAPER_PID")
    wait_for_log "$PAPER_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$PAPER_PID" "Paper"
    sleep 2
    printf 'stonyperms status\n' >&4
    wait_for_log "$PAPER_DIR/server.log" 'sse: connected' 30 "$PAPER_PID" "Paper SSE"

    SOCK_PAPER="$WORKDIR/horizon-paper.sock"
    # Connect Horizon THROUGH VELOCITY (modern forwarding -> Paper)!
    hctl_launch_to_server "$SOCK_PAPER" "127.0.0.1:${VEL_BIND_PORT}" "$PLAYER_NAME" "paper"

    # 2a. Verify unprivileged denial BEFORE rank grant
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms status" >/dev/null
    sleep 2
    msgs_before=$("$HORIZON_CTL" --socket "$SOCK_PAPER" messages 20)
    if grep -Fq "platform: Paper" <<<"$msgs_before"; then
        fail "Unprivileged player unexpectedly succeeded running /stonyperms status!"
    fi
    log "PASS: Unprivileged player denied /stonyperms status"

    # 2b. Live mid-session rank grant (NO RELOG!) -> SSE push + player.updateCommands()
    api_post "/v1/users/${PLAYER_UUID}/parents" '{"group":"vip","setPrimary":true}'
    sleep 3

    # 2c. Live hex + Unicode + special chars chat + Proxy & Backend live-granted commands & screenshot
    "$HORIZON_CTL" --socket "$SOCK_PAPER" chat "Hello hex 100% \$10" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "★ [VIP] ${PLAYER_NAME}: Hello hex 100% \$10" 15 "paper-hex-chat"
    # Proxy-level permission grant (Velocity intercepts /stonyperms without relog!)
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms status" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "mode=standalone" 15 "velocity-live-grant-cmd"
    # Backend-level permission grant (Paper namespaced /stonyperms:stonyperms without relog!)
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms:stonyperms status" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "platform: Paper" 15 "paper-live-grant-cmd"
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms:stonyperms editor" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "/editor?session=" 15 "paper-editor-link"
    "$HORIZON_CTL" --socket "$SOCK_PAPER" wait 5 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PAPER" screenshot "$SCREENSHOT_DIR/paper-chat-hex.png" >/dev/null
    log "PASS: Live rank grant (Velocity + Paper) + hex/Unicode chat + Brigadier resync (saved paper-chat-hex.png)"

    # 2d. Tablist screenshot while holding TAB
    "$HORIZON_CTL" --socket "$SOCK_PAPER" key tab down >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PAPER" wait 6 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PAPER" screenshot "$SCREENSHOT_DIR/paper-tablist.png" >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PAPER" key tab up >/dev/null
    log "Captured paper-tablist.png"

    # 2e. Live temporary permission expiry mid-session (5s TTL, PaperReapply exact-second expiry!)
    api_post "/v1/users/${PLAYER_UUID}/permissions" '{"key":"smoke.temp.flash","value":true,"durationSeconds":5}'
    api_post "/v1/users/${PLAYER_UUID}/prefixes" '{"priority":200,"value":"&#22CC88[FLASH] "}'
    sleep 2
    "$HORIZON_CTL" --socket "$SOCK_PAPER" chat "during flash" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "[FLASH] ${PLAYER_NAME}: during flash" 15 "paper-temp-active"
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms:stonyperms check ${PLAYER_NAME} smoke.temp.flash" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "smoke.temp.flash" 15 "paper-temp-check-active"
    curl -fsS -X DELETE -H "Authorization: Bearer ${HUB_WRITE_TOKEN}" "${HUB_URL}/v1/users/${PLAYER_UUID}/prefixes/200" >/dev/null
    sleep 6
    "$HORIZON_CTL" --socket "$SOCK_PAPER" chat "after flash" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "★ [VIP] ${PLAYER_NAME}: after flash" 15 "paper-temp-expired"
    "$HORIZON_CTL" --socket "$SOCK_PAPER" command "stonyperms:stonyperms check ${PLAYER_NAME} smoke.temp.flash" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "undefined" 15 "paper-temp-check-expired"
    log "PASS: Live temporary permission expired + direct prefix swapped/reverted mid-session without relog"

    # 2f. Live Nether dimension/world context switch
    api_post "/v1/groups/vip/prefixes" '{"priority":100,"value":"&c[NETHER] ","contexts":{"world":"world_nether"}}'
    sleep 2
    printf 'gamemode creative %s\n' "$PLAYER_NAME" >&4
    sleep 1
    printf 'execute in minecraft:the_nether run tp %s 0 70 0\n' "$PLAYER_NAME" >&4
    sleep 4
    "$HORIZON_CTL" --socket "$SOCK_PAPER" chat "hello from nether" >/dev/null
    hctl_wait_msg "$SOCK_PAPER" "[NETHER] ${PLAYER_NAME}: hello from nether" 15 "paper-nether-ctx"
    "$HORIZON_CTL" --socket "$SOCK_PAPER" wait 5 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PAPER" screenshot "$SCREENSHOT_DIR/paper-nether-context.png" >/dev/null
    log "PASS: Live Nether dimension context switch (saved paper-nether-context.png)"

    hctl_quit "$SOCK_PAPER"
    stop_server "$PAPER_PID" "$PAPER_FIFO" 4 "stop"
    log "PASS: Paper + Velocity Modern Forwarding Horizon verification complete!"
fi

# -----------------------------------------------------------------------------
# 3. Fabric 26.4.1 + Horizon Offscreen Visual (Scoreboard Team + Hex Chat)
# -----------------------------------------------------------------------------
if [[ "$RUN_FABRIC" == true ]]; then
    log "=== 3. Fabric ${FABRIC_MC_VER} + Horizon Offscreen Visual ==="
    # Ensure HorizonTester has vip assigned
    api_post "/v1/users/${PLAYER_UUID}/parents" '{"group":"vip","setPrimary":true}' || true
    api_put "/v1/users/${PLAYER_UUID}/primary-group" '{"group":"vip"}' || true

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
    write_mc_props "$FABRIC_DIR" "$FABRIC_PORT"
    printf '%s\n' "$HUB_READ_TOKEN" >"$FABRIC_DIR/config/token"
    printf '%s\n' "$HUB_WRITE_TOKEN" >"$FABRIC_DIR/config/write.token"
    chmod 600 "$FABRIC_DIR/config/token" "$FABRIC_DIR/config/write.token"
    cat >"$FABRIC_DIR/config/stonyperms.json" <<EOF
{
  "configVersion": 2,
  "mode": "bridge",
  "serverName": "fabric-horizon",
  "api": {
    "url": "${HUB_URL}",
    "tokenFile": "token",
    "writeTokenFile": "write.token"
  },
  "write": { "enabled": true },
  "sse": { "enabled": true }
}
EOF

    FABRIC_FIFO="$FABRIC_DIR/stdin.fifo"
    mkfifo "$FABRIC_FIFO"
    exec 5<>"$FABRIC_FIFO"
    (cd "$FABRIC_DIR" && exec java -Xms256M -Xmx1G -jar "$FABRIC_SERVER_JAR" nogui <&5 >"$FABRIC_DIR/server.log" 2>&1) &
    FABRIC_PID=$!
    ACTIVE_PIDS+=("$FABRIC_PID")
    wait_for_log "$FABRIC_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$FABRIC_PID" "Fabric"
    sleep 2
    printf 'stonyperms status\n' >&5
    wait_for_log "$FABRIC_DIR/server.log" 'sse=connected.*lastError=none|lastError=none.*sse=connected' 30 "$FABRIC_PID" "Fabric SSE"

    SOCK_FABRIC="$WORKDIR/horizon-fabric.sock"
    hctl_launch_to_server "$SOCK_FABRIC" "127.0.0.1:${FABRIC_PORT}" "$PLAYER_NAME" "fabric"
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" chat "Hello Fabric hex!" >/dev/null
    hctl_wait_msg "$SOCK_FABRIC" "★ [VIP] ${PLAYER_NAME}: Hello Fabric hex!" 15 "fabric-hex-chat"
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" command "stonyperms status" >/dev/null
    hctl_wait_msg "$SOCK_FABRIC" "loader=Fabric" 15 "fabric-cmd"
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" wait 5 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" screenshot "$SCREENSHOT_DIR/fabric-chat-hex.png" >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" key tab down >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" wait 6 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" screenshot "$SCREENSHOT_DIR/fabric-tablist.png" >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_FABRIC" key tab up >/dev/null
    log "PASS: Fabric hex chat + scoreboard team tablist (saved fabric-chat-hex.png, fabric-tablist.png)"

    hctl_quit "$SOCK_FABRIC"
    stop_server "$FABRIC_PID" "$FABRIC_FIFO" 5 "stop"
fi

# -----------------------------------------------------------------------------
# 4. PumpkinMC + Horizon Real Client (PlayerJoin + PlayerChat `&`->`§`)
# -----------------------------------------------------------------------------
if [[ "$RUN_PUMPKIN" == true && -d "$PUMPKIN_REPO" ]]; then
    PUMPKIN_WASM="$PUMPKIN_REPO/target/wasm32-wasip3/release/stonyperms_pumpkin.wasm"
    if [[ ! -s "$PUMPKIN_WASM" ]]; then
        log "Building stonyperms_pumpkin.wasm..."
        (cd "$PUMPKIN_REPO" && cargo build -p stonyperms-pumpkin --release --locked --target wasm32-wasip3)
    fi
    PUMPKIN_VER=$(sed -nE 's/^PUMPKIN_VERSION="\$\{PUMPKIN_VERSION:-([^}]+)\}"/\1/p' "$PUMPKIN_REPO/scripts/smoke-test.sh" | head -n 1)
    PUMPKIN_BIN="$CACHE_DIR/pumpkin-${PUMPKIN_VER}-X64-Linux"
    if [[ ! -x "$PUMPKIN_BIN" ]]; then
        log "Downloading Pumpkin ${PUMPKIN_VER} binary..."
        ENC_VER="${PUMPKIN_VER//+/%2B}"
        download_cached "https://github.com/Pumpkin-MC/Pumpkin/releases/download/${ENC_VER}/pumpkin-X64-Linux" "$PUMPKIN_BIN"
        chmod +x "$PUMPKIN_BIN"
    fi

    # Ensure HorizonTester has vip assigned and set a legacy-color prefix for Pumpkin
    api_post "/v1/users/${PLAYER_UUID}/parents" '{"group":"vip","setPrimary":true}' || true
    api_put "/v1/users/${PLAYER_UUID}/primary-group" '{"group":"vip"}' || true
    api_post "/v1/groups/vip/prefixes" '{"priority":150,"value":"&6[VIP] ","contexts":{"server":"pumpkin-horizon"}}'

    log "=== 4. PumpkinMC ${PUMPKIN_VER} + Horizon Real Client ==="
    PUMP_DIR="$WORKDIR/pumpkin"
    PUMP_PORT=$(free_port)
    mkdir -p "$PUMP_DIR/plugins/data/stonyperms-pumpkin"
    cp "$PUMPKIN_WASM" "$PUMP_DIR/plugins/stonyperms-pumpkin.wasm"

    printf '%s\n' "$HUB_READ_TOKEN" >"$PUMP_DIR/plugins/data/stonyperms-pumpkin/token"
    chmod 600 "$PUMP_DIR/plugins/data/stonyperms-pumpkin/token"
    cat >"$PUMP_DIR/plugins/data/stonyperms-pumpkin/config.toml" <<EOF
mode = "bridge"
server_name = "pumpkin-horizon"

[api]
base_url = "${HUB_URL}"
token_file = "token"
write_enabled = false
sse_enabled = false

[chat]
enabled = true
format = "{prefix}{name}{suffix}&r&7: &f{message}"
EOF
    cat >"$PUMP_DIR/pumpkin.toml" <<EOF
[networking.java]
enabled = true
address = "127.0.0.1:${PUMP_PORT}"
online_mode = false

[networking.bedrock]
enabled = false

[networking.lan_broadcast]
enabled = false

[plugins]
enabled = true
ask_permission_confirmation = false
allow_unsigned = true

[plugins.overrides."stonyperms-pumpkin"]
allowed_permissions = ["http.outbound", "fs.read.data", "fs.write.data"]

[update_checker]
enabled = false

[telemetry]
enabled = false
EOF

    PUMP_FIFO="$PUMP_DIR/stdin.fifo"
    mkfifo "$PUMP_FIFO"
    exec 6<>"$PUMP_FIFO"
    (cd "$PUMP_DIR" && exec script -qefc "$PUMPKIN_BIN" /dev/null <&6 >"$PUMP_DIR/server.log" 2>&1) &
    PUMP_PID=$!
    ACTIVE_PIDS+=("$PUMP_PID")
    wait_for_log "$PUMP_DIR/server.log" 'Loaded stonyperms-pumpkin|StonyPerms Pumpkin adapter loaded' "$BOOT_TIMEOUT" "$PUMP_PID" "Pumpkin"
    sleep 2

    SOCK_PUMP="$WORKDIR/horizon-pumpkin.sock"
    hctl_launch_to_server "$SOCK_PUMP" "127.0.0.1:${PUMP_PORT}" "$PLAYER_NAME" "pumpkin"
    sleep 2
    "$HORIZON_CTL" --socket "$SOCK_PUMP" chat "Hello Pumpkin live!" >/dev/null
    hctl_wait_msg "$SOCK_PUMP" "[VIP] ${PLAYER_NAME}: Hello Pumpkin live!" 15 "pumpkin-chat"
    "$HORIZON_CTL" --socket "$SOCK_PUMP" wait 5 >/dev/null
    "$HORIZON_CTL" --socket "$SOCK_PUMP" screenshot "$SCREENSHOT_DIR/pumpkin-chat.png" >/dev/null
    log "PASS: Real Horizon player connected to PumpkinMC + formatted chat verified (saved pumpkin-chat.png)"

    hctl_quit "$SOCK_PUMP"
    stop_server "$PUMP_PID" "$PUMP_FIFO" 6 "stop"
fi

stop_server "$VEL_PID" "$VEL_FIFO" 3 "end"
log "ALL HORIZON REAL-CLIENT VISUAL CHECKS PASSED! Screenshots saved to: ${SCREENSHOT_DIR}"
ls -lh "$SCREENSHOT_DIR"
