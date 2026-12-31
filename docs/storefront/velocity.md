![StonyPerms Velocity](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-velocity.png)

[![Velocity](https://img.shields.io/badge/Velocity-4.4.2-7c3aed?style=flat-square)](https://papermc.io/software/velocity)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms Velocity** is a full proxy permissions engine, Gate-compatible HTTP + live SSE permissions hub, and embedded **StonyPermsWeb** UI host for **Velocity 4.4.x** (built against Velocity API `4.4.2`, Java `25+`).

Run Velocity as your network's standalone single source of truth — Paper / Folia, Fabric / Quilt, and PumpkinMC backends can bridge directly to Velocity over HTTP + SSE with zero Gate requirement — or connect Velocity in `bridge` mode to an upstream Gate or Velocity hub.

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), copy `lp-migration.json.gz` into StonyPerms' `exports/` folder, and run `/spv import luckperms lp-migration.json.gz --replace`. Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively, and `/spv` (`/stonypermsvelocity`) maintains broad LuckPerms-style CLI compatibility for migration and common administration while leaving `/sp` and `/stonyperms` free for backend game servers.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Velocity 4.4.x+** as a proxy hub (its Minecraft range follows Velocity) and **Minecraft 26.4.1+ / Java 25+** on Java servers. Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Key Features

- **Native Velocity Permissions (`PermissionsSetupEvent`):** On-demand `PermissionProvider` with exact nodes, wildcards (`*`, `prefix.*`), explicit denials, shorthand expansion (`{a,b}`, `(a|b)`, `{1-N}`), RE2 regular expressions (`r=...`), and live `server=<backend>` contexts.
- **Full Gate-Compatible HTTP + Live SSE Hub (`[http_api]`):** Opt-in embedded HTTP/HTTPS server exposing `/v1/*` snapshots, `GET /v1/events` SSE live invalidation, dual-tier read/write bearer tokens with rotation, per-IP rate limits, `ETag` caching, and idempotent audited writes.
- **Bundled StonyPermsWeb UI with Live Save & Zero-Knowledge E2E Paste:** Serves the full Web Permissions Editor (`/spv editor`), Verbose Viewer (`/spv verbose paste`), and Permission Tree (`/spv tree`) directly from Velocity with one-click **Live Save** — or **SP1E zero-knowledge AES-256-GCM encrypted links** (short `p1_` apply codes, key kept in the browser `#fragment`, self-hostable or opt-out) with automatic relay-free `sp1_`/`sp2_` fallback when the HTTP server is disabled. Try the [live demo](https://stonyperms.192015145.xyz/).
- **Multi-Backend Storage (JSON + HikariCP `7.1.0` SQL):**
  - **JSON** *(default)* — crash-safe atomic flat files interchangeable with StonyPerms Gate and Pumpkin.
  - **SQLite** (`3.54.1.0`), **MariaDB / MySQL** (`4.0.0`), and **PostgreSQL** (`42.7.14`) implementing canonical schema v1.
- **Complete Admin CLI & Interactive Help:** Registers `/spv` and `/stonypermsvelocity` (leaving `/sp` and `/stonyperms` free for backend game servers) with full `user`, `group`, `track`, `check`, `search`, `bulkupdate`, `export`/`import`, `networksync`, `verbose`, `editor`, `tree`, and `log` trees, 4-page / 9-topic clickable help (`/spv help <topic>`), smart error hints with runnable examples, inline clickable pagination & `bulkupdate` confirm buttons, and full tab-completion.

---

## Installation & Quick Start

1. Download the latest `stonyperms-java-velocity` jar from the **Versions / Files** tab above.
2. Drop the jar into Velocity's `plugins/` directory (requires **Velocity 4.4.x** and **Java 25+**).
3. Start Velocity once to generate `plugins/stonyperms/config.toml`.

### Enable the HTTP/SSE Hub & Embedded Web UI (`plugins/stonyperms/config.toml`)

```toml
mode = "standalone"

[standalone]
storage_type = "json" # json | sqlite | mysql | mariadb | postgresql

[http_api]
enabled = true
listen = "127.0.0.1:8737"
token_file = "api.token"
sse_enabled = true
# editor_public_url = "https://perms.example.com"
```

Create a read token (`openssl rand -hex 32 > plugins/stonyperms/api.token`) and point your **Paper / Folia**, **Fabric / Quilt**, or **PumpkinMC** backends at `http://127.0.0.1:8737` (or your private tailnet/TLS address).

---

## Common Commands

Aliases on Velocity: `/spv`, `/stonypermsvelocity` (`/sp` and `/stonyperms` are intentionally left free so they always pass through to backend game servers — matching LuckPerms' proxy alias separation).

| Command | Action |
| :--- | :--- |
| `/spv editor` | Open the embedded StonyPermsWeb editor with Live Save |
| `/spv user <player> parent add <group>` | Add a player to a group |
| `/spv user <player> parent addtemp <group> 7d` | Grant a temporary rank |
| `/spv group <group> permission set <node> true server=survival` | Set a backend-scoped permission |
| `/spv group <group> meta setprefix 50 "&c[Admin] "` | Set a weighted prefix |
| `/spv networksync` | Reload storage and broadcast SSE updates to all connected backends |

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - The optional HTTP + SSE hub (`[http_api]`) is **disabled by default** and binds to `127.0.0.1:8737`; optional `bridge` mode connects only to your configured upstream hub URL.
  - When `[http_api]` is disabled and an admin explicitly runs `/spv editor`, `/spv tree`, or `/spv verbose paste`, StonyPerms encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL `#fragment`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay `https://stonyperms-paste.192015145.xyz`. Set `web_paste_url = ""` to opt out completely (relay-free `#data=sp1_` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Velocity `/spv editor` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. `/spv tree` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. `/spv verbose paste` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports `ttlSeconds=3600` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Velocity** *(this listing)* | Velocity `4.4.2` (Java 25+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Paper** | Paper `26.4.1` / Folia (Vault + PlaceholderAPI) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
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
