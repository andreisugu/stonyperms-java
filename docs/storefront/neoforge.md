![StonyPerms NeoForge](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-neoforge.png)

[![Latest Release](https://img.shields.io/github/v/release/andreisugu/stonyperms-java?style=flat-square&label=Release)](https://github.com/andreisugu/stonyperms-java/releases/latest)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.4.1-ef4444?style=flat-square)](https://neoforged.net/)
[![NeoForge](https://img.shields.io/badge/NeoForge-26.4.1.5--beta-f59e0b?style=flat-square)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![StonyPermsWeb](https://img.shields.io/badge/StonyPermsWeb-Live_Demo-94df03?style=flat-square&logoColor=181a1f)](https://stonyperms.192015145.xyz/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)
[![Discord](https://img.shields.io/badge/Discord-Join_Support-5865F2?style=flat-square&logo=discord&logoColor=white)](https://discord.gg/hMpK3QpXKn)

**StonyPerms NeoForge** is a server-side permissions mod for **Minecraft 26.4.1** on **NeoForge** (`26.4.1.5-beta`, Java `25+`). Run **standalone** with local JSON or SQL storage, or run in **bridge mode** synced live with **StonyPerms Gate** or **StonyPerms Velocity** over HTTP + Server-Sent Events (SSE). Pair it with the same family's **Paper / Folia** and **Fabric / Quilt** adapters on your other backends.

> **Build note:** NeoForge `26.4.1` currently tracks a prerelease API line (`26.4.1.5-beta`). Pin your NeoForge server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), copy `lp-migration.json.gz` into StonyPerms' `exports/` folder, and run `/spv import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/spv` (`/stonypermsvelocity`) maintains full LuckPerms CLI command parity while leaving `/sp` and `/stonyperms` free for backend game servers.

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
- **Self-Contained `jarJar` Packaging:** Bundles `core`, RE2J, HikariCP, and SQLite/MariaDB/PostgreSQL drivers inside one server-only mod jar — vanilla clients connect without installing any mods.
- **StonyPermsWeb Integration & Mod Events:** Automatically collects all registered NeoForge `PermissionNode`s for `/stonyperms editor` and `/stonyperms tree`, opens [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable chat buttons (Live Save over a Gate/Velocity hub or **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes standalone; opt-out or self-hostable with automatic offline fallback), and posts `NeoForgeEvents` on `NeoForge.EVENT_BUS`.

---

## Installation & Quick Start

1. Download `stonyperms-java-neoforge-<version>.jar` from [GitHub Releases](https://github.com/andreisugu/stonyperms-java/releases/latest) (or the [rolling nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly)).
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

## StonyPerms Family

| Variant | Platform | Downloads |
| :--- | :--- | :--- |
| **StonyPerms NeoForge** *(this listing)* | NeoForge `26.4.1` (Java 25+) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) |
| **StonyPerms Velocity** | Velocity `4.4.1` Proxy Hub & Bridge | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms Paper** | Paper `26.4.1` / Folia (Vault + PlaceholderAPI) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms Fabric** | Fabric `26.4.1` / Quilt (`fabric-permissions-api`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [Latest](https://github.com/andreisugu/stonyperms-gate/releases/latest) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [Latest](https://github.com/andreisugu/stonyperms-pumpkin/releases/latest) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
