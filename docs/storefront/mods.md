![StonyPerms Mods](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-mods.png)

[![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-ef4444?style=flat-square)](https://minecraft.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric_Loader-0.20.1+-38bdf8?style=flat-square)](https://fabricmc.net/)
[![Quilt Loader](https://img.shields.io/badge/Quilt_Loader-compatible-8b5cf6?style=flat-square)](https://quiltmc.org/)
[![NeoForge](https://img.shields.io/badge/NeoForge-26.4.1.5--beta-f59e0b?style=flat-square)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms** is a server-side permissions mod for **Minecraft 26.4.1** on **Fabric**, **Quilt**, and **NeoForge** (Java `25+`). Run it **standalone** with local JSON or SQL storage (SQLite, MariaDB/MySQL, PostgreSQL), or run it in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE). Vanilla clients connect without installing any mods.

> **Build note:** NeoForge `26.4.1` currently tracks a prerelease API line (`26.4.1.5-beta`). Pin your NeoForge server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), copy `lp-migration.json.gz` into StonyPerms' `exports/` folder, and run `/sp import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/sp` (`/stonyperms`) maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Fabric / Quilt 26.4.1+ and NeoForge 26.4.1+ / Java 25+**. Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Choosing the Right File & Requirements

| Loader | File in **Files / Versions** | Requirements |
| :--- | :--- | :--- |
| **Fabric / Quilt** | `stonyperms-java-fabric-<version>.jar` | Minecraft `26.4.1`, Java `25+`, Fabric Loader `0.20.1+` (or Quilt Loader with matching Fabric compatibility), **Fabric API** `0.170.1+26.4.1`. `fabric-permissions-api` `0.7.2` is **bundled via Jar-in-Jar** (no separate download). |
| **NeoForge** | `stonyperms-java-neoforge-<version>.jar` | Minecraft `26.4.1`, Java `25+`, **NeoForge** `26.4.1.5-beta`. Self-contained via `jarJar` — no extra library mods required. |

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **`standalone`** *(default)* | Single Fabric, Quilt, or NeoForge servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (`3.54.1.0`), **MariaDB/MySQL** (`4.0.0`), or **PostgreSQL** (`42.7.14`) via HikariCP `7.1.0` | `/stonyperms` and `/sp` |
| **`bridge`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live `GET /v1/events` SSE | `/stonyperms` and `/sp` *(Gate uses `/spg`, Velocity uses `/spv`)* |

---

## Key Features

- **Native Fabric / Quilt `fabric-permissions-api` Provider (v0 + v1):** Answers online, offline, and Permission API v1 identifier checks (including `/` path normalization and non-boolean typed `Codec` meta decoding) plus `Options` (`prefix`, `suffix`, metadata). One Fabric mod jar runs natively on both **Fabric** and **Quilt Loader** with standard **Fabric API** (no discontinued QSL/QFAPI required). For vanilla command nodes (`minecraft.command.<cmd>`), use the official [Vanilla Permissions on Modrinth](https://modrinth.com/mod/vanilla-permissions) or [Essential Permissions on CurseForge](https://www.curseforge.com/minecraft/mc-mods/essential-permissions) alongside StonyPerms (same requirement as LuckPerms on Fabric); upstream NeoForge does not wrap vanilla commands in `PermissionAPI`.
- **Native NeoForge `IPermissionHandler` (`stonyperms:handler`, Auto-Activated):** Registers via `PermissionGatherEvent.Handler`, automatically activates over `neoforge:default_handler` (preserving any explicit third-party handler in `config/neoforge-synced.toml`), answers online (`ServerPlayer`) and offline (`UUID`) `PermissionNode` checks (`BOOLEAN`, `STRING`, `INTEGER`, `COMPONENT`), and collects registered nodes automatically for `/sp editor` and `/sp tree`.
- **Full Evaluation Spec:** Exact nodes, wildcards (`*`, `mod.*`), explicit denials, shorthand expansion, RE2 regex (`r=...`), expiry, inheritance weights, tracks, and `server` / `world` / `dimension-type` / `gamemode` contexts.
- **Automatic Brigadier Command Tree Sync & Formatting:** Resends the Brigadier command tree to players automatically on join and live SSE updates, with built-in prefix/suffix chat, display name / tablist formatting, and synced nicknames (`meta.nickname` / `meta.nick`).
- **Interactive `/sp` & `/stonyperms` CLI:** 4-page / 9-topic clickable help (`/sp help <topic>`), runnable error hints, inline clickable pagination & `bulkupdate` confirm buttons, and full Brigadier tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Editor, Tree & Verbose Viewer:** Open [StonyPermsWeb](https://stonyperms.192015145.xyz/) from `/sp editor`, `/sp tree`, or `/sp verbose paste` with clickable chat links — Live Save over a Gate/Velocity hub, or **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes standalone (opt-out or self-hostable with automatic relay-free fallback).
- **Self-Contained Packaging & Mod API:** Bundles `core`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers cleanly via Jar-in-Jar / `jarJar`, and exposes `StonyPermsFabricMod.api()` + `StonyPermsEvents` (Fabric/Quilt) and `NeoForgeEvents` on `NeoForge.EVENT_BUS` (NeoForge).

---

## Installation & Quick Start

1. Download the matching jar (`stonyperms-java-fabric` for Fabric/Quilt or `stonyperms-java-neoforge` for NeoForge) from the **Files / Versions** tab above.
2. Drop it into your server's `mods/` folder (on Fabric/Quilt, also install **Fabric API**).
3. Start the server once to generate `config/stonyperms.toml` (legacy `config/stonyperms.json` auto-migrates with a backup).

### Standalone Example (`config/stonyperms.toml`)

```toml
mode = "standalone"

[standalone]
storage_type = "sqlite"
storage_dir = "stonyperms/data"
default_group = "default"
```

### Bridge Example (`config/stonyperms.toml`)

```toml
mode = "bridge"
server_name = "survival"

[bridge]
url = "http://127.0.0.1:8737"
token_file = "token" # chmod 600, or set STONYPERMS_TOKEN env var
sse_enabled = true
```

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional `bridge` mode connects solely to the server admin's own configured Gate or Velocity hub URL.
  - In standalone mode, running `/sp editor`, `/sp tree`, or `/sp verbose paste` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL `#fragment`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay `https://stonyperms-paste.192015145.xyz`. Set `[standalone] web_paste_url = ""` to opt out completely (relay-free `#data=sp1_` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone `/sp editor` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. `/sp tree` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. `/sp verbose paste` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports `ttlSeconds=3600` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Fabric & NeoForge** *(this listing)* | Fabric / Quilt `26.4.1` & NeoForge `26.4.1` (Java 25+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper `26.4.1` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity `4.4.2` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
