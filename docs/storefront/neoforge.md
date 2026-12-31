![StonyPerms NeoForge](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-neoforge.png)

[![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-ef4444?style=flat-square)](https://neoforged.net/)
[![NeoForge](https://img.shields.io/badge/NeoForge-26.4.1.5--beta-f59e0b?style=flat-square)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms NeoForge** is a server-side permissions mod for **Minecraft 26.4.1** on **NeoForge** (`26.4.1.5-beta`, Java `25+`). Run **standalone** with local JSON or SQL storage, or run in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE). Pair it with the same family's **Paper / Folia** and **Fabric / Quilt** adapters on your other backends.

> **Build note:** NeoForge `26.4.1` currently tracks a prerelease API line (`26.4.1.5-beta`). Pin your NeoForge server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), copy `lp-migration.json.gz` into StonyPerms' `exports/` folder, and run `/sp import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/sp` (`/stonyperms`) maintains broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **NeoForge 26.4.1+ / Java 25+**. Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Two Operating Modes

| Mode | Best For | Storage / Source of Truth | Commands |
| :--- | :--- | :--- | :--- |
| **`standalone`** *(default)* | Single NeoForge servers or SQL-backed setups without a proxy hub | Local **JSON**, **SQLite** (`3.54.1.0`), **MariaDB/MySQL** (`4.0.0`), or **PostgreSQL** (`42.7.14`) via HikariCP `7.1.0` | `/stonyperms` and `/sp` |
| **`bridge`** | Multi-server networks behind Gate or Velocity | Syncs snapshots from **StonyPerms Gate** or **StonyPerms Velocity** via Bearer HTTP + live `GET /v1/events` SSE | `/stonyperms` and `/sp` *(Gate uses `/spg`, Velocity uses `/spv`)* |

---

## Key Features

- **Native NeoForge `IPermissionHandler` (`stonyperms:handler`, Auto-Activated):** Registers via `PermissionGatherEvent.Handler`, automatically activates over `neoforge:default_handler` (while preserving any third-party handler explicitly set in `config/neoforge-synced.toml`), and answers online (`ServerPlayer`) and offline (`UUID`) `PermissionNode` checks (`BOOLEAN`, `STRING`, `INTEGER`, `COMPONENT`) with dynamic context forwarding and clean fallback to each node's default resolver on `UNDEFINED`.
- **Full Evaluation Spec:** Exact nodes, wildcards (`*`, `mod.*`), explicit denials, shorthand expansion, RE2 regex (`r=...`), expiry, inheritance weights, tracks, and `server` / `world` / `dimension-type` / `gamemode` contexts.
- **Automatic Brigadier Command Tree Sync:** Resends the Brigadier command tree to players when updated snapshots arrive after join or live SSE push.
- **Chat & Tablist Formatting:** Built-in prefix/suffix scoreboard team sorting and chat formatting with synced nickname support (`meta.nickname` / `meta.nick`).
- **Self-Contained `jarJar` Packaging:** Bundles `core`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers inside one server-only mod jar — vanilla clients connect without installing any mods. *(Note: upstream NeoForge does not wrap vanilla commands in `PermissionAPI`; only mods registering `PermissionNode`s are intercepted.)*
- **Interactive `/sp` & `/stonyperms` CLI:** 4-page / 9-topic clickable help (`/sp help <topic>`), runnable error hints, inline clickable pagination & `bulkupdate` confirm buttons, and full Brigadier tab-completion across both standalone and bridge modes.
- **StonyPermsWeb Integration & Mod Events:** Automatically collects all registered NeoForge `PermissionNode`s for `/sp editor` and `/sp tree`, opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable chat buttons (Live Save over a Gate/Velocity hub or **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes standalone; opt-out or self-hostable with automatic relay-free fallback), and posts `NeoForgeEvents` on `NeoForge.EVENT_BUS`.

---

## Installation & Quick Start

1. Download the latest `stonyperms-java-neoforge` jar from the **Files / Versions** tab above.
2. Drop the jar into your NeoForge server's `mods/` folder (requires **Minecraft 26.4.1**, **NeoForge 26.4.1.5-beta**, and **Java 25+**).
3. Start the server — StonyPerms generates `config/stonyperms.toml` (auto-migrating any legacy `config/stonyperms.json`) and automatically activates `stonyperms:handler` over `neoforge:default_handler` (only set `permissionHandler = "stonyperms:handler"` in `config/neoforge-synced.toml` if overriding another permission mod).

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
server_name = "modded"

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
| **StonyPerms NeoForge** *(this listing)* | NeoForge `26.4.1` (Java 25+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Velocity** | Velocity `4.4.2` Proxy Hub & Bridge | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper `26.4.1` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric** | Fabric `26.4.1` / Quilt (`fabric-permissions-api`) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
