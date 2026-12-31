![StonyPerms Paper](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-paper.png)

[![Paper](https://img.shields.io/badge/Paper-26.4.1-ef4444?style=flat-square)](https://papermc.io/software/paper)
[![Folia](https://img.shields.io/badge/Folia-26.4.1-dc2626?style=flat-square)](https://papermc.io/software/folia)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms Paper** is a dual-mode permissions plugin for **Paper 26.4.1** and **Folia 26.4.1** (Java `25+`). Run it **standalone** with local JSON or SQL storage (SQLite, MariaDB/MySQL, PostgreSQL), or run it in **bridge mode** synced in real time with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE).

**Platforms:** Paper `26.4.1` · Folia `26.4.1` — ships with `folia-supported: true` and native **EntityScheduler** / **GlobalRegionScheduler** / **AsyncScheduler** region-safe execution.

> **Build note:** Paper and Folia `26.4.1` currently track a prerelease API line (`26.4.1.build.90-beta`). Pin your Paper or Folia server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), drop `lp-migration.json.gz` into `plugins/StonyPerms/exports/`, and run `/sp import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/sp` maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Paper / Folia 26.4.1+ / Java 25+**. Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **`standalone`** *(default)* | Single Paper or Folia servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (`3.54.1.0`), **MariaDB/MySQL** (`4.0.0`), or **PostgreSQL** (`42.7.14`) via HikariCP `7.1.0` | `/stonyperms` and `/sp` |
| **`bridge`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live `GET /v1/events` SSE | `/stonyperms` and `/sp` *(Gate uses `/spg`, Velocity uses `/spv`)* |

---

## Key Features

- **Paper & Folia Compatible (`folia-supported: true`):** One jar runs on both Paper and Folia. On Folia, region-sensitive work uses Folia's native schedulers — **`EntityScheduler`** for per-player refreshes, `PermissionAttachment` application, and chat/tablist updates, **`GlobalRegionScheduler`** for server/world-wide ticks, and **`AsyncScheduler`** for non-region bridge/HTTP I/O — so StonyPerms never touches region-owned state from the wrong thread.
- **Native Bukkit Permission Materialization:** Applies resolved permissions, wildcards (`*`, `plugin.*`), explicit denials, shorthand expansion, RE2 regex (`r=...`), contexts (`server`, `world`), and temporary expiries directly into per-player Bukkit `PermissionAttachment`s.
- **Vault & PlaceholderAPI Built In:** Zero-shade soft integrations for **Vault** (`Permission` and `Chat`) and **PlaceholderAPI** (`2.12.3` compatible, `%stonyperms_*%` placeholders).
- **Chat & Tablist Formatting:** Built-in prefix/suffix chat and tablist formatting with network nickname support (`meta.nickname` / `meta.nick`).
- **Interactive `/sp` & `/stonyperms` CLI:** 4-page / 9-topic clickable Adventure help (`/sp help <topic>`), runnable error hints, inline clickable pagination & `bulkupdate` confirm buttons, and full tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Editor Integration (Live Save & Zero-Knowledge E2E Paste):** Running `/sp editor`, `/sp tree`, or `/sp verbose paste` collects registered Bukkit plugin permissions and live world names automatically and opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable Adventure buttons — using Live Save through a Gate/Velocity hub, or **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes (opt-out or self-hostable, automatic relay-free `#data=sp1_` fallback) in standalone mode.
- **Resilient Failure Handling:** Configurable `fail-closed`, `use-stale-on-error`, `stale-grace-seconds`, and `apply-to-ops` policies. Last-known snapshots can serve during the stale grace window; after that, `fail-closed=true` denies managed permissions while `fail-closed=false` clears StonyPerms attachments and falls back to Bukkit defaults. `apply-to-ops` controls operator application explicitly.
- **Developer API:** Exposes `StonyPermsAPI` via Bukkit `ServicesManager` and fires `StonyPermsUserUpdateEvent`.

---

## Installation & Quick Start

1. Download the latest `stonyperms-java-paper` jar from the **Versions / Files** tab above.
2. Drop the jar into your **Paper** or **Folia** server's `plugins/` folder (requires **Paper 26.4.1** or **Folia 26.4.1** and **Java 25+**). The same jar declares `folia-supported: true`, so Folia loads it directly without a separate build and automatically routes scheduling through `EntityScheduler`, `GlobalRegionScheduler`, and `AsyncScheduler`.
3. Start once to generate `plugins/StonyPerms/config.yml`.

### Standalone Example (`plugins/StonyPerms/config.yml`)

```yaml
mode: "standalone"
standalone:
  storage-type: "sqlite" # json | sqlite | mysql | mariadb | postgresql
  storage-dir: "data"
  default-group: "default"
```

### Bridge Example (`plugins/StonyPerms/config.yml`)

```yaml
mode: "bridge"
server-name: "survival"
bridge:
  url: "http://127.0.0.1:8737"
  token-file: "token" # chmod 600, or set STONYPERMS_TOKEN env var
  sse-enabled: true
```

---

## PlaceholderAPI Placeholders

| Placeholder | Description |
| :--- | :--- |
| `%stonyperms_primary_group%` / `%stonyperms_primary_group_display%` | Primary group key / display name |
| `%stonyperms_prefix%` / `%stonyperms_suffix%` | Effective prefix / suffix |
| `%stonyperms_groups%` / `%stonyperms_inherited_groups%` | Comma-separated group keys |
| `%stonyperms_weight%` | Weight of highest weighted group |
| `%stonyperms_meta_<key>%` | Metadata value for `<key>` |
| `%stonyperms_in_group_<group>%` / `%stonyperms_inherits_group_<group>%` | Group membership boolean |
| `%stonyperms_has_permission_<node>%` / `%stonyperms_check_permission_<node>%` | Boolean / tri-state permission check |
| `%stonyperms_expiry_time_<perm>%` | Remaining duration on a temporary node |

---

## Platform Compatibility

- **Paper & Folia:** Runs natively on **Paper 26.4.1** and **Folia 26.4.1** from one jar with `folia-supported: true`. On Folia's regionized multithreading model, `EntityScheduler` runs per-entity/player work (permission materialization, refresh, chat/tablist updates), `GlobalRegionScheduler` runs global/world ticks, and `AsyncScheduler` runs async bridge/HTTP/SQL I/O — keeping StonyPerms region-thread safe without a separate Folia artifact.
- **Upstream note:** Folia ships in lockstep with Paper's `26.4.1` prerelease line — pin a Paper or Folia build close to 26.4.1.build.90-beta; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional `bridge` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running `/sp editor`, `/sp tree`, or `/sp verbose paste` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL `#fragment`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay `https://stonyperms-paste.192015145.xyz`. Set `standalone.web-paste-url: ""` to opt out completely (relay-free `#data=sp1_` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone `/sp editor` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. `/sp tree` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. `/sp verbose paste` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports `ttlSeconds=3600` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Paper** *(this listing)* | Paper / Folia `26.4.1` (Java 25+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity `4.4.1` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric** | Fabric `26.4.1` / Quilt (`fabric-permissions-api`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms NeoForge** | NeoForge `26.4.1` (`PermissionAPI`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
