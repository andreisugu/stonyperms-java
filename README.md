<div align="center">

<h1>
  <img src="docs/assets/golem-gem.svg" alt="StonyPerms golem gem" width="160" height="160" /><br />
  StonyPerms Java
</h1>

**Dual-mode permissions manager, Velocity hub & Paper / Folia, Fabric / Quilt, and NeoForge adapters for Minecraft 26.4.1 — run synced with Gate or Velocity via HTTP + live SSE (`bridge`), or self-contained with JSON, SQLite, MariaDB/MySQL, and PostgreSQL (`standalone`).**

<p>
  <a href="https://github.com/andreisugu/stonyperms-java/actions/workflows/ci.yml"><img src="https://github.com/andreisugu/stonyperms-java/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://github.com/andreisugu/stonyperms-java/releases"><img src="https://img.shields.io/github/v/release/andreisugu/stonyperms-java?style=flat-square&label=Release" alt="Latest Release" /></a>
  <img src="https://img.shields.io/badge/Java-25-ED8B00?style=flat-square&logo=openjdk&logoColor=white" alt="Java 25" />
  <a href="https://stonyperms.192015145.xyz/"><img src="https://img.shields.io/badge/StonyPermsWeb-Live_Demo-94df03?style=flat-square&logoColor=181a1f" alt="StonyPermsWeb" /></a>
  <img src="https://img.shields.io/badge/Platform-Paper_%7C_Folia_%7C_Fabric_%7C_Quilt_%7C_NeoForge_26.4.1_%7C_Velocity_4.4-7c3aed?style=flat-square" alt="Paper, Folia, Fabric, Quilt, NeoForge 26.4.1 & Velocity 4.4" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg?style=flat-square" alt="Apache 2.0" /></a>
  <a href="https://discord.gg/hMpK3QpXKn"><img src="https://img.shields.io/badge/Discord-Join_the_Suite-5865F2?style=flat-square&logo=discord&logoColor=white" alt="Discord" /></a>
</p>

<p>
  <a href="#-quick-start">Quick Start</a> •
  <a href="#-stonyperms-family">Family</a> •
  <a href="#-two-operating-modes">Modes</a> •
  <a href="#-highlights">Highlights</a> •
  <a href="#-storage-backends-standalone-mode">Storage Backends</a> •
  <a href="#-bridge-mode-setup">Bridge Setup</a> •
  <a href="#-chat-tablist--placeholderapi">Chat & Placeholders</a> •
  <a href="#-commands--permissions">Commands</a> •
  <a href="#-failure-behavior--limitations">Limitations</a> •
  <a href="#-build-from-source">Build</a> •
  <a href="#-documentation">Docs</a> •
  <a href="#-minekube-gate-extensions-suite">Gate Suite</a>
</p>

<a href="https://stonyperms.192015145.xyz/editor?demo=1">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor-light.png" />
    <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png" />
    <img src="https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png" alt="StonyPermsWeb Permissions Editor — click to try the interactive demo" width="880" />
  </picture>
</a>
<br />
<sub><em>Built-in <strong>StonyPermsWeb</strong> Editor (embedded in Velocity &amp; Gate; encrypted <code>SP1E</code> relay <code>p1_</code> links with portable <code>sp1_</code> fallback on standalone servers) — <a href="https://stonyperms.192015145.xyz/editor?demo=1">launch interactive demo</a></em></sub>

</div>

---

## 🚀 Quick Start

Download the jar for your server from [GitHub Releases](https://github.com/andreisugu/stonyperms-java/releases/latest) (requires **Java 25**), then follow the checklist for your platform.

> **Single server vs. Proxy network:**
> - **Single server (no proxy):** everything defaults to **`standalone`** mode — drop it in, start your server, and it works right away using local JSON storage (or switch to SQLite/MySQL/PostgreSQL).
> - **Behind Gate or Velocity:** switch `mode` to **`bridge`**, set `bridge.url` + `server-name` (`server_name`), and add your hub's read token so your proxy syncs permissions live to every backend.

### Velocity `4.4.x` (Proxy Hub)
1. Drop `stonyperms-java-velocity-<version>.jar` into `plugins/` and start Velocity.
2. Works right out of the box (`plugins/stonyperms/config.toml`). Run `/spv info` to verify, or `/spv editor` to open the browser editor *(Velocity registers `/spv` and `/stonypermsvelocity` so `/sp` and `/stonyperms` always pass through to backend game servers)*.
- **Extra step if connecting backend servers:** Create a token (`openssl rand -hex 32 > plugins/stonyperms/api.token && chmod 600 plugins/stonyperms/api.token`), set `[http_api] enabled = true` in `plugins/stonyperms/config.toml`, and restart.

### Paper & Folia `26.4.1`
1. Drop `stonyperms-java-paper-<version>.jar` into `plugins/` and start your server.
   *(The same jar works on both Paper and Folia — Folia support activates automatically, no extra steps needed.)*
2. Works right out of the box in `standalone` mode (`plugins/StonyPerms/config.yml`). Run `/sp info` or `/sp editor` to start managing permissions.
- **Connecting to Gate or Velocity?** In `plugins/StonyPerms/config.yml`, set `mode: "bridge"`, `bridge.url`, and `server-name`, put your hub's read token in `plugins/StonyPerms/token` (or env var `STONYPERMS_TOKEN`), restart, and verify with `/stonyperms status`.
- **Optional extras:** Drop in **Vault** or **PlaceholderAPI** if other plugins need them — StonyPerms hooks into both automatically.

### Fabric & Quilt `26.4.1`
1. **Extra dependency:** Put **Fabric API** into `mods/` alongside `stonyperms-java-fabric-<version>.jar` (`fabric-permissions-api` is already bundled inside the jar!).
   - **Using Quilt Loader?** Use the exact same Fabric jar + standard **Fabric API**. Do **not** install discontinued QFAPI/QSL.
2. Start your server — works right out of the box in `standalone` mode (`config/stonyperms.toml`, auto-migrating any legacy `config/stonyperms.json`). Run `/stonyperms status` (reports `loader=Fabric` or `loader=Quilt`) or `/sp info`.
- **Connecting to Gate or Velocity?** In `config/stonyperms.toml`, set `mode = "bridge"`, `server_name`, and `[bridge].url`, put your hub's read token in `config/token` (or env var `STONYPERMS_TOKEN`), and restart.

### NeoForge `26.4.1`
1. Drop `stonyperms-java-neoforge-<version>.jar` into `mods/` and start your server.
   *(StonyPerms automatically activates `stonyperms:handler` when NeoForge is still using its built-in default handler. If you previously installed another permission mod, set `permissionHandler = "stonyperms:handler"` in `config/neoforge-synced.toml`.)*
2. Works right out of the box in `standalone` mode (`config/stonyperms.toml`, auto-migrating any legacy `config/stonyperms.json`). Run `/stonyperms status` or `/sp info`.
- **Connecting to Gate or Velocity?** In `config/stonyperms.toml`, set `mode = "bridge"`, `server_name`, and `[bridge].url`, put your hub's read token in `config/token` (or env var `STONYPERMS_TOKEN`), and restart.

> Looking for **Minekube Gate** or **PumpkinMC**? See [`stonyperms-gate` Quick Start](https://github.com/andreisugu/stonyperms-gate#-quick-start) or [`stonyperms-pumpkin` Quick Start](https://github.com/andreisugu/stonyperms-pumpkin#-quick-start).

---

## 🔄 Migrating from LuckPerms

Moving a single Paper/Fabric/NeoForge server or a full Velocity network from LuckPerms takes two commands — groups, weights, prefixes/suffixes, parent inheritance, regex `r=` nodes, contexts, temporary expiries, tracks, and users import natively:

```text
# 1. On your existing LuckPerms server:
/lp export lp-migration

# 2. Copy lp-migration.json.gz into StonyPerms' exports/ folder and run:
/sp import luckperms lp-migration.json.gz --replace
```

Your staff's command muscle memory carries over directly: `/sp` and `/stonyperms` on game servers (and `/spv` / `/stonypermsvelocity` on Velocity, `/spg` / `/stonypermsgate` on Gate) provide broad LuckPerms-style CLI and alias compatibility for migration and common administration (`creategroup`, `listgroups`, `createtrack`, `user`/`group`/`track`/`log`, `settemp`, `addtemp`, `promote`/`demote`, `clone`, `clear`, `bulkupdate`, `verbose`, `tree`).

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Minecraft 26.4.1+ / Java 25+** on Paper/Folia, Fabric/Quilt, and NeoForge, with **Velocity 4.4+** as a proxy hub (its Minecraft range follows Velocity). Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right choice for that line.

---

## 💎 StonyPerms Family

StonyPerms is one unified permissions suite across proxies and Minecraft server platforms — sharing a single [specification](https://github.com/andreisugu/stonyperms-gate/tree/main/spec), interoperable `JSON` / `SQLite` / `MariaDB` / `PostgreSQL` storage, live HTTP + SSE sync, and the [**StonyPermsWeb**](https://stonyperms.192015145.xyz/) editor & wiki.

| Variant | Platforms | Role | Repository | Downloads & Listing |
| :--- | :--- | :--- | :--- | :--- |
| **StonyPerms Gate** | Minekube Gate (`Go 1.26`) | Proxy Hub, Reference Engine, Canonical `spec/` & `web/` | [`andreisugu/stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate) | [Releases](https://github.com/andreisugu/stonyperms-gate/releases/latest) · [StoreFront](https://github.com/andreisugu/stonyperms-gate/blob/main/docs/storefront/gate.md) |
| **StonyPerms Velocity** *(this repo)* | Velocity `4.4.x` (`Java 25`) | Proxy Hub (HTTP/SSE + Web UI) or Bridge | **[`andreisugu/stonyperms-java`](https://github.com/andreisugu/stonyperms-java)** (`:velocity`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) · [StoreFront](docs/storefront/velocity.md) |
| **StonyPerms Paper** *(this repo)* | Paper & **Folia** `26.4.1` (`Java 25`) | Bridge or Standalone (`Vault` + `PlaceholderAPI`) | **[`andreisugu/stonyperms-java`](https://github.com/andreisugu/stonyperms-java)** (`:paper`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) · [StoreFront](docs/storefront/paper.md) |
| **StonyPerms Fabric** *(this repo)* | Fabric & **Quilt** `26.4.1` (`Java 25`) | Bridge or Standalone (`fabric-permissions-api`) | **[`andreisugu/stonyperms-java`](https://github.com/andreisugu/stonyperms-java)** (`:fabric`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) · [StoreFront](docs/storefront/fabric.md) |
| **StonyPerms NeoForge** *(this repo)* | NeoForge `26.4.1` (`Java 25`) | Bridge or Standalone (`stonyperms:handler`) | **[`andreisugu/stonyperms-java`](https://github.com/andreisugu/stonyperms-java)** (`:neoforge`) | [Latest](https://github.com/andreisugu/stonyperms-java/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-java/releases/tag/nightly) · [StoreFront](docs/storefront/neoforge.md) |
| **StonyPerms Pumpkin** | PumpkinMC `0.3.1` (`26.4.1` Java / `1.26.70` Bedrock, Rust WASM) | Bridge or Standalone (`JSON` / `SQLite`) | [`andreisugu/stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin) | [Latest](https://github.com/andreisugu/stonyperms-pumpkin/releases/latest) · [Nightly](https://github.com/andreisugu/stonyperms-pumpkin/releases/tag/nightly) · [StoreFront](https://github.com/andreisugu/stonyperms-pumpkin/blob/main/docs/storefront/pumpkin.md) |
| **StonyPermsWeb** | Browser (Embedded + GitHub Pages) | Live Permissions Editor, Verbose & Tree Viewer, Wiki | [`stonyperms-gate/web`](https://github.com/andreisugu/stonyperms-gate/tree/main/web) | [Open Live App](https://stonyperms.192015145.xyz/) |

---

## 🔀 Two Operating Modes

Choose per backend whether `stonyperms-java` mirrors [`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate) over HTTP + SSE or runs standalone directly inside Paper / Folia / Fabric / Quilt / NeoForge:

| Aspect | `mode: "standalone"` *(default)* | `mode: "bridge"` |
| :--- | :--- | :--- |
| **Source of truth** | Local backend (`json`, `sqlite`, `mariadb`/`mysql`, or `postgresql`) | Gate or Velocity proxy hub (`stonyperms-gate` / `:velocity`) |
| **Network dependency** | Zero Gate / HTTP requirement | Scoped Bearer HTTP + live `GET /v1/events` SSE |
| **Evaluation parity** | Identical Java `LocalPermissionEngine` verified against `spec/` (`SHA256SUMS` in CI) | Proxy evaluates; bridge caches & materializes snapshots |
| **Commands exposed** | `/stonyperms` and `/sp` (game servers); `/spv` and `/stonypermsvelocity` (Velocity) | `/stonyperms` and `/sp` *(Gate uses `/spg`, Velocity uses `/spv` — zero proxy collision)* |
| **Write control** | Enabled by default unless `write.enabled: false` | Opt-in (`write.enabled: true` + distinct write token) |

---

## ✨ Highlights

- **Velocity (`velocity`):** Full Gate-equivalent proxy hub for Velocity `4.4.x`. Installs an on-demand `PermissionProvider` (`PermissionsSetupEvent`) with full wildcard support and live `server=<backend>` contexts, registers `/spv` and `/stonypermsvelocity` (leaving `/sp` and `/stonyperms` free for backend game servers), runs standalone with JSON/SQLite/MySQL/MariaDB/PostgreSQL, and optionally hosts the full Gate-compatible HTTP/SSE API (`/v1/*`, `/v1/events`) + embedded [StonyPermsWeb](https://stonyperms.192015145.xyz/) UI with live-save so Paper/Folia, Fabric/Quilt, and Pumpkin backends can bridge directly to Velocity without Gate (or bridge Velocity to an upstream Gate/Velocity hub).
- **Paper / Folia (`paper`):** Materializes resolved nodes into per-player Bukkit `PermissionAttachment`s, registers optional `Vault` (`Permission` / `Chat`) and `PlaceholderAPI` (`%stonyperms_*%`) providers via `softdepend: [Vault, PlaceholderAPI]` (zero shading), formats chat/tablist display names with network nickname support, exposes `StonyPermsAPI` on Bukkit `ServicesManager`, and fires `StonyPermsUserUpdateEvent`. Ships with `folia-supported: true`: on Folia, region-sensitive work runs through `EntityScheduler`, `GlobalRegionScheduler`, and `AsyncScheduler` instead of the legacy global tick loop. Shadowed Paper releases exclude `org/slf4j/**` and merge `META-INF/services/java.sql.Driver` for all SQL backends.
- **Fabric / Quilt (`fabric`):** Registers a [`fabric-permissions-api`](https://github.com/lucko/fabric-permissions-api) provider answering online, offline, and Permission API v1 identifier checks from cached/standalone snapshots, resends the Brigadier command tree when snapshots arrive after join, applies chat & display formatting, bundles runtime libraries cleanly via Jar-in-Jar, and exposes `StonyPermsFabricMod.api()` + `StonyPermsEvents.USER_UPDATED` / `CHANGE_RECEIVED`. The same standard Fabric mod jar runs natively on **Quilt Loader** with standard **Fabric API** + `fabric-permissions-api` — no separate Quilt artifact or discontinued QFAPI required.
- **NeoForge (`neoforge`):** Registers a native NeoForge `IPermissionHandler` (`stonyperms:handler`) via `PermissionGatherEvent.Handler` supporting `BOOLEAN`, `STRING`, `INTEGER`, and `COMPONENT` `PermissionNode`s + dynamic contexts, resends Brigadier command trees on snapshot arrival, formats chat/tablist prefixes, bundles runtime libraries cleanly via `jarJar`, and exposes `StonyPermsNeoForgeMod.api()` + `NeoForgeEvents` on `NeoForge.EVENT_BUS`.
- **Core (`core`):**
  - Authoritative standalone engine (`LocalPermissionEngine`, `LocalPermissionManager`) with RE2J `1.8` (`r=...` regex), shorthand expansion (`{a,b}`, `(a|b)`, `{1-N}`), context-specificity tie-breaking, temporary modifiers (`accumulate`, `replace`, `deny`), `primary-group-calculation`, prefix/suffix stacking, bulk updates, search, zero-knowledge E2E-encrypted `SP1E` paste relay support (`PasteE2E`, `PasteRelayClient`, `p1_` apply codes), and `sp1_`/`sp2_` portable `PortableWebCodec` URL fallback for [StonyPermsWeb](https://stonyperms.192015145.xyz/).
  - Dual persistence (`JsonLocalStorage` + `HikariCP 7.1.0` pooled `SqlLocalStorage`) conforming strictly to the canonical Go↔Java conformance spec (`core/src/test/resources/spec/`).
  - JDK-only HTTP client (`StonyPermsClient`), SSE subscriber (`StonyPermsEventStream`), revision/ETag-aware `SnapshotCache`, and `StonyPermsAPI`.

### Platform Compatibility: Paper / Folia & Fabric / Quilt

| Platform | Artifact | Notes |
| :--- | :--- | :--- |
| **Paper** | `stonyperms-java-paper-*.jar` | Standard Bukkit scheduler; Vault + PlaceholderAPI; `api-version: '26.1'` (runs on Paper `26.4.1` and Folia `26.3+`). |
| **Folia** | same `stonyperms-java-paper-*.jar` | Regionized multithreading with `folia-supported: true` — uses **`EntityScheduler`** (per-player attachment/chat/tablist refreshes), **`GlobalRegionScheduler`** (global/world ticks), and **`AsyncScheduler`** (bridge HTTP/SSE/SQL I/O). No separate Folia artifact. Folia `26.4.1` tracks the Paper prerelease line; pin close to Paper `26.4.1.build.90-beta`. |
| **Fabric** | `stonyperms-java-fabric-*.jar` | Fabric Loader matching `fabric.mod.json`, Fabric API `0.170.x+26.4.1`, `fabric-permissions-api` `0.7.2+`. |
| **Quilt** | same `stonyperms-java-fabric-*.jar` | Loads natively on **Quilt Loader** via `fabric.mod.json` with standard **Fabric API** and `fabric-permissions-api` `0.7.2+` (QSL/QFAPI were discontinued; reports `loader=Quilt` in `/stonyperms status`). Ensure your Quilt Loader release satisfies Fabric API's minimum `fabricloader` version. |

---

## 🗄️ Storage Backends (Standalone Mode)

Standalone mode supports flat-file **`json`** (default) plus **HikariCP-pooled** relational SQL databases using the exact same schema v1 (`spec/SPEC.md` §9) as [`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate):

| Storage Type | Driver Bundled | Key Behavior |
| :--- | :--- | :--- |
| **`json`** *(default)* | Atomic JSON (`Gson`) | Reads/writes `groups.json`, `tracks.json`, `logs.json`, and `users/<uuid>.json` directly compatible with `stonyperms-gate`. |
| **`sqlite`** / `sqlite3` | `org.xerial:sqlite-jdbc:3.54.1.0` | Embedded single-file database (`<storage-dir>/stonyperms.db` by default or `database.file`), WAL journal mode, foreign keys enforced. |
| **`mariadb`** / **`mysql`** | `org.mariadb.jdbc:mariadb-java-client:4.0.0` | Connects via MariaDB/MySQL wire protocol; uses InnoDB + `utf8mb4_bin` collation on `meta_key` columns to preserve exact key casing. |
| **`postgresql`** / `postgres` | `org.postgresql:postgresql:42.7.14` | Full PostgreSQL support with `BIGSERIAL` log IDs, `ON CONFLICT` upserts, and standard `sslMode` mapping (`disable`, `allow`, `prefer`, `require`, `verify-ca`, `verify-full`). |

### Credential Resolution Order
In `standalone` SQL mode, passwords resolve in priority order:
1. `STONYPERMS_DB_PASSWORD` environment variable
2. Inline `database.password`
3. `standalone.database.password-file` (Paper / Folia) / `standalone.database.password_file` (Velocity / Fabric / Quilt / NeoForge), trimmed of trailing CR/LF

**Paper / Folia (`plugins/StonyPerms/config.yml`):**
```yaml
mode: "standalone"
standalone:
  storage-type: "sqlite" # json | sqlite | mysql | mariadb | postgresql
  storage-dir: "data"
  database:
    file: ""             # Optional SQLite file override
    host: "127.0.0.1"
    port: 0              # 0 uses engine default (3306 for mysql/mariadb, 5432 for postgresql)
    database: "stonyperms"
    username: "stonyperms"
    password: ""
    password-file: ""    # Prefer env var or password-file over inline password
    table-prefix: "stonyperms_"
    ssl-mode: "prefer"
  default-group: "default"
  primary-group-calculation: "stored"
```

**Fabric / Quilt & NeoForge (`config/stonyperms.toml`):**
```toml
mode = "standalone"

[standalone]
storage_type = "sqlite"
storage_dir = "stonyperms/data"
primary_group_calculation = "stored"

[standalone.database]
host = "127.0.0.1"
port = 0
database = "stonyperms"
username = "stonyperms"
password_file = ""
table_prefix = "stonyperms_"
ssl_mode = "prefer"
```

---

## 🌉 Bridge Mode Setup

```text
Gate + stonyperms-gate (single source of truth)
        │  Bearer HTTP/JSON + GET /v1/events SSE (read tier)
        │  Opt-in write tier (bridge.write_enabled = false by default)
        ├──────────────► Paper / Folia plugin ──► PermissionAttachment / Vault / PAPI / ServicesManager
        └──────────────► Fabric / Quilt mod    ──► fabric-permissions-api / StonyPermsFabricMod.api()
```

### Releases & Downloads
Download release jars (`stonyperms-java-velocity-<version>.jar`, `stonyperms-java-paper-<version>.jar`, `stonyperms-java-fabric-<version>.jar`, `stonyperms-java-neoforge-<version>.jar`) and `SHA256SUMS` from [GitHub Releases](https://github.com/andreisugu/stonyperms-java/releases):
- **Velocity:** Drop `stonyperms-java-velocity-<version>.jar` into `plugins/` on Velocity `4.4.x`.
- **Paper / Folia:** Drop `stonyperms-java-paper-<version>.jar` into `plugins/` on Paper or Folia (`folia-supported: true`, region-safe `EntityScheduler` / `GlobalRegionScheduler` / `AsyncScheduler`).
- **Fabric / Quilt:** Drop `stonyperms-java-fabric-<version>.jar` into `mods/` alongside Fabric Loader (or Quilt Loader) + Fabric API (`fabric-permissions-api` is bundled via Jar-in-Jar).
- **NeoForge:** Drop `stonyperms-java-neoforge-<version>.jar` into `mods/` on NeoForge `26.4.1` (auto-activates `stonyperms:handler` over NeoForge's default handler).

### Connecting to Gate (`mode: "bridge"`)
1. On the Gate host, enable the read API (and optionally the write tier with a **distinct** token file):

   ```toml
   # config/stonyperms.toml
   [http_api]
   enabled = true
   listen = "127.0.0.1:8737"
   token_file = "config/stonyperms-api.token"
   sse_enabled = true
   # Optional:
   # write_enabled = true
   # write_token_file = "config/stonyperms-api-write.token"
   ```

   ```bash
   umask 077
   openssl rand -hex 32 > config/stonyperms-api.token
   chmod 600 config/stonyperms-api.token
   ```

2. Verify the proxy API:

   ```bash
   curl -s -H "Authorization: Bearer $(cat config/stonyperms-api.token)" \
     http://127.0.0.1:8737/v1/health
   ```

3. Supply the `0600` read token on each backend via `STONYPERMS_TOKEN`, `bridge.token_file` (`bridge.token-file` on Paper), or inline `bridge.token`. Set `server_name` (`server-name` on Paper) to match the Gate/Velocity backend name used in StonyPerms contexts.

- **Near-real-time propagation:** With `bridge.sse_enabled = true` (`bridge.sse-enabled: true` on Paper; default), backends subscribe to `GET /v1/events` (`text/event-stream`) with exponential backoff (`1000ms`–`30000ms`), while `ETag` / `If-None-Match` polling (`refresh_seconds = 30`) provides self-healing fallback.
- **Opt-in write capability:** Disabled (`bridge.write_enabled = false` / `bridge.write-enabled: false`) by default in `bridge` mode. Supplying a separate write token (`STONYPERMS_WRITE_TOKEN`, `bridge.write_token_file` / `bridge.write-token-file`, or `bridge.write_token`) unlocks `/stonyperms` mutations, `/stonyperms log`, `/stonyperms reload remote`, `StonyPermsAPI` writes, and Vault write calls.

### Modules

| Module | Artifact | Purpose |
| :--- | :--- | :--- |
| `core` | library / nested Fabric-Quilt jar | Engine, JSON + SQL storage, HTTP client, SSE subscriber, cache, `StonyPermsAPI`, CLI engine |
| `paper` | `stonyperms-java-paper-*.jar` | Paper / Folia plugin (`folia-supported: true`), region-safe schedulers, attachment materializer, Vault, PlaceholderAPI, chat/tablist, `/stonyperms` & `/sp` |
| `fabric` | `stonyperms-java-fabric-*.jar` | Fabric / Quilt mod (`fabric-permissions-api`; loads natively on Quilt Loader with Fabric API), chat/display formatting, Fabric events, `/stonyperms` & `/sp` |
| `neoforge` | `stonyperms-java-neoforge-*.jar` | NeoForge mod (`IPermissionHandler` `stonyperms:handler`), chat/display formatting, `NeoForgeEvents`, `/stonyperms` & `/sp` |
| `velocity` | `stonyperms-java-velocity-*.jar` | Velocity 4.4 proxy hub & bridge, Gate-compatible HTTP/SSE server, embedded StonyPermsWeb UI, `/spv` & `/stonypermsvelocity` |

---

## 💬 Chat, Tablist & PlaceholderAPI

- **Chat & Display Formatting:** Enabled by default (`chat.enabled: true`, `format: "{prefix}{name}{suffix}&r&7: &f{message}"` on Paper / Folia and Fabric / Quilt; `tablist.enabled: true` on Paper / Folia; `display.enabled: true` on Fabric / Quilt) and respects synced network nicknames (`meta.nickname` / `meta.nick`).
- **PlaceholderAPI (Paper / Folia):**

| Placeholder | Returns |
| :--- | :--- |
| `%stonyperms_primary_group%` / `%stonyperms_primary_group_name%` | Resolved primary group key |
| `%stonyperms_primary_group_display%` | Primary group display name |
| `%stonyperms_prefix%` / `%stonyperms_suffix%` | Effective prefix / suffix |
| `%stonyperms_groups%` / `%stonyperms_inherited_groups%` | Comma-separated inherited group keys |
| `%stonyperms_highest_group_by_weight%` / `%stonyperms_lowest_group_by_weight%` | Highest / lowest weighted group key |
| `%stonyperms_weight%` | Effective weight of highest weighted group |
| `%stonyperms_meta_<key>%` | Metadata string for `<key>` |
| `%stonyperms_in_group_<group>%` / `%stonyperms_inherits_group_<group>%` | `true` / `false` membership check |
| `%stonyperms_has_permission_<node>%` / `%stonyperms_check_permission_<node>%` | Boolean check / tri-state (`true`/`false`/`undefined`) |
| `%stonyperms_expiry_time_<perm>%` | Remaining duration for temporary permission `<perm>` |
| `%stonyperms_context_<key>%` | Active context value for `<key>` on the backend |

---

## ⌨️ Commands & Permissions

- **`stonyperms.admin`** *(default `op`)* — `status`, `info`, `refresh [player]`, `check <player> <permission>`, `search <query> [page]`, `reload`, `user <player> <info|permission info|parent info>`, `group list|<name> <info|members|permission info|parent info>`, `track list|<name> info`.
- **`stonyperms.write`** *(default `op`; requires write enabled)* — Full `user`, `group`, `track`, `bulkupdate`, `sync`/`networksync`, `editor [filter]`, `applyedits <code|file <name>>` (accepts `sp_`, `sp1_`, `sp2_`, and `p1_` apply codes), `tree [root]`, `verbose paste`, `log [limit] [targetType=] [target=] [actor=]`, and `reload remote`. In standalone mode, `.spedit` files are read from `imports/<name>.spedit` under the standalone storage directory.
- **`stonyperms.admin` / `stonyperms.*`** *(standalone mode)* — Grants access to `/stonyperms` and `/sp` without requiring proxy-style bridge nodes.

> Running `/sp editor` (or `/stonyperms editor`) on Paper / Folia collects registered plugin permission nodes from `Bukkit.getPluginManager().getPermissions()` and live world names automatically, opening [StonyPermsWeb](https://stonyperms.192015145.xyz/) with clickable Adventure URLs in chat (scheduled on the player's region thread on Folia).

---

## 🛡️ Failure Behavior & Limitations

- In `bridge` mode when Gate is unreachable with no cached snapshot: `fail-closed: true` denies StonyPerms-managed permissions; `false` falls back to platform defaults.
- When Gate is unreachable with a valid cached snapshot: served up to `stale-grace-seconds`, then revoked (or platform defaults if `fail-closed` is off).
- An explicit `undefined` evaluation means StonyPerms has no opinion, so vanilla/platform defaults apply.
- Operators are managed by StonyPerms by default (`apply-to-ops: true`); set `false` to leave ops vanilla.

See [`docs/limitations.md`](docs/limitations.md) for platform boundaries.

---

## 🛠️ Build from Source

Requires JDK 25+ and network access to Maven Central, PaperMC, and Fabric.

Paper publishes no stable 26.4.1 yet, so the Paper artifact compiles against a beta build of
the 26.4.1 API on purpose (see [`docs/limitations.md`](docs/limitations.md#paper-the-2641-artifact-tracks-a-beta-api-line)).
The same jar runs on Paper and Folia (`folia-supported: true`); Folia's `26.4.1` line shares that
prerelease status, and the Fabric jar runs on Fabric and natively on Quilt Loader with standard Fabric API.

```bash
./gradlew clean build check
# The version comes from git: 0.4.0 on the v0.4.0 tag, 0.4.0-dev.3+gabc1234 three commits
# later, 0.0.0-dev+gabc1234 with no reachable tag. Name a build by tagging a commit.
./scripts/git-version.sh
```

Outputs:
- `paper/build/libs/stonyperms-java-paper-<version>.jar`
- `fabric/build/libs/stonyperms-java-fabric-<version>.jar`
- `neoforge/build/libs/stonyperms-java-neoforge-<version>.jar`
- `velocity/build/libs/stonyperms-java-velocity-<version>.jar`
- `core/build/libs/core-<version>.jar`

---

## 📚 Documentation

- [`docs/architecture.md`](docs/architecture.md)
- [`docs/api-contract.md`](docs/api-contract.md)
- [`docs/integrations.md`](docs/integrations.md)
- [`docs/install.md`](docs/install.md)
- [`docs/security.md`](docs/security.md)
- [`docs/limitations.md`](docs/limitations.md)
- [`docs/rollout.md`](docs/rollout.md)
- [`docs/versioning.md`](docs/versioning.md)
- [`docs/storefront/README.md`](docs/storefront/README.md) — auto-updated storefront descriptions & PNG assets for Velocity, Paper / Folia, Fabric / Quilt, and NeoForge

---

## 🌐 Minekube Gate Extensions Suite

| Project | Role | Stack |
| :--- | :--- | :--- |
| [`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate) | Context-aware permissions, SQL/JSON storage, Web UI & HTTP + SSE API | `Go 1.26` |
| **[`stonyperms-java`](https://github.com/andreisugu/stonyperms-java)** *(this repo)* | Paper / Folia, Fabric / Quilt, NeoForge & Velocity standalone/bridge permissions, SQL/JSON, `/stonyperms` & `/sp`, Vault & PAPI | `Java 25` |
| [`stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin) | PumpkinMC WASM bridge/standalone permissions, JSON/SQLite | `Rust` |
| [`gate-bettertab`](https://github.com/andreisugu/gate-bettertab) | Animated RGB / MiniMessage TAB lists, 1.21.2+ sorting, `/nick` & StonyPerms roles | `Go 1.26` |
| [`gate-discord4gate`](https://github.com/andreisugu/gate-discord4gate) | Bidirectional Discord <> Minecraft chat, slash commands & webhook avatars | `Go 1.26` |
| [`gate-hybridforwarding`](https://github.com/andreisugu/gate-hybridforwarding) | Per-backend Velocity Modern, Legacy BungeeCord, BungeeGuard & None forwarding | `Go 1.26` |
| [`gate-simplewhitelist`](https://github.com/andreisugu/gate-simplewhitelist) | Lock-free `atomic.Pointer` whitelist by username, UUID, IP & CIDR | `Go 1.26` |
| [`gate-skinschanger`](https://github.com/andreisugu/gate-skinschanger) | Resilient multi-provider & Mineskin URL skin switcher with live backend refresh | `Go 1.26` |
| [`gate-smartlimbo`](https://github.com/andreisugu/gate-smartlimbo) | Limbo failover, protected sandbox & batched backend auto-reconnect queues | `Go 1.26` |
| [`gate-plugin-builder`](https://github.com/andreisugu/gate-plugin-builder) | Zero-config static Gate bundler (`build.sh`) + Pelican / Pterodactyl egg | `Shell` |

**Questions or setup help?** Join the shared Discord for the whole Gate extensions suite: **[discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)**

---

## 📄 License

Licensed under the [Apache License 2.0](LICENSE) © Andrei.
