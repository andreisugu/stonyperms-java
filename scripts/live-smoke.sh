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
#   scripts/live-smoke.sh [--build] [--chaos] [--interop] [--interop-strict] [--keep-workdir] \
#       [all|full|velocity|paper|fabric|neoforge|folia|quilt...]
#
# Environment:
#   STONYPERMS_SMOKE_CACHE   cache dir for downloaded server jars (default: ~/.cache/stonyperms-live-smoke)
#   STONYPERMS_SMOKE_TIMEOUT per-server boot timeout in seconds (default: 180)
#   STONYPERMS_CHAOS_BOTS    number of concurrent bots for --chaos burst (default: 25)
#
# Exit status: 0 all selected servers passed; 1 test or boot failure; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
CACHE_DIR="${STONYPERMS_SMOKE_CACHE:-$HOME/.cache/stonyperms-live-smoke}"
BOOT_TIMEOUT="${STONYPERMS_SMOKE_TIMEOUT:-180}"
CHAOS_BOTS="${STONYPERMS_CHAOS_BOTS:-25}"
BUILD_FIRST=false
RUN_CHAOS=false
RUN_INTEROP=false
INTEROP_STRICT=false
KEEP_WORKDIR=false
TARGETS=()

usage() {
    cat <<'USAGE'
usage: scripts/live-smoke.sh [--build] [--chaos] [--interop] [--interop-strict] [--keep-workdir]
                             [all|full|velocity|paper|fabric|neoforge|folia|quilt...]

Boots real headless Velocity, Paper, Fabric, NeoForge, Folia, and/or Quilt servers with the built
StonyPerms jars and verifies startup, SQLite persistence, HTTP/SSE bridge sync, cross-server
writes, permission evaluation, Web UI live-save, and console commands.

  --build          run ./gradlew assemble before starting servers
  --chaos          run Tier 3 25-bot concurrent burst + Velocity hub SIGKILL recovery checks
  --interop        co-load verified third-party plugins/mods from Modrinth (SHA-512 checked)
  --interop-strict fail if any optional third-party interop plugin cannot be resolved
  --keep-workdir   preserve the temporary runtime directory after completion
  all              velocity + paper + fabric + neoforge (default)
  full             all + folia + quilt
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
        --chaos)
            RUN_CHAOS=true
            shift
            ;;
        --interop)
            RUN_INTEROP=true
            shift
            ;;
        --interop-strict)
            RUN_INTEROP=true
            INTEROP_STRICT=true
            shift
            ;;
        --keep-workdir)
            KEEP_WORKDIR=true
            shift
            ;;
        all | full | velocity | paper | fabric | neoforge | folia | quilt)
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
RUN_FOLIA=false
RUN_QUILT=false
for t in "${TARGETS[@]}"; do
    case "$t" in
        all)
            RUN_VELOCITY=true
            RUN_PAPER=true
            RUN_FABRIC=true
            RUN_NEOFORGE=true
            ;;
        full)
            RUN_VELOCITY=true
            RUN_PAPER=true
            RUN_FABRIC=true
            RUN_NEOFORGE=true
            RUN_FOLIA=true
            RUN_QUILT=true
            ;;
        velocity) RUN_VELOCITY=true ;;
        paper) RUN_PAPER=true ;;
        fabric) RUN_FABRIC=true ;;
        neoforge) RUN_NEOFORGE=true ;;
        folia) RUN_FOLIA=true ;;
        quilt) RUN_QUILT=true ;;
    esac
done

extract_val() {
    local file="$1" key="$2"
    sed -nE "s/^[[:space:]]*val[[:space:]]+${key}[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "$file" | head -n 1
}

VELOCITY_VER=$(extract_val "$REPO_ROOT/velocity/build.gradle.kts" "velocityApiVersion")
PAPER_API_VER=$(extract_val "$REPO_ROOT/paper/build.gradle.kts" "paperApiVersion")
PAPER_MC_VER=$(printf '%s' "$PAPER_API_VER" | sed -E 's/^([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/')
FABRIC_MC_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "minecraftVersion")
FABRIC_LOADER_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "loaderVersion")
FABRIC_API_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "fabricApiVersion")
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

NEED_PAPER_JAR=false
NEED_FABRIC_JAR=false
[[ "$RUN_PAPER" == true || "$RUN_FOLIA" == true ]] && NEED_PAPER_JAR=true
[[ "$RUN_FABRIC" == true || "$RUN_QUILT" == true ]] && NEED_FABRIC_JAR=true

for pair in "velocity:$RUN_VELOCITY" "paper:$NEED_PAPER_JAR" "fabric:$NEED_FABRIC_JAR" "neoforge:$RUN_NEOFORGE"; do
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
    local meta url expected_sha256 actual_sha256
    # Prefer the newest STABLE/DEFAULT build when one exists; fall back to latest only for prerelease lines.
    meta=$(curl -fsSL -H 'User-Agent: stonyperms-live-smoke/1.0' \
        "https://fill.papermc.io/v3/projects/${project}/versions/${version}/builds" |
        python3 -c '
import sys, json
builds = json.load(sys.stdin)
stable = [b for b in builds if str(b.get("channel", "")).upper() in {"STABLE", "DEFAULT"}]
chosen = max(stable, key=lambda b: int(b.get("id", 0))) if stable else max(builds, key=lambda b: int(b.get("id", 0)))
dl = chosen["downloads"]["server:default"]
sha = (dl.get("checksums") or {}).get("sha256", "")
url = dl["url"]
print(f"{url}|{sha}")
')
    url="${meta%%|*}"
    expected_sha256="${meta#*|}"
    [[ -n "$url" ]] || fail "could not resolve Fill v3 download URL for ${project} ${version}"
    if [[ -s "$dest" && -n "$expected_sha256" ]]; then
        actual_sha256=$(sha256sum "$dest" | awk '{print $1}')
        if [[ "$actual_sha256" == "$expected_sha256" ]]; then
            return 0
        fi
        log "Cached $(basename "$dest") SHA-256 mismatch; re-downloading..."
        rm -f "$dest"
    fi
    download_cached "$url" "$dest"
    if [[ -n "$expected_sha256" ]]; then
        actual_sha256=$(sha256sum "$dest" | awk '{print $1}')
        if [[ "$actual_sha256" != "$expected_sha256" ]]; then
            rm -f "$dest"
            fail "SHA-256 mismatch for ${project} ${version}: expected ${expected_sha256}, got ${actual_sha256}"
        fi
        log "Verified SHA-256 for $(basename "$dest") (${expected_sha256:0:12}...)"
    fi
}

download_modrinth_interop() {
    local slug="$1" loader="$2" mc_ver="$3" dest_dir="$4"
    local interop_cache="$CACHE_DIR/interop/${loader}-${mc_ver}"
    mkdir -p "$interop_cache"
    local out
    if ! out=$(python3 - "$slug" "$loader" "$mc_ver" "$interop_cache" <<'PY'
import hashlib, json, os, sys, time, urllib.parse, urllib.request
slug, loader, mc_ver, cache_dir = sys.argv[1:5]
ua = {"User-Agent": "stonyperms-live-smoke/2.0 (https://github.com/andreisugu/stonyperms-java)"}
def get_json(url):
    last = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=ua), timeout=25) as r:
                return json.loads(r.read().decode("utf-8"))
        except Exception as e:
            last = e
            time.sleep(1.5 * (attempt + 1))
    raise last

q_l = urllib.parse.quote(json.dumps([loader]))
q_mc = urllib.parse.quote(json.dumps([mc_ver]))
vers = get_json(f"https://api.modrinth.com/v2/project/{slug}/version?loaders={q_l}&game_versions={q_mc}")
if not vers:
    # Fall back to newest release for the loader (e.g. Paper plugins compatible across minor MC drops)
    if loader in {"paper", "folia", "purpur", "bukkit", "spigot"}:
        vers = get_json(f"https://api.modrinth.com/v2/project/{slug}/version?loaders={q_l}")
if not vers:
    sys.exit(3)
rel = [v for v in vers if v.get("version_type") == "release"] or vers
chosen = rel[0]
files = [f for f in chosen.get("files", []) if f.get("primary")] or chosen.get("files", [])
if not files:
    sys.exit(3)
finfo = files[0]
fname = os.path.basename(finfo["filename"])
dest = os.path.join(cache_dir, f"{slug}-{fname}")
expected_sha512 = (finfo.get("hashes") or {}).get("sha512", "")
if not os.path.exists(dest) or os.path.getsize(dest) == 0:
    tmp = dest + ".part"
    with urllib.request.urlopen(urllib.request.Request(finfo["url"], headers=ua), timeout=45) as r, open(tmp, "wb") as fh:
        fh.write(r.read())
    os.replace(tmp, dest)
if expected_sha512:
    h = hashlib.sha512()
    with open(dest, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    actual = h.hexdigest()
    if actual != expected_sha512:
        os.remove(dest)
        raise RuntimeError(f"SHA-512 mismatch for {slug} ({fname}): expected {expected_sha512[:16]} got {actual[:16]}")
print(f"{dest}|{chosen.get('version_number','unknown')}|{expected_sha512[:12]}")
PY
    ); then
        if [[ "$INTEROP_STRICT" == true ]]; then
            fail "interop: failed to resolve ${slug} for ${loader} ${mc_ver}"
        fi
        log "WARN: interop skipped ${slug} for ${loader} ${mc_ver} (no compatible release or CDN hiccup)"
        return 0
    fi
    local jar_path="${out%%|*}"
    local rest="${out#*|}"
    local ver="${rest%%|*}"
    local sha="${rest#*|}"
    cp "$jar_path" "$dest_dir/"
    log "Interop loaded: ${slug} ${ver} (sha512:${sha}...) -> $(basename "$dest_dir")"
}

install_interop_plugins() {
    local platform="$1" mc_ver="$2" target_dir="$3"
    [[ "$RUN_INTEROP" == true ]] || return 0
    case "$platform" in
        paper | folia)
            for slug in vaultunlocked placeholderapi essentialsx worldedit tab-was-taken; do
                download_modrinth_interop "$slug" "$platform" "$mc_ver" "$target_dir"
            done
            ;;
        fabric | quilt)
            for slug in worldedit spark tab-was-taken; do
                download_modrinth_interop "$slug" "fabric" "$mc_ver" "$target_dir"
            done
            ;;
        neoforge)
            for slug in worldedit spark tab-was-taken; do
                download_modrinth_interop "$slug" "neoforge" "$mc_ver" "$target_dir"
            done
            ;;
    esac
}

seed_chaos_bots() {
    [[ "$RUN_CHAOS" == true && -n "$HUB_URL" ]] || return 0
    log "Seeding ${CHAOS_BOTS} stress-test users in Velocity hub..."
    python3 - "$HUB_URL" "$HUB_WRITE_TOKEN" "$CHAOS_BOTS" <<'PY'
import hashlib, json, sys, urllib.error, urllib.request, uuid
hub_url, token, count = sys.argv[1], sys.argv[2], int(sys.argv[3])
for i in range(1, count + 1):
    name = f"StressBot{i:02d}"
    d = bytearray(hashlib.md5(f"OfflinePlayer:{name}".encode()).digest())
    d[6] = (d[6] & 0x0F) | 0x30
    d[8] = (d[8] & 0x3F) | 0x80
    uid = str(uuid.UUID(bytes=bytes(d)))
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    for url, payload in (
        (f"{hub_url}/v1/users", {"uuid": uid, "username": name, "primaryGroup": "vip"}),
        (f"{hub_url}/v1/users/{uid}/parents", {"group": "vip"}),
    ):
        req = urllib.request.Request(url, data=json.dumps(payload).encode(), headers=headers, method="POST")
        try:
            urllib.request.urlopen(req, timeout=10).read()
        except urllib.error.HTTPError as err:
            if err.code != 409:
                raise RuntimeError(f"seed {name} -> {url} failed ({err.code}): {err.read().decode()}") from err
PY
}

run_chaos_bot_burst() {
    local port="$1" label="$2"
    [[ "$RUN_CHAOS" == true && -n "$HUB_URL" ]] || return 0
    log "Running ${CHAOS_BOTS}-bot concurrent burst against ${label} (port ${port})..."
    local t0=$SECONDS
    local pids=()
    local i
    for ((i = 1; i <= CHAOS_BOTS; i++)); do
        local uname
        uname=$(printf 'StressBot%02d' "$i")
        local bot_prefix_args=()
        if [[ "$RUN_INTEROP" == true ]]; then
            # TAB owns tablist/scoreboard team display when co-loaded; still verify formatted chat + PAPI + click URL.
            bot_prefix_args=(--expect-prefix "")
        fi
        python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
            --port "$port" \
            --username "$uname" \
            --chat-text "chaos-${i}" \
            "${bot_prefix_args[@]}" \
            --timeout 45 >"$WORKDIR/chaos-${label}-${i}.log" 2>&1 &
        pids+=("$!")
    done
    local failed=0
    for pid in "${pids[@]}"; do
        if ! wait "$pid"; then
            failed=$((failed + 1))
        fi
    done
    local elapsed=$((SECONDS - t0))
    if ((failed > 0)); then
        head -n 30 "$WORKDIR"/chaos-"${label}"-*.log >&2 || true
        fail "${label} ${CHAOS_BOTS}-bot burst had ${failed} failure(s)"
    fi
    log "PASS: ${label} ${CHAOS_BOTS}-bot concurrent burst completed in ${elapsed}s (0 failures)"
}

run_hub_sigkill_chaos() {
    local backend_log="$1" backend_fd="$2" sse_ok_pattern="$3" label="$4" perm_node="$5"
    [[ "$RUN_CHAOS" == true && -n "$VEL_PID" && -n "$HUB_URL" ]] || return 0
    log "Running hub SIGKILL chaos recovery test on ${label}..."
    kill -9 "$VEL_PID" 2>/dev/null || true
    wait "$VEL_PID" 2>/dev/null || true
    exec 3>&- 2>/dev/null || true
    rm -f "$VEL_FIFO"
    sleep 2

    # Restart Velocity hub cleanly on the exact same port and SQLite DB
    mkfifo "$VEL_FIFO"
    exec 3<>"$VEL_FIFO"
    (cd "$VEL_DIR" && exec java -Xms128M -Xmx512M -jar "$VEL_JAR" <&3 >"$VEL_DIR/server-chaos-${label}.log" 2>&1) &
    VEL_PID=$!
    ACTIVE_PIDS+=("$VEL_PID")
    wait_for_log "$VEL_DIR/server-chaos-${label}.log" 'Done \(' "$BOOT_TIMEOUT" "$VEL_PID" "Velocity (post-SIGKILL)"

    # Wait for backend SSE reconnect & verify post-recovery write propagation
    local deadline=$((SECONDS + 45))
    local reconnected=false
    while ((SECONDS < deadline)); do
        local pre_lines
        pre_lines=$(wc -l <"$backend_log")
        eval "printf 'stonyperms status\n' >&${backend_fd}"
        sleep 2
        if grep -Eq "$sse_ok_pattern" < <(tail -n +"$((pre_lines + 1))" "$backend_log"); then
            reconnected=true
            break
        fi
    done
    [[ "$reconnected" == true ]] || fail "${label} failed to reconnect SSE after Velocity SIGKILL"

    eval "printf 'stonyperms group vip permission set %s true\n' '${perm_node}' >&${backend_fd}"
    wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" "\"${perm_node}\"" 20 "${label} post-SIGKILL write"
    log "PASS: ${label} survived Velocity SIGKILL + SSE auto-reconnect + live write-back"
}

write_mc_server_properties() {
    local dir="$1" port="$2"
    local max_players=4
    if [[ "$RUN_CHAOS" == true ]]; then
        max_players=$((CHAOS_BOTS + 15))
    fi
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
max-players=${max_players}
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
    if [[ "$RUN_CHAOS" == true ]]; then
        cat >>"$VEL_DIR/plugins/stonyperms/config.toml" <<'EOF'
rate_limit_per_sec = 500.0
rate_limit_burst = 1000
write_rate_limit_per_sec = 500.0
write_rate_limit_burst = 1000
EOF
    fi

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

    log "Velocity: exercising /spv CLI (groups, wildcards, negation, contexts, prefix, meta, tracks)..."
    printf 'spv status\n' >&3
    wait_for_log "$VEL_DIR/server.log" 'storage=sqlite:' 20 "$VEL_PID" "Velocity"

    {
        printf 'spv group vip create 50\n'
        printf 'spv group vip permission set smoke.vip.* true\n'
        printf 'spv group vip permission set smoke.vip.denied false\n'
        printf 'spv group vip permission set smoke.paper.only true server=paper-smoke\n'
        printf 'spv group vip permission set stonyperms.admin true\n'
        printf 'spv group vip permission set stonyperms.write true\n'
        printf 'spv group vip prefix set 50 &6[VIP]_\n'
        printf 'spv group vip meta set rank gold\n'
        printf 'spv track donors create default vip\n'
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
    printf 'spv user SmokePlayer promote donors\n' >&3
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
        -d '{"actor":"smoke-suite","commandAlias":"sp","filter":"all"}' \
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
    seed_chaos_bots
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
    install_interop_plugins paper "$PAPER_MC_VER" "$PAPER_DIR/plugins"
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
        if [[ "$RUN_INTEROP" == true ]]; then
            # TAB owns tablist display when co-loaded; verify formatted chat + click URL + PlaceholderAPI expansion.
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$PAPER_PORT" --expect-prefix "" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp --expect-absent-root-cmd tp \
                --toggle-hub-url "$HUB_URL" --toggle-perm minecraft.command.teleport --expect-toggle-root tp ||
                fail "Paper MC 26.4.1 headless player bot test failed"
            printf 'papi list\n' >&4
            wait_for_log "$PAPER_DIR/server.log" 'stonyperms' 15 "$PAPER_PID" "Paper PlaceholderAPI expansion list"
            printf 'papi parse SmokePlayer %%stonyperms_prefix%%\n' >&4
            wait_for_log "$PAPER_DIR/server.log" '\[VIP\]' 15 "$PAPER_PID" "Paper PlaceholderAPI expansion"
        else
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$PAPER_PORT" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp --expect-absent-root-cmd tp \
                --toggle-hub-url "$HUB_URL" --toggle-perm minecraft.command.teleport --expect-toggle-root tp ||
                fail "Paper MC 26.4.1 headless player bot test failed"
        fi
        run_chaos_bot_burst "$PAPER_PORT" "paper"
        run_hub_sigkill_chaos "$PAPER_DIR/server.log" 4 'sse: connected' "paper" "smoke.chaos.paper"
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

    download_cached "https://meta.fabricmc.net/v2/versions/loader/${FABRIC_MC_VER}/${FABRIC_LOADER_VER}/${FABRIC_INSTALLER_VER}/server/jar" "$FABRIC_SERVER_JAR"
    download_cached "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/${FABRIC_API_VER}/fabric-api-${FABRIC_API_VER}.jar" "$FABRIC_API_JAR"

    FABRIC_DIR="$WORKDIR/fabric"
    mkdir -p "$FABRIC_DIR/mods" "$FABRIC_DIR/config"
    # Do NOT copy standalone fabric-permissions-api into mods/ so Jar-in-Jar bundling is exercised.
    cp "$FABRIC_API_JAR" "$(find_module_jar fabric)" "$FABRIC_DIR/mods/"
    install_interop_plugins fabric "$FABRIC_MC_VER" "$FABRIC_DIR/mods"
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
        if [[ "$RUN_INTEROP" == true ]]; then
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$FABRIC_PORT" --expect-prefix "" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp \
                --toggle-hub-url "$HUB_URL" --toggle-perm smoke.live.tree ||
                fail "Fabric MC 26.4.1 headless player bot test failed"
        else
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$FABRIC_PORT" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp \
                --toggle-hub-url "$HUB_URL" --toggle-perm smoke.live.tree ||
                fail "Fabric MC 26.4.1 headless player bot test failed"
        fi
        run_chaos_bot_burst "$FABRIC_PORT" "fabric"
        run_hub_sigkill_chaos "$FABRIC_DIR/server.log" 5 'sse=connected.*lastError=none|lastError=none.*sse=connected' "fabric" "smoke.chaos.fabric"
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
    install_interop_plugins neoforge "$FABRIC_MC_VER" "$NEO_DIR/mods"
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
        if [[ "$RUN_INTEROP" == true ]]; then
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$NEO_PORT" --expect-prefix "" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp \
                --toggle-hub-url "$HUB_URL" --toggle-perm smoke.live.tree ||
                fail "NeoForge MC 26.4.1 headless player bot test failed"
        else
            STONYPERMS_TOGGLE_TOKEN="$HUB_WRITE_TOKEN" python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" \
                --port "$NEO_PORT" --expect-click-url \
                --expect-root-cmd stonyperms --expect-root-cmd sp \
                --toggle-hub-url "$HUB_URL" --toggle-perm smoke.live.tree ||
                fail "NeoForge MC 26.4.1 headless player bot test failed"
        fi
        run_chaos_bot_burst "$NEO_PORT" "neoforge"
        run_hub_sigkill_chaos "$NEO_DIR/server.log" 6 'sse=connected.*lastError=none|lastError=none.*sse=connected' "neoforge" "smoke.chaos.neoforge"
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
# 4b. Folia Real Server (latest STABLE Fill v3 <= PAPER_MC_VER, regionized)
# -----------------------------------------------------------------------------
if [[ "$RUN_FOLIA" == true ]]; then
    FOLIA_PROJ_JSON=$(curl -fsSL -H 'User-Agent: stonyperms-live-smoke/1.0' \
        'https://fill.papermc.io/v3/projects/folia')
    FOLIA_MC_VER=$(python3 - "$PAPER_MC_VER" "$FOLIA_PROJ_JSON" <<'PY'
import json, re, sys
target = tuple(int(x) for x in re.findall(r"\d+", sys.argv[1]))
if len(target) == 2:
    target = (*target, 0)
data = json.loads(sys.argv[2])
vers = [v for grp in data.get("versions", {}).values() for v in grp if re.fullmatch(r"\d+\.\d+(?:\.\d+)?", v)]
def k(v):
    p = tuple(int(x) for x in v.split("."))
    return (*p, 0) if len(p) == 2 else p
eligible = sorted([v for v in vers if k(v) <= target], key=k, reverse=True)
print(eligible[0] if eligible else "")
PY
    )
    [[ -n "$FOLIA_MC_VER" ]] || fail "could not resolve a Folia release <= ${PAPER_MC_VER}"
    log "=== 4b. Folia ${FOLIA_MC_VER} ($( [[ -n "$HUB_URL" ]] && echo "Bridge -> Velocity Hub" || echo "Standalone SQLite" )) ==="
    FOLIA_JAR="$CACHE_DIR/folia-${FOLIA_MC_VER}.jar"
    fetch_fill_jar folia "$FOLIA_MC_VER" "$FOLIA_JAR"

    FOLIA_DIR="$WORKDIR/folia"
    mkdir -p "$FOLIA_DIR/plugins/StonyPerms"
    cp "$(find_module_jar paper)" "$FOLIA_DIR/plugins/"
    install_interop_plugins folia "$FOLIA_MC_VER" "$FOLIA_DIR/plugins"
    FOLIA_PORT=$(free_port)
    write_mc_server_properties "$FOLIA_DIR" "$FOLIA_PORT"

    if [[ -n "$HUB_URL" ]]; then
        printf '%s\n' "$HUB_READ_TOKEN" >"$FOLIA_DIR/plugins/StonyPerms/token"
        printf '%s\n' "$HUB_WRITE_TOKEN" >"$FOLIA_DIR/plugins/StonyPerms/write.token"
        chmod 600 "$FOLIA_DIR/plugins/StonyPerms/token" "$FOLIA_DIR/plugins/StonyPerms/write.token"
        cat >"$FOLIA_DIR/plugins/StonyPerms/config.yml" <<EOF
config-version: 2
mode: "bridge"
server-name: "folia-smoke"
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
        cat >"$FOLIA_DIR/plugins/StonyPerms/config.yml" <<'EOF'
config-version: 2
mode: "standalone"
server-name: "folia-smoke"
standalone:
  storage-type: "sqlite"
  storage-dir: "data"
EOF
    fi

    FOLIA_FIFO="$FOLIA_DIR/stdin.fifo"
    mkfifo "$FOLIA_FIFO"
    exec 8<>"$FOLIA_FIFO"

    (cd "$FOLIA_DIR" && exec java -Xms256M -Xmx1G -jar "$FOLIA_JAR" --nogui <&8 >"$FOLIA_DIR/server.log" 2>&1) &
    FOLIA_PID=$!
    ACTIVE_PIDS+=("$FOLIA_PID")

    wait_for_log "$FOLIA_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$FOLIA_PID" "Folia"
    sleep 2
    printf 'stonyperms status\n' >&8
    if [[ -n "$HUB_URL" ]]; then
        wait_for_log "$FOLIA_DIR/server.log" 'sse: connected' 30 "$FOLIA_PID" "Folia"
        printf 'stonyperms group vip permission set smoke.from.folia true\n' >&8
        wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"smoke.from.folia"' 15 "Folia -> Velocity write"
        if [[ "$FOLIA_MC_VER" == "$PAPER_MC_VER" ]]; then
            python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$FOLIA_PORT" --expect-click-url ||
                fail "Folia headless player bot test failed"
            run_chaos_bot_burst "$FOLIA_PORT" "folia"
        fi
        run_hub_sigkill_chaos "$FOLIA_DIR/server.log" 8 'sse: connected' "folia" "smoke.chaos.folia"
    else
        wait_for_log "$FOLIA_DIR/server.log" 'StonyPerms' 20 "$FOLIA_PID" "Folia"
    fi
    assert_no_stonyperms_errors "$FOLIA_DIR/server.log" "Folia"
    stop_server "$FOLIA_PID" "$FOLIA_FIFO" 8 "stop" "Folia"
    log "PASS: Folia ${FOLIA_MC_VER} (Regionized Schedulers + Bridge SSE + Write-Back)"
fi

# -----------------------------------------------------------------------------
# 4c. Quilt Loader Real Server (standard fabric-api, no QSL/QFAPI)
# -----------------------------------------------------------------------------
if [[ "$RUN_QUILT" == true ]]; then
    QUILT_LOADER_VER="${QUILT_LOADER_VER:-$(sed -nE 's/^VERIFIED_QUILT_LOADER[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$REPO_ROOT/scripts/check-upstream.py" | head -n 1)}"
    [[ -n "$QUILT_LOADER_VER" ]] || QUILT_LOADER_VER="0.30.2"
    QUILT_INFO=$(python3 - "$QUILT_LOADER_VER" "$FABRIC_MC_VER" "$FABRIC_LOADER_VER" "$FABRIC_API_VER" <<'PY'
import io, json, re, sys, urllib.request, zipfile
qver, fmc, floader, fapi = sys.argv[1:5]
ua = {"User-Agent": "stonyperms-live-smoke/2.0"}
def fetch(u):
    with urllib.request.urlopen(urllib.request.Request(u, headers=ua), timeout=30) as r:
        return r.read()
jar = fetch(f"https://maven.quiltmc.org/repository/release/org/quiltmc/quilt-loader/{qver}/quilt-loader-{qver}.jar")
provides = ""
with zipfile.ZipFile(io.BytesIO(jar)) as zf:
    qmj = json.loads(zf.read("quilt.mod.json").decode())
    for item in qmj.get("quilt_loader", {}).get("provides", []):
        if item.get("id") == "fabricloader":
            provides = item.get("version", "")
def vkey(v):
    return tuple(int(x) for x in re.findall(r"\d+", v.split("+", 1)[0].split("-", 1)[0]))
games = json.loads(fetch("https://meta.quiltmc.org/v3/versions/game").decode())
stable_games = {g["version"] for g in games if g.get("stable") and re.fullmatch(r"\d+\.\d+(?:\.\d+)?", g["version"])}
fl_minor = vkey(floader)[:2]
q_fl = vkey(provides)[:2] if provides else (0, 0)
ready = (fmc in stable_games) and (q_fl >= fl_minor)
inst_xml = fetch("https://maven.quiltmc.org/repository/release/org/quiltmc/quilt-installer/maven-metadata.xml").decode()
inst_vers = re.findall(r"<version>([^<]+)</version>", inst_xml)
inst_ver = [v for v in inst_vers if "-" not in v][-1]
print(f"{'ready' if ready else 'blocked'}|{fmc}|{fapi}|{inst_ver}|{provides}")
PY
    )
    QUILT_STATE="${QUILT_INFO%%|*}"
    QUILT_REST0="${QUILT_INFO#*|}"
    QUILT_MC_VER="${QUILT_REST0%%|*}"
    QUILT_REST="${QUILT_REST0#*|}"
    QUILT_FAPI_VER="${QUILT_REST%%|*}"
    QUILT_REST2="${QUILT_REST#*|}"
    QUILT_INST_VER="${QUILT_REST2%%|*}"
    QUILT_PROVIDES="${QUILT_REST2#*|}"

    if [[ "$QUILT_STATE" != "ready" ]]; then
        log "SKIP: Quilt Loader ${QUILT_LOADER_VER} provides fabricloader=${QUILT_PROVIDES} (fabric-api ${FABRIC_API_VER} requires >=${FABRIC_LOADER_VER%.*}.0 and Quilt Meta MC ${FABRIC_MC_VER})"
    else
        log "=== 4c. Quilt Loader ${QUILT_LOADER_VER} (MC ${QUILT_MC_VER}, provides fabricloader=${QUILT_PROVIDES}, fabric-api=${QUILT_FAPI_VER}) ==="
        QUILT_INST_JAR="$CACHE_DIR/quilt-installer-${QUILT_INST_VER}.jar"
        QUILT_FAPI_JAR="$CACHE_DIR/fabric-api-${QUILT_FAPI_VER}.jar"
        download_cached "https://maven.quiltmc.org/repository/release/org/quiltmc/quilt-installer/${QUILT_INST_VER}/quilt-installer-${QUILT_INST_VER}.jar" "$QUILT_INST_JAR"
        download_cached "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/${QUILT_FAPI_VER}/fabric-api-${QUILT_FAPI_VER}.jar" "$QUILT_FAPI_JAR"

        QUILT_CACHE_SRV="$CACHE_DIR/quilt-server-${QUILT_MC_VER}-${QUILT_LOADER_VER}"
        if [[ ! -s "$QUILT_CACHE_SRV/quilt-server-launch.jar" ]]; then
            mkdir -p "$QUILT_CACHE_SRV"
            (cd "$QUILT_CACHE_SRV" && java -jar "$QUILT_INST_JAR" install server "$QUILT_MC_VER" "$QUILT_LOADER_VER" --download-server --install-dir="$QUILT_CACHE_SRV" >/dev/null)
        fi

        QUILT_DIR="$WORKDIR/quilt"
        mkdir -p "$QUILT_DIR/mods" "$QUILT_DIR/config"
        cp -a "$QUILT_CACHE_SRV"/. "$QUILT_DIR/"
        # Do NOT copy standalone fabric-permissions-api into mods/ so Jar-in-Jar bundling is exercised.
        cp "$QUILT_FAPI_JAR" "$(find_module_jar fabric)" "$QUILT_DIR/mods/"
        install_interop_plugins quilt "$QUILT_MC_VER" "$QUILT_DIR/mods"
        QUILT_PORT=$(free_port)
        write_mc_server_properties "$QUILT_DIR" "$QUILT_PORT"

        if [[ -n "$HUB_URL" ]]; then
            printf '%s\n' "$HUB_READ_TOKEN" >"$QUILT_DIR/config/token"
            printf '%s\n' "$HUB_WRITE_TOKEN" >"$QUILT_DIR/config/write.token"
            chmod 600 "$QUILT_DIR/config/token" "$QUILT_DIR/config/write.token"
            cat >"$QUILT_DIR/config/stonyperms.json" <<EOF
{
  "configVersion": 2,
  "mode": "bridge",
  "serverName": "quilt-smoke",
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
            cat >"$QUILT_DIR/config/stonyperms.json" <<'EOF'
{
  "configVersion": 2,
  "mode": "standalone",
  "serverName": "quilt-smoke",
  "standalone": {
    "storageType": "sqlite",
    "storageDir": "stonyperms/data"
  }
}
EOF
        fi

        QUILT_FIFO="$QUILT_DIR/stdin.fifo"
        mkfifo "$QUILT_FIFO"
        exec 9<>"$QUILT_FIFO"

        (cd "$QUILT_DIR" && exec java -Xms256M -Xmx1G -jar quilt-server-launch.jar nogui <&9 >"$QUILT_DIR/server.log" 2>&1) &
        QUILT_PID=$!
        ACTIVE_PIDS+=("$QUILT_PID")

        wait_for_log "$QUILT_DIR/server.log" 'Done \(' "$BOOT_TIMEOUT" "$QUILT_PID" "Quilt"
        sleep 2
        printf 'stonyperms status\n' >&9
        if [[ -n "$HUB_URL" ]]; then
            wait_for_log "$QUILT_DIR/server.log" 'loader=Quilt.*sse=connected|sse=connected.*loader=Quilt' 30 "$QUILT_PID" "Quilt"
            printf 'stonyperms group vip permission set smoke.from.quilt true\n' >&9
            wait_for_api_contains "${HUB_URL}/v1/groups/vip" "$HUB_READ_TOKEN" '"smoke.from.quilt"' 15 "Quilt -> Velocity write"
            if [[ "$RUN_INTEROP" == true ]]; then
                python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$QUILT_PORT" --expect-prefix "" --expect-click-url ||
                    fail "Quilt headless player bot test failed"
            else
                python3 "$REPO_ROOT/scripts/mc2641-smoke-bot.py" --port "$QUILT_PORT" --expect-click-url ||
                    fail "Quilt headless player bot test failed"
            fi
            run_chaos_bot_burst "$QUILT_PORT" "quilt"
            run_hub_sigkill_chaos "$QUILT_DIR/server.log" 9 'sse=connected.*lastError=none|lastError=none.*sse=connected' "quilt" "smoke.chaos.quilt"
        else
            wait_for_log "$QUILT_DIR/server.log" 'loader=Quilt' 20 "$QUILT_PID" "Quilt"
        fi
        assert_no_stonyperms_errors "$QUILT_DIR/server.log" "Quilt"
        stop_server "$QUILT_PID" "$QUILT_FIFO" 9 "stop" "Quilt"
        log "PASS: Quilt Loader ${QUILT_LOADER_VER} (MC ${QUILT_MC_VER} + standard fabric-api + Bridge SSE + Write-Back)"
    fi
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
