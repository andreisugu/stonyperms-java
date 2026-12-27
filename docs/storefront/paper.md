![StonyPerms Paper](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-paper.png)

[![Latest Release](https://img.shields.io/github/v/release/andreisugu/stonyperms-java?style=flat-square&label=Release)](https://github.com/andreisugu/stonyperms-java/releases/latest)
[![Paper](https://img.shields.io/badge/Paper-26.4.1-ef4444?style=flat-square)](https://papermc.io/software/paper)
[![Folia](https://img.shields.io/badge/Folia-26.4.1-dc2626?style=flat-square)](https://papermc.io/software/folia)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![StonyPermsWeb](https://img.shields.io/badge/StonyPermsWeb-Live_Demo-94df03?style=flat-square&logoColor=181a1f)](https://stonyperms.192015145.xyz/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)
[![Discord](https://img.shields.io/badge/Discord-Join_Support-5865F2?style=flat-square&logo=discord&logoColor=white)](https://discord.gg/hMpK3QpXKn)

**StonyPerms Paper** is a dual-mode permissions plugin for **Paper 26.4.1** and **Folia 26.4.1** (Java `25+`). Run it **standalone** with local JSON or SQL storage (SQLite, MariaDB/MySQL, PostgreSQL), or run it in **bridge mode** synced in real time with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE).

**Platforms:** Paper `26.4.1` · Folia `26.4.1` — ships with `folia-supported: true` and native **EntityScheduler** / **GlobalRegionScheduler** / **AsyncScheduler** region-safe execution.

> **Build note:** Paper and Folia `26.4.1` currently track a prerelease API line (`26.4.1.build.90-beta`). Pin your Paper or Folia server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), drop `lp-migration.json.gz` into `plugins/StonyPerms/exports/`, and run `/sp import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/sp` maintains full LuckPerms CLI command parity.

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
- **StonyPermsWeb Editor Integration (Live Save & Zero-Knowledge E2E Paste):** Running `/stonyperms editor`, `/stonyperms tree`, or `/stonyperms verbose paste` (or `/sp ...` standalone) collects registered Bukkit plugin permissions and live world names automatically and opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable Adventure buttons — using Live Save through a Gate/Velocity hub, or **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes (opt-out or self-hostable, automatic offline `#data=sp1_` fallback) in standalone mode.
- **Resilient Failure Handling:** Configurable `fail-closed`, `use-stale-on-error`, `stale-grace-seconds`, and `apply-to-ops` policies so transient network glitches never lock out online players.
- **Developer API:** Exposes `StonyPermsAPI` via Bukkit `ServicesManager` and fires `StonyPermsUserUpdateEvent`.

---

## Installation & Quick Start

1. Download `stonyperms-java-paper-<version>.jar` from [GitHub Releases](https://github.com/andreisugu/stonyperms-java/releases/latest) (or the [rolling nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly)).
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

## Platform Compatibility & Storefront Tags

- **Paper & Folia:** Runs natively on **Paper 26.4.1** and **Folia 26.4.1** from one jar with `folia-supported: true`. On Folia's regionized multithreading model, `EntityScheduler` runs per-entity/player work (permission materialization, refresh, chat/tablist updates), `GlobalRegionScheduler` runs global/world ticks, and `AsyncScheduler` runs async bridge/HTTP/SQL I/O — keeping StonyPerms region-thread safe without a separate Folia artifact.
- **Recommended Modrinth / Hangar platform tags:** `Paper`, `Folia`, `Bukkit`, `Purpur`, `Vault`, `PlaceholderAPI`, `Permissions`.
- **Upstream note:** Folia ships in lockstep with Paper's `26.4.1` prerelease line — pin a Paper or Folia build close to 26.4.1.build.90-beta; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

---

## StonyPerms Family

| Variant | Platform | Downloads |
| :--- | :--- | :--- |
| **StonyPerms Paper** *(this listing)* | Paper / Folia `26.4.1` (Java 25+) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) |
| **StonyPerms Velocity** | Velocity `4.4.1` Proxy Hub & Bridge | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms Fabric** | Fabric `26.4.1` / Quilt (`fabric-permissions-api`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms NeoForge** | NeoForge `26.4.1` (`PermissionAPI`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [Latest](https://github.com/andreisugu/stonyperms-gate/releases/latest) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [Latest](https://github.com/andreisugu/stonyperms-pumpkin/releases/latest) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
