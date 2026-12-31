#!/usr/bin/env bash
#
# generate-storefronts.sh - generate auto-updated per-variant storefront READMEs for stonyperms-java.
#
# Reads live Minecraft, Paper, Fabric, Velocity, Java, and SQL driver pins directly from Gradle
# build scripts so Modrinth, Hangar, and CurseForge descriptions never drift.
#
# Usage:
#   scripts/generate-storefronts.sh           # regenerate docs/storefront/ in place
#   scripts/generate-storefronts.sh --check   # verify committed files match generated output
#
# Exit status: 0 up to date / generated; 1 drift detected in --check mode; 2 bad usage.

set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
OUT_DIR="$REPO_ROOT/docs/storefront"
CHECK=false

usage() {
    cat <<'USAGE'
usage: scripts/generate-storefronts.sh [--check]

Generates dedicated storefront-ready Markdown descriptions for Velocity, Paper, and Fabric
under docs/storefront/ using live dependency pins from Gradle build scripts.

  --check     exit 1 if committed files under docs/storefront/ differ from generated output
  -h, --help  show this message
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -h | --help)
            usage
            exit 0
            ;;
        --check)
            CHECK=true
            shift
            ;;
        *)
            printf 'generate-storefronts: unknown argument %s\n' "$1" >&2
            exit 2
            ;;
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

JAVA_VER=$(sed -nE 's/.*JavaVersion\.VERSION_([0-9]+).*/\1/p' "$REPO_ROOT/core/build.gradle.kts" | head -n 1)
PAPER_API_VER=$(extract_val "$REPO_ROOT/paper/build.gradle.kts" "paperApiVersion")
PAPER_MC_VER=$(printf '%s' "$PAPER_API_VER" | sed -E 's/^([0-9]+\.[0-9]+(\.[0-9]+)?).*/\1/')
PAPI_VER=$(extract_val "$REPO_ROOT/paper/build.gradle.kts" "placeholderApiVersion")

FABRIC_MC_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "minecraftVersion")
FABRIC_LOADER_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "loaderVersion")
FABRIC_API_VER=$(extract_val "$REPO_ROOT/fabric/build.gradle.kts" "fabricApiVersion")
FABRIC_PERMS_VER=$(extract_dep_ver "$REPO_ROOT/fabric/build.gradle.kts" "me\.lucko:fabric-permissions-api")

NEOFORGE_MC_VER=$(extract_val "$REPO_ROOT/neoforge/build.gradle.kts" "minecraftVersion")
NEOFORGE_VER=$(extract_val "$REPO_ROOT/neoforge/build.gradle.kts" "neoForgeVersion")
NEOFORGE_VER_BADGE=$(printf '%s' "$NEOFORGE_VER" | sed 's/-/--/g; s/+/%2B/g')

VELOCITY_API_VER=$(extract_val "$REPO_ROOT/velocity/build.gradle.kts" "velocityApiVersion")
VELOCITY_MINOR=$(printf '%s' "$VELOCITY_API_VER" | awk -F. '{ print $1 "." $2 }')

HIKARI_VER=$(extract_dep_ver "$REPO_ROOT/core/build.gradle.kts" "com\.zaxxer:HikariCP")
SQLITE_VER=$(extract_dep_ver "$REPO_ROOT/core/build.gradle.kts" "org\.xerial:sqlite-jdbc")
MARIADB_VER=$(extract_dep_ver "$REPO_ROOT/core/build.gradle.kts" "org\.mariadb\.jdbc:mariadb-java-client")
POSTGRES_VER=$(extract_dep_ver "$REPO_ROOT/core/build.gradle.kts" "org\.postgresql:postgresql")

for var_name in JAVA_VER PAPER_API_VER PAPER_MC_VER PAPI_VER FABRIC_MC_VER FABRIC_LOADER_VER FABRIC_API_VER FABRIC_PERMS_VER NEOFORGE_MC_VER NEOFORGE_VER VELOCITY_API_VER HIKARI_VER SQLITE_VER MARIADB_VER POSTGRES_VER; do
    if [[ -z "${!var_name}" ]]; then
        printf 'generate-storefronts: failed to extract %s from Gradle build scripts\n' "$var_name" >&2
        exit 1
    fi
done

PAPER_PRERELEASE_NOTE=""
case "$PAPER_API_VER" in
    *-alpha* | *-beta*)
        PAPER_PRERELEASE_NOTE="> **Build note:** Paper and Folia \`${PAPER_MC_VER}\` currently track a prerelease API line (\`${PAPER_API_VER}\`). Pin your Paper or Folia server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md)."
        ;;
esac

NEOFORGE_PRERELEASE_NOTE=""
case "$NEOFORGE_VER" in
    *-alpha* | *-beta*)
        NEOFORGE_PRERELEASE_NOTE="> **Build note:** NeoForge \`${NEOFORGE_MC_VER}\` currently tracks a prerelease API line (\`${NEOFORGE_VER}\`). Pin your NeoForge server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md)."
        ;;
esac

STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT

# -----------------------------------------------------------------------------
# 1. Velocity StoreFront README (Modrinth / Hangar / CurseForge)
# -----------------------------------------------------------------------------
cat > "$STAGE/velocity.md" <<EOF
![StonyPerms Velocity](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-velocity.png)

[![Velocity](https://img.shields.io/badge/Velocity-${VELOCITY_API_VER}-7c3aed?style=flat-square)](https://papermc.io/software/velocity)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms Velocity** is a full proxy permissions engine, Gate-compatible HTTP + live SSE permissions hub, and embedded **StonyPermsWeb** UI host for **Velocity ${VELOCITY_MINOR}.x** (built against Velocity API \`${VELOCITY_API_VER}\`, Java \`${JAVA_VER}+\`).

Run Velocity as your network's standalone single source of truth — Paper / Folia, Fabric / Quilt, and PumpkinMC backends can bridge directly to Velocity over HTTP + SSE with zero Gate requirement — or connect Velocity in \`bridge\` mode to an upstream Gate or Velocity hub.

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), copy \`lp-migration.json.gz\` into StonyPerms' \`exports/\` folder, and run \`/spv import luckperms lp-migration.json.gz --replace\`. Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively, and \`/spv\` (\`/stonypermsvelocity\`) maintains broad LuckPerms-style CLI compatibility for migration and common administration while leaving \`/sp\` and \`/stonyperms\` free for backend game servers.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Velocity ${VELOCITY_MINOR}.x+** as a proxy hub (its Minecraft range follows Velocity) and **Minecraft ${PAPER_MC_VER}+ / Java ${JAVA_VER}+** on Java servers. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Key Features

- **Native Velocity Permissions (\`PermissionsSetupEvent\`):** On-demand \`PermissionProvider\` with exact nodes, wildcards (\`*\`, \`prefix.*\`), explicit denials, shorthand expansion (\`{a,b}\`, \`(a|b)\`, \`{1-N}\`), RE2 regular expressions (\`r=...\`), and live \`server=<backend>\` contexts.
- **Full Gate-Compatible HTTP + Live SSE Hub (\`[http_api]\`):** Opt-in embedded HTTP/HTTPS server exposing \`/v1/*\` snapshots, \`GET /v1/events\` SSE live invalidation, dual-tier read/write bearer tokens with rotation, per-IP rate limits, \`ETag\` caching, and idempotent audited writes.
- **Bundled StonyPermsWeb UI with Live Save & Zero-Knowledge E2E Paste:** Serves the full Web Permissions Editor (\`/spv editor\`), Verbose Viewer (\`/spv verbose paste\`), and Permission Tree (\`/spv tree\`) directly from Velocity with one-click **Live Save** — or **SP1E zero-knowledge AES-256-GCM encrypted links** (short \`p1_\` apply codes, key kept in the browser \`#fragment\`, self-hostable or opt-out) with automatic relay-free \`sp1_\`/\`sp2_\` fallback when the HTTP server is disabled. Try the [live demo](https://stonyperms.192015145.xyz/).
- **Multi-Backend Storage (JSON + HikariCP \`${HIKARI_VER}\` SQL):**
  - **JSON** *(default)* — crash-safe atomic flat files interchangeable with StonyPerms Gate and Pumpkin.
  - **SQLite** (\`${SQLITE_VER}\`), **MariaDB / MySQL** (\`${MARIADB_VER}\`), and **PostgreSQL** (\`${POSTGRES_VER}\`) implementing canonical schema v1.
- **Complete Admin CLI & Interactive Help:** Registers \`/spv\` and \`/stonypermsvelocity\` (leaving \`/sp\` and \`/stonyperms\` free for backend game servers) with full \`user\`, \`group\`, \`track\`, \`check\`, \`search\`, \`bulkupdate\`, \`export\`/\`import\`, \`networksync\`, \`verbose\`, \`editor\`, \`tree\`, and \`log\` trees, 4-page / 9-topic clickable help (\`/spv help <topic>\`), smart error hints with runnable examples, inline clickable pagination & \`bulkupdate\` confirm buttons, and full tab-completion.

---

## Installation & Quick Start

1. Download the latest \`stonyperms-java-velocity\` jar from the **Versions / Files** tab above.
2. Drop the jar into Velocity's \`plugins/\` directory (requires **Velocity ${VELOCITY_MINOR}.x** and **Java ${JAVA_VER}+**).
3. Start Velocity once to generate \`plugins/stonyperms/config.toml\`.

### Enable the HTTP/SSE Hub & Embedded Web UI (\`plugins/stonyperms/config.toml\`)

\`\`\`toml
mode = "standalone"

[standalone]
storage_type = "json" # json | sqlite | mysql | mariadb | postgresql

[http_api]
enabled = true
listen = "127.0.0.1:8737"
token_file = "api.token"
sse_enabled = true
# editor_public_url = "https://perms.example.com"
\`\`\`

Create a read token (\`openssl rand -hex 32 > plugins/stonyperms/api.token\`) and point your **Paper / Folia**, **Fabric / Quilt**, or **PumpkinMC** backends at \`http://127.0.0.1:8737\` (or your private tailnet/TLS address).

---

## Common Commands

Aliases on Velocity: \`/spv\`, \`/stonypermsvelocity\` (\`/sp\` and \`/stonyperms\` are intentionally left free so they always pass through to backend game servers — matching LuckPerms' proxy alias separation).

| Command | Action |
| :--- | :--- |
| \`/spv editor\` | Open the embedded StonyPermsWeb editor with Live Save |
| \`/spv user <player> parent add <group>\` | Add a player to a group |
| \`/spv user <player> parent addtemp <group> 7d\` | Grant a temporary rank |
| \`/spv group <group> permission set <node> true server=survival\` | Set a backend-scoped permission |
| \`/spv group <group> meta setprefix 50 "&c[Admin] "\` | Set a weighted prefix |
| \`/spv networksync\` | Reload storage and broadcast SSE updates to all connected backends |

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - The optional HTTP + SSE hub (\`[http_api]\`) is **disabled by default** and binds to \`127.0.0.1:8737\`; optional \`bridge\` mode connects only to your configured upstream hub URL.
  - When \`[http_api]\` is disabled and an admin explicitly runs \`/spv editor\`, \`/spv tree\`, or \`/spv verbose paste\`, StonyPerms encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`web_paste_url = ""\` to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Velocity \`/spv editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/spv tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/spv verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Velocity** *(this listing)* | Velocity \`${VELOCITY_API_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper \`${PAPER_MC_VER}\` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric** | Fabric \`${FABRIC_MC_VER}\` / Quilt (\`fabric-permissions-api\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms NeoForge** | NeoForge \`${NEOFORGE_MC_VER}\` (\`PermissionAPI\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 2. Paper StoreFront README (Modrinth / Hangar / CurseForge)
# -----------------------------------------------------------------------------
cat > "$STAGE/paper.md" <<EOF
![StonyPerms Paper](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-paper.png)

[![Paper](https://img.shields.io/badge/Paper-${PAPER_MC_VER}-ef4444?style=flat-square)](https://papermc.io/software/paper)
[![Folia](https://img.shields.io/badge/Folia-${PAPER_MC_VER}-dc2626?style=flat-square)](https://papermc.io/software/folia)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms Paper** is a dual-mode permissions plugin for **Paper ${PAPER_MC_VER}** and **Folia ${PAPER_MC_VER}** (Java \`${JAVA_VER}+\`). Run it **standalone** with local JSON or SQL storage (SQLite, MariaDB/MySQL, PostgreSQL), or run it in **bridge mode** synced in real time with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE).

**Platforms:** Paper \`${PAPER_MC_VER}\` · Folia \`${PAPER_MC_VER}\` — ships with \`folia-supported: true\` and native **EntityScheduler** / **GlobalRegionScheduler** / **AsyncScheduler** region-safe execution.

${PAPER_PRERELEASE_NOTE}

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), drop \`lp-migration.json.gz\` into \`plugins/StonyPerms/exports/\`, and run \`/sp import luckperms lp-migration.json.gz --replace\`. Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively, and \`/sp\` maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Paper / Folia ${PAPER_MC_VER}+ / Java ${JAVA_VER}+**. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **\`standalone\`** *(default)* | Single Paper or Folia servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (\`${SQLITE_VER}\`), **MariaDB/MySQL** (\`${MARIADB_VER}\`), or **PostgreSQL** (\`${POSTGRES_VER}\`) via HikariCP \`${HIKARI_VER}\` | \`/stonyperms\` and \`/sp\` |
| **\`bridge\`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live \`GET /v1/events\` SSE | \`/stonyperms\` and \`/sp\` *(Gate uses \`/spg\`, Velocity uses \`/spv\`)* |

---

## Key Features

- **Paper & Folia Compatible (\`folia-supported: true\`):** One jar runs on both Paper and Folia. On Folia, region-sensitive work uses Folia's native schedulers — **\`EntityScheduler\`** for per-player refreshes, \`PermissionAttachment\` application, and chat/tablist updates, **\`GlobalRegionScheduler\`** for server/world-wide ticks, and **\`AsyncScheduler\`** for non-region bridge/HTTP I/O — so StonyPerms never touches region-owned state from the wrong thread.
- **Native Bukkit Permission Materialization:** Applies resolved permissions, wildcards (\`*\`, \`plugin.*\`), explicit denials, shorthand expansion, RE2 regex (\`r=...\`), contexts (\`server\`, \`world\`), and temporary expiries directly into per-player Bukkit \`PermissionAttachment\`s.
- **Vault & PlaceholderAPI Built In:** Zero-shade soft integrations for **Vault** (\`Permission\` and \`Chat\`) and **PlaceholderAPI** (\`${PAPI_VER}\` compatible, \`%stonyperms_*%\` placeholders).
- **Chat & Tablist Formatting:** Built-in prefix/suffix chat and tablist formatting with network nickname support (\`meta.nickname\` / \`meta.nick\`).
- **Interactive \`/sp\` & \`/stonyperms\` CLI:** 4-page / 9-topic clickable Adventure help (\`/sp help <topic>\`), runnable error hints, inline clickable pagination & \`bulkupdate\` confirm buttons, and full tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Editor Integration (Live Save & Zero-Knowledge E2E Paste):** Running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` collects registered Bukkit plugin permissions and live world names automatically and opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable Adventure buttons — using Live Save through a Gate/Velocity hub, or **SP1E zero-knowledge AES-256-GCM encrypted links** with short \`p1_\` apply codes (opt-out or self-hostable, automatic relay-free \`#data=sp1_\` fallback) in standalone mode.
- **Resilient Failure Handling:** Configurable \`fail-closed\`, \`use-stale-on-error\`, \`stale-grace-seconds\`, and \`apply-to-ops\` policies. Last-known snapshots can serve during the stale grace window; after that, \`fail-closed=true\` denies managed permissions while \`fail-closed=false\` clears StonyPerms attachments and falls back to Bukkit defaults. \`apply-to-ops\` controls operator application explicitly.
- **Developer API:** Exposes \`StonyPermsAPI\` via Bukkit \`ServicesManager\` and fires \`StonyPermsUserUpdateEvent\`.

---

## Installation & Quick Start

1. Download the latest \`stonyperms-java-paper\` jar from the **Versions / Files** tab above.
2. Drop the jar into your **Paper** or **Folia** server's \`plugins/\` folder (requires **Paper ${PAPER_MC_VER}** or **Folia ${PAPER_MC_VER}** and **Java ${JAVA_VER}+**). The same jar declares \`folia-supported: true\`, so Folia loads it directly without a separate build and automatically routes scheduling through \`EntityScheduler\`, \`GlobalRegionScheduler\`, and \`AsyncScheduler\`.
3. Start once to generate \`plugins/StonyPerms/config.yml\`.

### Standalone Example (\`plugins/StonyPerms/config.yml\`)

\`\`\`yaml
mode: "standalone"
standalone:
  storage-type: "sqlite" # json | sqlite | mysql | mariadb | postgresql
  storage-dir: "data"
  default-group: "default"
\`\`\`

### Bridge Example (\`plugins/StonyPerms/config.yml\`)

\`\`\`yaml
mode: "bridge"
server-name: "survival"
bridge:
  url: "http://127.0.0.1:8737"
  token-file: "token" # chmod 600, or set STONYPERMS_TOKEN env var
  sse-enabled: true
\`\`\`

---

## PlaceholderAPI Placeholders

| Placeholder | Description |
| :--- | :--- |
| \`%stonyperms_primary_group%\` / \`%stonyperms_primary_group_display%\` | Primary group key / display name |
| \`%stonyperms_prefix%\` / \`%stonyperms_suffix%\` | Effective prefix / suffix |
| \`%stonyperms_groups%\` / \`%stonyperms_inherited_groups%\` | Comma-separated group keys |
| \`%stonyperms_weight%\` | Weight of highest weighted group |
| \`%stonyperms_meta_<key>%\` | Metadata value for \`<key>\` |
| \`%stonyperms_in_group_<group>%\` / \`%stonyperms_inherits_group_<group>%\` | Group membership boolean |
| \`%stonyperms_has_permission_<node>%\` / \`%stonyperms_check_permission_<node>%\` | Boolean / tri-state permission check |
| \`%stonyperms_expiry_time_<perm>%\` | Remaining duration on a temporary node |

---

## Platform Compatibility

- **Paper & Folia:** Runs natively on **Paper ${PAPER_MC_VER}** and **Folia ${PAPER_MC_VER}** from one jar with \`folia-supported: true\`. On Folia's regionized multithreading model, \`EntityScheduler\` runs per-entity/player work (permission materialization, refresh, chat/tablist updates), \`GlobalRegionScheduler\` runs global/world ticks, and \`AsyncScheduler\` runs async bridge/HTTP/SQL I/O — keeping StonyPerms region-thread safe without a separate Folia artifact.
- **Upstream note:** Folia ships in lockstep with Paper's \`${PAPER_MC_VER}\` prerelease line — pin a Paper or Folia build close to ${PAPER_API_VER}; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional \`bridge\` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`standalone.web-paste-url: ""\` to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone \`/sp editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/sp tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/sp verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Paper** *(this listing)* | Paper / Folia \`${PAPER_MC_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity \`${VELOCITY_API_VER}\` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric** | Fabric \`${FABRIC_MC_VER}\` / Quilt (\`fabric-permissions-api\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms NeoForge** | NeoForge \`${NEOFORGE_MC_VER}\` (\`PermissionAPI\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 3. Fabric StoreFront README (Modrinth / CurseForge)
# -----------------------------------------------------------------------------
cat > "$STAGE/fabric.md" <<EOF
![StonyPerms Fabric](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-fabric.png)

[![Minecraft](https://img.shields.io/badge/Minecraft-${FABRIC_MC_VER}-ef4444?style=flat-square)](https://fabricmc.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric_Loader-${FABRIC_LOADER_VER}+-38bdf8?style=flat-square)](https://fabricmc.net/)
[![Quilt Loader](https://img.shields.io/badge/Quilt_Loader-compatible-8b5cf6?style=flat-square)](https://quiltmc.org/)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms Fabric** is a server-side permissions mod for **Minecraft ${FABRIC_MC_VER}** on **Fabric** and **Quilt** (Fabric Loader \`${FABRIC_LOADER_VER}+\` or Quilt Loader, standard Fabric API \`${FABRIC_API_VER}\`, Java \`${JAVA_VER}+\`). Run **standalone** with local JSON or SQL storage, or run in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE).

**Platforms:** Fabric \`${FABRIC_MC_VER}\` · Quilt Loader (native Fabric mod support + standard Fabric API + \`fabric-permissions-api\`) — one Fabric mod jar serves both loaders.

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), copy \`lp-migration.json.gz\` into StonyPerms' \`exports/\` folder, and run \`/sp import luckperms lp-migration.json.gz --replace\`. Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively, and \`/sp\` (\`/stonyperms\`) maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Fabric / Quilt ${FABRIC_MC_VER}+ / Java ${JAVA_VER}+**. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Requirements

- **Minecraft:** \`${FABRIC_MC_VER}\` (server-side only — vanilla clients connect without installing any mods)
- **Java:** \`${JAVA_VER}+\`
- **Fabric Loader or Quilt Loader:** \`${FABRIC_LOADER_VER}+\` on Fabric, or Quilt Loader with matching Fabric compatibility
- **Fabric API:** \`${FABRIC_API_VER}\` (or matching \`${FABRIC_MC_VER}\` release) — used on both Fabric and Quilt Loader (QSL/QFAPI are discontinued)
- **fabric-permissions-api:** \`${FABRIC_PERMS_VER}\` (\`fabric-permissions-api-v0\`) — **bundled inside the jar via Jar-in-Jar** (no separate download required)
- **Vanilla Permissions *(optional, recommended)*:** Use the official [Vanilla Permissions on Modrinth](https://modrinth.com/mod/vanilla-permissions) or [Essential Permissions on CurseForge](https://www.curseforge.com/minecraft/mc-mods/essential-permissions) if you want \`minecraft.command.<cmd>\` and \`minecraft.bypass.*\` nodes for vanilla commands (same requirement as LuckPerms on Fabric)

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **\`standalone\`** *(default)* | Single Fabric or Quilt servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (\`${SQLITE_VER}\`), **MariaDB/MySQL** (\`${MARIADB_VER}\`), or **PostgreSQL** (\`${POSTGRES_VER}\`) via HikariCP \`${HIKARI_VER}\` | \`/stonyperms\` and \`/sp\` |
| **\`bridge\`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live \`GET /v1/events\` SSE | \`/stonyperms\` and \`/sp\` *(Gate uses \`/spg\`, Velocity uses \`/spv\`)* |

---

## Key Features

- **Fabric & Quilt Compatible:** Ships as a standard server-side Fabric mod that also loads natively on **Quilt Loader** via \`fabric.mod.json\` with standard **Fabric API** and \`fabric-permissions-api\` — the same \`stonyperms-java-fabric-<version>.jar\` works on both loaders with no separate Quilt build or discontinued QFAPI required.
- **On-Demand \`fabric-permissions-api\` Provider (v0 + v1):** Answers online, offline, and Permission API v1 identifier checks (including \`/\` path normalization and non-boolean typed \`Codec\` meta decoding) with full exact, wildcard (\`*\`, \`mod.*\`), shorthand, RE2 regex (\`r=...\`), expiry, and context (\`server\`, \`world\`) evaluation.
- **Options / Meta Provider:** Serves \`prefix\`, \`suffix\`, and arbitrary metadata keys directly through \`fabric-permissions-api\` \`Options\`.
- **Automatic Brigadier Command Tree Sync:** Resends the Brigadier command tree to players automatically when updated permission snapshots arrive after join or live SSE push.
- **Chat & Display Name Formatting:** Built-in prefix/suffix chat and display formatting with synced nickname support (\`meta.nickname\` / \`meta.nick\`).
- **Self-Contained Jar-in-Jar:** Bundles \`fabric-permissions-api\` (\`${FABRIC_PERMS_VER}\`), \`core\`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers cleanly via Fabric Jar-in-Jar — only **Fabric API** is needed alongside StonyPerms.
- **Interactive \`/sp\` & \`/stonyperms\` CLI:** 4-page / 9-topic clickable help (\`/sp help <topic>\`), runnable error hints, inline clickable pagination & \`bulkupdate\` confirm buttons, and full Brigadier tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Integration & Mod API:** Open the [StonyPermsWeb Editor](https://stonyperms.192015145.xyz/), Permission Tree, and Verbose Viewer from \`/sp editor\` or \`/stonyperms editor\` with clickable chat buttons — Live Save over a Gate/Velocity hub or **SP1E zero-knowledge AES-256-GCM encrypted links** with short \`p1_\` apply codes (opt-out or self-hostable, automatic relay-free fallback) standalone — and hook into \`StonyPermsFabricMod.api()\` + \`StonyPermsEvents.USER_UPDATED\` / \`CHANGE_RECEIVED\`.

---

## Installation & Quick Start

1. Download the latest \`stonyperms-java-fabric\` jar from the **Files / Versions** tab above.
2. Place \`stonyperms-java-fabric-<version>.jar\` and **Fabric API** into your server's \`mods/\` directory (\`fabric-permissions-api\` \`${FABRIC_PERMS_VER}\` is bundled automatically via Jar-in-Jar).
3. Start once to generate \`config/stonyperms.toml\` (legacy \`config/stonyperms.json\` auto-migrates with a backup).

### Standalone Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "standalone"

[standalone]
storage_type = "sqlite"
storage_dir = "stonyperms/data"
default_group = "default"
\`\`\`

### Bridge Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "bridge"
server_name = "survival"

[bridge]
url = "http://127.0.0.1:8737"
token_file = "token" # chmod 600, or set STONYPERMS_TOKEN env var
sse_enabled = true
\`\`\`

---

## Platform Compatibility

- **Fabric & Quilt:** One Fabric mod jar runs on **Fabric** (Fabric Loader + Fabric API) and natively on **Quilt Loader** (with standard **Fabric API** and \`fabric-permissions-api\`). No separate Quilt build or discontinued QSL/QFAPI is needed; Quilt's Fabric compatibility layer loads the standard \`fabric.mod.json\` metadata, JiJ libraries, and entrypoints.
- **Quilt setup:** Install Quilt Loader for \`${FABRIC_MC_VER}\` (with \`fabricloader\` compatibility satisfying Fabric API), standard **Fabric API** \`${FABRIC_API_VER}\`, and \`stonyperms-java-fabric-<version>.jar\` (which bundles \`fabric-permissions-api\` \`${FABRIC_PERMS_VER}\`) in \`mods/\`.

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional \`bridge\` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`[standalone] web_paste_url = ""\` to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone \`/sp editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/sp tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/sp verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Fabric** *(this listing)* | Fabric / Quilt \`${FABRIC_MC_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity \`${VELOCITY_API_VER}\` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper \`${PAPER_MC_VER}\` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms NeoForge** | NeoForge \`${NEOFORGE_MC_VER}\` (\`PermissionAPI\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 4. NeoForge StoreFront README (Modrinth / CurseForge)
# -----------------------------------------------------------------------------
cat > "$STAGE/neoforge.md" <<EOF
![StonyPerms NeoForge](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-neoforge.png)

[![Minecraft](https://img.shields.io/badge/Minecraft-${NEOFORGE_MC_VER}-ef4444?style=flat-square)](https://neoforged.net/)
[![NeoForge](https://img.shields.io/badge/NeoForge-${NEOFORGE_VER_BADGE}-f59e0b?style=flat-square)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms NeoForge** is a server-side permissions mod for **Minecraft ${NEOFORGE_MC_VER}** on **NeoForge** (\`${NEOFORGE_VER}\`, Java \`${JAVA_VER}+\`). Run **standalone** with local JSON or SQL storage, or run in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE). Pair it with the same family's **Paper / Folia** and **Fabric / Quilt** adapters on your other backends.

${NEOFORGE_PRERELEASE_NOTE}

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), copy \`lp-migration.json.gz\` into StonyPerms' \`exports/\` folder, and run \`/sp import luckperms lp-migration.json.gz --replace\`. Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively, and \`/sp\` (\`/stonyperms\`) maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **NeoForge ${NEOFORGE_MC_VER}+ / Java ${JAVA_VER}+**. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **\`standalone\`** *(default)* | Single NeoForge servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (\`${SQLITE_VER}\`), **MariaDB/MySQL** (\`${MARIADB_VER}\`), or **PostgreSQL** (\`${POSTGRES_VER}\`) via HikariCP \`${HIKARI_VER}\` | \`/stonyperms\` and \`/sp\` |
| **\`bridge\`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live \`GET /v1/events\` SSE | \`/stonyperms\` and \`/sp\` *(Gate uses \`/spg\`, Velocity uses \`/spv\`)* |

---

## Key Features

- **Native NeoForge \`IPermissionHandler\` (\`stonyperms:handler\`, Auto-Activated):** Registers via \`PermissionGatherEvent.Handler\`, automatically activates over \`neoforge:default_handler\` (while preserving any third-party handler explicitly set in \`config/neoforge-synced.toml\`), and answers online (\`ServerPlayer\`) and offline (\`UUID\`) \`PermissionNode\` checks (\`BOOLEAN\`, \`STRING\`, \`INTEGER\`, \`COMPONENT\`) with dynamic context forwarding and clean fallback to each node's default resolver on \`UNDEFINED\`.
- **Full Evaluation Spec:** Exact nodes, wildcards (\`*\`, \`mod.*\`), explicit denials, shorthand expansion, RE2 regex (\`r=...\`), expiry, inheritance weights, tracks, and \`server\` / \`world\` / \`dimension-type\` / \`gamemode\` contexts.
- **Automatic Brigadier Command Tree Sync:** Resends the Brigadier command tree to players when updated snapshots arrive after join or live SSE push.
- **Chat & Tablist Formatting:** Built-in prefix/suffix scoreboard team sorting and chat formatting with synced nickname support (\`meta.nickname\` / \`meta.nick\`).
- **Self-Contained \`jarJar\` Packaging:** Bundles \`core\`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers inside one server-only mod jar — vanilla clients connect without installing any mods. *(Note: upstream NeoForge does not wrap vanilla commands in \`PermissionAPI\`; only mods registering \`PermissionNode\`s are intercepted.)*
- **Interactive \`/sp\` & \`/stonyperms\` CLI:** 4-page / 9-topic clickable help (\`/sp help <topic>\`), runnable error hints, inline clickable pagination & \`bulkupdate\` confirm buttons, and full Brigadier tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Integration & Mod Events:** Automatically collects all registered NeoForge \`PermissionNode\`s for \`/sp editor\` and \`/sp tree\`, opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable chat buttons (Live Save over a Gate/Velocity hub or **SP1E zero-knowledge AES-256-GCM encrypted links** with short \`p1_\` apply codes standalone; opt-out or self-hostable with automatic relay-free fallback), and posts \`NeoForgeEvents\` on \`NeoForge.EVENT_BUS\`.

---

## Installation & Quick Start

1. Download the latest \`stonyperms-java-neoforge\` jar from the **Files / Versions** tab above.
2. Drop the jar into your NeoForge server's \`mods/\` folder (requires **Minecraft ${NEOFORGE_MC_VER}**, **NeoForge ${NEOFORGE_VER}**, and **Java ${JAVA_VER}+**).
3. Start the server — StonyPerms generates \`config/stonyperms.toml\` (auto-migrating any legacy \`config/stonyperms.json\`) and automatically activates \`stonyperms:handler\` over \`neoforge:default_handler\` (only set \`permissionHandler = "stonyperms:handler"\` in \`config/neoforge-synced.toml\` if overriding another permission mod).

### Standalone Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "standalone"

[standalone]
storage_type = "sqlite"
storage_dir = "stonyperms/data"
default_group = "default"
\`\`\`

### Bridge Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "bridge"
server_name = "modded"

[bridge]
url = "http://127.0.0.1:8737"
token_file = "token" # chmod 600, or set STONYPERMS_TOKEN env var
sse_enabled = true
\`\`\`

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional \`bridge\` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`[standalone] web_paste_url = ""\` to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone \`/sp editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/sp tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/sp verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms NeoForge** *(this listing)* | NeoForge \`${NEOFORGE_MC_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity \`${VELOCITY_API_VER}\` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper \`${PAPER_MC_VER}\` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric** | Fabric \`${FABRIC_MC_VER}\` / Quilt (\`fabric-permissions-api\`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 5. Unified Mods StoreFront README (CurseForge Mods: Fabric / Quilt + NeoForge)
# -----------------------------------------------------------------------------
cat > "$STAGE/mods.md" <<EOF
![StonyPerms Mods](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-mods.png)

[![Minecraft](https://img.shields.io/badge/Minecraft-${FABRIC_MC_VER}-ef4444?style=flat-square)](https://minecraft.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric_Loader-${FABRIC_LOADER_VER}+-38bdf8?style=flat-square)](https://fabricmc.net/)
[![Quilt Loader](https://img.shields.io/badge/Quilt_Loader-compatible-8b5cf6?style=flat-square)](https://quiltmc.org/)
[![NeoForge](https://img.shields.io/badge/NeoForge-${NEOFORGE_VER_BADGE}-f59e0b?style=flat-square)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms** is a server-side permissions mod for **Minecraft ${FABRIC_MC_VER}** on **Fabric**, **Quilt**, and **NeoForge** (Java \`${JAVA_VER}+\`). Run it **standalone** with local JSON or SQL storage (SQLite, MariaDB/MySQL, PostgreSQL), or run it in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE). Vanilla clients connect without installing any mods.

${NEOFORGE_PRERELEASE_NOTE}

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), copy \`lp-migration.json.gz\` into StonyPerms' \`exports/\` folder, and run \`/sp import luckperms lp-migration.json.gz --replace\`. Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively, and \`/sp\` (\`/stonyperms\`) maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Fabric / Quilt ${FABRIC_MC_VER}+ and NeoForge ${NEOFORGE_MC_VER}+ / Java ${JAVA_VER}+**. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Choosing the Right File & Requirements

| Loader | File in **Files / Versions** | Requirements |
| :--- | :--- | :--- |
| **Fabric / Quilt** | \`stonyperms-java-fabric-<version>.jar\` | Minecraft \`${FABRIC_MC_VER}\`, Java \`${JAVA_VER}+\`, Fabric Loader \`${FABRIC_LOADER_VER}+\` (or Quilt Loader with matching Fabric compatibility), **Fabric API** \`${FABRIC_API_VER}\`. \`fabric-permissions-api\` \`${FABRIC_PERMS_VER}\` is **bundled via Jar-in-Jar** (no separate download). |
| **NeoForge** | \`stonyperms-java-neoforge-<version>.jar\` | Minecraft \`${NEOFORGE_MC_VER}\`, Java \`${JAVA_VER}+\`, **NeoForge** \`${NEOFORGE_VER}\`. Self-contained via \`jarJar\` — no extra library mods required. |

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **\`standalone\`** *(default)* | Single Fabric, Quilt, or NeoForge servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (\`${SQLITE_VER}\`), **MariaDB/MySQL** (\`${MARIADB_VER}\`), or **PostgreSQL** (\`${POSTGRES_VER}\`) via HikariCP \`${HIKARI_VER}\` | \`/stonyperms\` and \`/sp\` |
| **\`bridge\`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live \`GET /v1/events\` SSE | \`/stonyperms\` and \`/sp\` *(Gate uses \`/spg\`, Velocity uses \`/spv\`)* |

---

## Key Features

- **Native Fabric / Quilt \`fabric-permissions-api\` Provider (v0 + v1):** Answers online, offline, and Permission API v1 identifier checks (including \`/\` path normalization and non-boolean typed \`Codec\` meta decoding) plus \`Options\` (\`prefix\`, \`suffix\`, metadata). One Fabric mod jar runs natively on both **Fabric** and **Quilt Loader** with standard **Fabric API** (no discontinued QSL/QFAPI required). For vanilla command nodes (\`minecraft.command.<cmd>\`), use the official [Vanilla Permissions on Modrinth](https://modrinth.com/mod/vanilla-permissions) or [Essential Permissions on CurseForge](https://www.curseforge.com/minecraft/mc-mods/essential-permissions) alongside StonyPerms (same requirement as LuckPerms on Fabric); upstream NeoForge does not wrap vanilla commands in \`PermissionAPI\`.
- **Native NeoForge \`IPermissionHandler\` (\`stonyperms:handler\`, Auto-Activated):** Registers via \`PermissionGatherEvent.Handler\`, automatically activates over \`neoforge:default_handler\` (preserving any explicit third-party handler in \`config/neoforge-synced.toml\`), answers online (\`ServerPlayer\`) and offline (\`UUID\`) \`PermissionNode\` checks (\`BOOLEAN\`, \`STRING\`, \`INTEGER\`, \`COMPONENT\`), and collects registered nodes automatically for \`/sp editor\` and \`/sp tree\`.
- **Full Evaluation Spec:** Exact nodes, wildcards (\`*\`, \`mod.*\`), explicit denials, shorthand expansion, RE2 regex (\`r=...\`), expiry, inheritance weights, tracks, and \`server\` / \`world\` / \`dimension-type\` / \`gamemode\` contexts.
- **Automatic Brigadier Command Tree Sync & Formatting:** Resends the Brigadier command tree to players automatically on join and live SSE updates, with built-in prefix/suffix chat, display name / tablist formatting, and synced nicknames (\`meta.nickname\` / \`meta.nick\`).
- **Interactive \`/sp\` & \`/stonyperms\` CLI:** 4-page / 9-topic clickable help (\`/sp help <topic>\`), runnable error hints, inline clickable pagination & \`bulkupdate\` confirm buttons, and full Brigadier tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Editor, Tree & Verbose Viewer:** Open [StonyPermsWeb](https://stonyperms.192015145.xyz/) from \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` with clickable chat links — Live Save over a Gate/Velocity hub, or **SP1E zero-knowledge AES-256-GCM encrypted links** with short \`p1_\` apply codes standalone (opt-out or self-hostable with automatic relay-free fallback).
- **Self-Contained Packaging & Mod API:** Bundles \`core\`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers cleanly via Jar-in-Jar / \`jarJar\`, and exposes \`StonyPermsFabricMod.api()\` + \`StonyPermsEvents\` (Fabric/Quilt) and \`NeoForgeEvents\` on \`NeoForge.EVENT_BUS\` (NeoForge).

---

## Installation & Quick Start

1. Download the matching jar (\`stonyperms-java-fabric\` for Fabric/Quilt or \`stonyperms-java-neoforge\` for NeoForge) from the **Files / Versions** tab above.
2. Drop it into your server's \`mods/\` folder (on Fabric/Quilt, also install **Fabric API**).
3. Start the server once to generate \`config/stonyperms.toml\` (legacy \`config/stonyperms.json\` auto-migrates with a backup).

### Standalone Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "standalone"

[standalone]
storage_type = "sqlite"
storage_dir = "stonyperms/data"
default_group = "default"
\`\`\`

### Bridge Example (\`config/stonyperms.toml\`)

\`\`\`toml
mode = "bridge"
server_name = "survival"

[bridge]
url = "http://127.0.0.1:8737"
token_file = "token" # chmod 600, or set STONYPERMS_TOKEN env var
sse_enabled = true
\`\`\`

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional \`bridge\` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`[standalone] web_paste_url = ""\` to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone \`/sp editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/sp tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/sp verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Fabric & NeoForge** *(this listing)* | Fabric / Quilt \`${FABRIC_MC_VER}\` & NeoForge \`${NEOFORGE_MC_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper \`${PAPER_MC_VER}\` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity \`${VELOCITY_API_VER}\` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 6. Unified Hangar StoreFront README (Paper / Folia + Velocity)
# -----------------------------------------------------------------------------
cat > "$STAGE/hangar.md" <<EOF
![StonyPerms Plugins](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-hangar.png)

[![Paper](https://img.shields.io/badge/Paper-${PAPER_MC_VER}-ef4444?style=flat-square)](https://papermc.io/software/paper)
[![Folia](https://img.shields.io/badge/Folia-${PAPER_MC_VER}-dc2626?style=flat-square)](https://papermc.io/software/folia)
[![Velocity](https://img.shields.io/badge/Velocity-${VELOCITY_API_VER}-7c3aed?style=flat-square)](https://papermc.io/software/velocity)
[![Java](https://img.shields.io/badge/Java-${JAVA_VER}+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms** is a modern contextual permissions suite for **Paper ${PAPER_MC_VER}**, **Folia ${PAPER_MC_VER}**, and **Velocity ${VELOCITY_MINOR}.x** (Java \`${JAVA_VER}+\`). Run **Paper/Folia** standalone with local JSON/SQL storage, or run **Velocity** as your network's Gate-compatible HTTP + live SSE permissions hub (with embedded **StonyPermsWeb** UI) syncing Paper, Folia, Fabric/Quilt, NeoForge, and PumpkinMC backends in real time.

${PAPER_PRERELEASE_NOTE}

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (\`/lp export lp-migration\`), copy \`lp-migration.json.gz\` into \`plugins/StonyPerms/exports/\` (or \`plugins/stonyperms/exports/\` on Velocity), and run \`/sp import luckperms lp-migration.json.gz --replace\` (or \`/spv import luckperms ...\` on Velocity). Groups, weights, prefixes/suffixes, contexts, regex \`r=\` nodes, temporary expiries, tracks, and users import natively with broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Paper / Folia ${PAPER_MC_VER}+ and Velocity ${VELOCITY_MINOR}.x / Java ${JAVA_VER}+**. Legacy Minecraft \`1.8\`–\`1.21\` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Choosing the Right File

| Platform | File in **Versions** | Commands | Highlights |
| :--- | :--- | :--- | :--- |
| **Paper / Folia** | \`stonyperms-java-paper-<version>.jar\` → \`plugins/\` | \`/sp\`, \`/stonyperms\` | Native Folia \`folia-supported: true\` region-safe schedulers, **Vault** (\`Permission\` + \`Chat\`), **PlaceholderAPI** (\`${PAPI_VER}\`), chat/tablist/nickname formatting, standalone JSON/SQL or live bridge mode. |
| **Velocity** | \`stonyperms-java-velocity-<version>.jar\` → \`plugins/\` | \`/spv\`, \`/stonypermsvelocity\` | Full proxy permissions engine + Gate-compatible HTTP/SSE hub + embedded **StonyPermsWeb** UI with live save, standalone JSON/SQL or upstream bridge mode. |

---

## Key Features

- **Dual-Mode Everywhere (\`standalone\` or \`bridge\`):** Both Paper/Folia and Velocity ship with local **JSON**, **SQLite** (\`${SQLITE_VER}\`), **MariaDB/MySQL** (\`${MARIADB_VER}\`), and **PostgreSQL** (\`${POSTGRES_VER}\`) via HikariCP \`${HIKARI_VER}\` — or bridge over Bearer HTTP + \`GET /v1/events\` SSE so connected backends receive revision invalidations.
- **Native Folia & Paper Ecosystem Hooks:** Region-safe \`EntityScheduler\` / \`GlobalRegionScheduler\` / \`AsyncScheduler\` execution, full **Vault** \`Permission\` + \`Chat\` provider, **PlaceholderAPI** expansion (\`%stonyperms_prefix%\`, \`%stonyperms_suffix%\`, \`%stonyperms_primary_group%\`, \`%stonyperms_meta_<key>%\`, \`%stonyperms_has_permission_<node>%\`, \`%stonyperms_in_group_<group>%\`, \`%stonyperms_expiry_time_<perm>%\`), and native Adventure chat/display formatting.
- **Velocity HTTP/SSE Hub & Embedded StonyPermsWeb:** Serve the full \`/v1/*\` REST API, live SSE event stream, and built-in **StonyPermsWeb** Editor directly from Velocity (using \`/spv editor\` for Live Save), or use **SP1E zero-knowledge AES-256-GCM encrypted links** with short \`p1_\` apply codes in standalone mode (opt-out or self-hostable with automatic relay-free fallback).
- **Full Evaluation Spec:** Exact nodes, wildcards (\`*\`, \`plugin.*\`), explicit denials, shorthand expansion, RE2 regex (\`r=...\`), temporary expiries, inheritance weights, promotion/demotion tracks, and contextual matching (\`server\`, \`world\`, \`dimension-type\`, \`gamemode\`).
- **Interactive CLI:** 4-page / 9-topic clickable help (\`/sp help <topic>\` / \`/spv help <topic>\`), runnable error hints, inline clickable pagination & \`bulkupdate\` confirm buttons, and full tab-completion.

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional \`bridge\` mode connects solely to the server admin's own configured Gate or Velocity hub URL; the Velocity HTTP/SSE hub binds loopback (\`127.0.0.1:8737\`) by default with Bearer token authentication.
  - In standalone mode without a local web host, running \`/sp editor\`, \`/sp tree\`, or \`/sp verbose paste\` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL \`#fragment\`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay \`https://stonyperms-paste.192015145.xyz\`. Set \`web_paste_url = ""\` (or \`standalone.web-paste-url: ""\` on Paper) to opt out completely (relay-free \`#data=sp1_\` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone \`/sp editor\` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. \`/sp tree\` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. \`/sp verbose paste\` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports \`ttlSeconds=3600\` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Paper & Velocity** *(this listing)* | Paper \`${PAPER_MC_VER}\` / Folia & Velocity \`${VELOCITY_API_VER}\` (Java ${JAVA_VER}+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric & NeoForge** | Fabric / Quilt \`${FABRIC_MC_VER}\` & NeoForge \`${NEOFORGE_MC_VER}\` | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
EOF

# -----------------------------------------------------------------------------
# 7. Index README
# -----------------------------------------------------------------------------
cat > "$STAGE/README.md" <<'EOF'
# StoreFront Descriptions (`stonyperms-java`)

Auto-generated, storefront-ready Markdown descriptions for each Java variant (both unified multi-loader listings and standalone per-platform descriptions) using pure GitHub-Flavored Markdown (no raw HTML wrappers) and absolute HTTPS PNG banners + dynamic Shields.io badges.

| Variant | Description File | Recommended Storefronts | Project Icon (`512x512` PNG) | Banner (`1200x320` PNG) |
| :--- | :--- | :--- | :--- | :--- |
| **StonyPerms Mods** *(Fabric / Quilt + NeoForge)* | [`mods.md`](mods.md) | CurseForge (`Mods`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-mods.png`](../assets/storefront-banner-mods.png) |
| **StonyPerms Plugins** *(Paper / Folia + Velocity)* | [`hangar.md`](hangar.md) | Hangar (`Paper`, `Folia`, `Velocity`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-hangar.png`](../assets/storefront-banner-hangar.png) |
| **StonyPerms Paper** | [`paper.md`](paper.md) | CurseForge (`Bukkit Plugins`), Modrinth | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-paper.png`](../assets/storefront-banner-paper.png) |
| **StonyPerms Velocity** | [`velocity.md`](velocity.md) | Standalone Velocity listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-velocity.png`](../assets/storefront-banner-velocity.png) |
| **StonyPerms Fabric** | [`fabric.md`](fabric.md) | Standalone Fabric/Quilt listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-fabric.png`](../assets/storefront-banner-fabric.png) |
| **StonyPerms NeoForge** | [`neoforge.md`](neoforge.md) | Standalone NeoForge listings | [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) | [`docs/assets/storefront-banner-neoforge.png`](../assets/storefront-banner-neoforge.png) |

## Format Notes

- **Descriptions:** Copy the contents of the matching `.md` file directly into CurseForge, Hangar, or Modrinth's Markdown description editor (`mods.md` for CurseForge Mods, `paper.md` for CurseForge Bukkit Plugins, `hangar.md` for unified Hangar Paper/Folia + Velocity).
- **Platform tags:** Publish **StonyPerms Paper** with the `Paper` and `Folia` platform tags (Hangar supports both; CurseForge Bukkit Plugins uses the Bukkit MC version). Publish **StonyPerms Fabric** with the `Fabric` and `Quilt` platform tags (standard Fabric mod jar loaded natively by Quilt Loader with Fabric API).
- **Images:** Uses `PNG` banners hosted from `raw.githubusercontent.com` plus `img.shields.io` dynamic release/platform badges so images render reliably without raw HTML width hacks. Upload [`docs/assets/storefront-icon-curseforge.png`](../assets/storefront-icon-curseforge.png) (**exactly `400x400` PNG**) as the CurseForge project avatar; CurseForge requires exactly 400×400 and advises against WebP. Upload [`docs/assets/storefront-icon.png`](../assets/storefront-icon.png) (`512x512` PNG) for Hangar, Modrinth, and other storefronts.
- **Auto-updated:** Regenerated from `core/build.gradle.kts`, `paper/build.gradle.kts`, `fabric/build.gradle.kts`, `neoforge/build.gradle.kts`, and `velocity/build.gradle.kts` by `./scripts/generate-storefronts.sh` and verified in CI (`--check`) plus `.github/workflows/storefront-sync.yml`.
EOF

if [[ "$CHECK" == true ]]; then
    drift=0
    for f in velocity.md paper.md fabric.md neoforge.md mods.md hangar.md README.md; do
        if [[ ! -f "$OUT_DIR/$f" ]] || ! cmp -s "$STAGE/$f" "$OUT_DIR/$f"; then
            printf 'generate-storefronts: drift detected in docs/storefront/%s\n' "$f" >&2
            diff -u "$OUT_DIR/$f" "$STAGE/$f" >&2 || true
            drift=1
        fi
    done
    if [[ "$drift" -ne 0 ]]; then
        printf 'generate-storefronts: run ./scripts/generate-storefronts.sh to refresh docs/storefront/\n' >&2
        exit 1
    fi
    printf 'generate-storefronts: docs/storefront/ is up to date\n'
    exit 0
fi

mkdir -p "$OUT_DIR"
cp "$STAGE/velocity.md" "$OUT_DIR/velocity.md"
cp "$STAGE/paper.md" "$OUT_DIR/paper.md"
cp "$STAGE/fabric.md" "$OUT_DIR/fabric.md"
cp "$STAGE/neoforge.md" "$OUT_DIR/neoforge.md"
cp "$STAGE/mods.md" "$OUT_DIR/mods.md"
cp "$STAGE/hangar.md" "$OUT_DIR/hangar.md"
cp "$STAGE/README.md" "$OUT_DIR/README.md"
printf 'generate-storefronts: wrote docs/storefront/{velocity.md,paper.md,fabric.md,neoforge.md,mods.md,hangar.md,README.md}\n'
