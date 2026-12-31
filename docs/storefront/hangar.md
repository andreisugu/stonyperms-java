![StonyPerms Plugins](https://raw.githubusercontent.com/andreisugu/stonyperms-java/main/docs/assets/storefront-banner-hangar.png)

[![Paper](https://img.shields.io/badge/Paper-26.4.1-ef4444?style=flat-square)](https://papermc.io/software/paper)
[![Folia](https://img.shields.io/badge/Folia-26.4.1-dc2626?style=flat-square)](https://papermc.io/software/folia)
[![Velocity](https://img.shields.io/badge/Velocity-4.4.2-7c3aed?style=flat-square)](https://papermc.io/software/velocity)
[![Java](https://img.shields.io/badge/Java-25+-ED8B00?style=flat-square&logo=openjdk&logoColor=white)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square)](https://github.com/andreisugu/stonyperms-java/blob/main/LICENSE)

**StonyPerms** is a modern contextual permissions suite for **Paper 26.4.1**, **Folia 26.4.1**, and **Velocity 4.4.x** (Java `25+`). Run **Paper/Folia** standalone with local JSON/SQL storage, or run **Velocity** as your network's Gate-compatible HTTP + live SSE permissions hub (with embedded **StonyPermsWeb** UI) syncing Paper, Folia, Fabric/Quilt, NeoForge, and PumpkinMC backends in real time.

> **Build note:** Paper and Folia `26.4.1` currently track a prerelease API line (`26.4.1.build.90-beta`). Pin your Paper or Folia server build close to this version; see [docs/limitations.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/limitations.md).

[![StonyPermsWeb Editor](https://raw.githubusercontent.com/andreisugu/stonyperms-gate/main/docs/assets/stonyperms-web-editor.png)](https://stonyperms.192015145.xyz/editor?demo=1)

---

## Migrating from LuckPerms

Export from LuckPerms (`/lp export lp-migration`), copy `lp-migration.json.gz` into `plugins/StonyPerms/exports/` (or `plugins/stonyperms/exports/` on Velocity), and run `/sp import luckperms lp-migration.json.gz --replace` (or `/spv import luckperms ...` on Velocity). Groups, weights, prefixes/suffixes, contexts, regex `r=` nodes, temporary expiries, tracks, and users import natively with broad LuckPerms-style CLI compatibility for migration and common administration.

> **Supported Versions Policy:** StonyPerms targets the modern unobfuscated Minecraft era: **Paper / Folia 26.4.1+ and Velocity 4.4.x / Java 25+**. Legacy Minecraft `1.8`–`1.21` backports are not supported today and are not a committed roadmap item; a low-priority Paper/Folia compatibility investigation is tracked internally. If you need older versions today, LuckPerms remains the right tool for that line.

---

## Choosing the Right File

| Platform | File in **Versions** | Commands | Highlights |
| :--- | :--- | :--- | :--- |
| **Paper / Folia** | `stonyperms-java-paper-<version>.jar` → `plugins/` | `/sp`, `/stonyperms` | Native Folia `folia-supported: true` region-safe schedulers, **Vault** (`Permission` + `Chat`), **PlaceholderAPI** (`2.12.3`), chat/tablist/nickname formatting, standalone JSON/SQL or live bridge mode. |
| **Velocity** | `stonyperms-java-velocity-<version>.jar` → `plugins/` | `/spv`, `/stonypermsvelocity` | Full proxy permissions engine + Gate-compatible HTTP/SSE hub + embedded **StonyPermsWeb** UI with live save, standalone JSON/SQL or upstream bridge mode. |

---

## Key Features

- **Dual-Mode Everywhere (`standalone` or `bridge`):** Both Paper/Folia and Velocity ship with local **JSON**, **SQLite** (`3.54.1.0`), **MariaDB/MySQL** (`4.0.0`), and **PostgreSQL** (`42.7.14`) via HikariCP `7.1.0` — or bridge over Bearer HTTP + `GET /v1/events` SSE so connected backends receive revision invalidations.
- **Native Folia & Paper Ecosystem Hooks:** Region-safe `EntityScheduler` / `GlobalRegionScheduler` / `AsyncScheduler` execution, full **Vault** `Permission` + `Chat` provider, **PlaceholderAPI** expansion (`%stonyperms_prefix%`, `%stonyperms_suffix%`, `%stonyperms_primary_group%`, `%stonyperms_meta_<key>%`, `%stonyperms_has_permission_<node>%`, `%stonyperms_in_group_<group>%`, `%stonyperms_expiry_time_<perm>%`), and native Adventure chat/display formatting.
- **Velocity HTTP/SSE Hub & Embedded StonyPermsWeb:** Serve the full `/v1/*` REST API, live SSE event stream, and built-in **StonyPermsWeb** Editor directly from Velocity (using `/spv editor` for Live Save), or use **SP1E zero-knowledge AES-256-GCM encrypted links** with short `p1_` apply codes in standalone mode (opt-out or self-hostable with automatic relay-free fallback).
- **Full Evaluation Spec:** Exact nodes, wildcards (`*`, `plugin.*`), explicit denials, shorthand expansion, RE2 regex (`r=...`), temporary expiries, inheritance weights, promotion/demotion tracks, and contextual matching (`server`, `world`, `dimension-type`, `gamemode`).
- **Interactive CLI:** 4-page / 9-topic clickable help (`/sp help <topic>` / `/spv help <topic>`), runnable error hints, inline clickable pagination & `bulkupdate` confirm buttons, and full tab-completion.

---

## Privacy, Security & Network Access

- **Open source & zero telemetry:** Licensed under Apache-2.0 with zero analytics, zero background update checks, zero obfuscation, and zero dynamic binary downloads.
- **Explicit, admin-controlled network access only:**
  - Optional `bridge` mode connects solely to the server admin's own configured Gate or Velocity hub URL; the Velocity HTTP/SSE hub binds loopback (`127.0.0.1:8737`) by default with Bearer token authentication.
  - In standalone mode without a local web host, running `/sp editor`, `/sp tree`, or `/sp verbose paste` encrypts the session **locally** with AES-256-GCM (the 256-bit key stays strictly in the URL `#fragment`, never sent to any server; 1-hour expiry; deleted on apply) and uploads only ciphertext to the open-source relay `https://stonyperms-paste.192015145.xyz`. Set `web_paste_url = ""` (or `standalone.web-paste-url: ""` on Paper) to opt out completely (relay-free `#data=sp1_` URLs) or point it at your own self-hosted relay.
  - **Uploaded payloads:** Standalone `/sp editor` can include up to 500 stored user records (usernames, UUIDs, primary groups, parents, permissions, metadata, prefixes/suffixes, expiries, and contexts), all groups/tracks, known permission nodes (up to 5,000), and observed context keys/values. `/sp tree` includes the filtered permission catalog and, when a player is selected, that player's username/UUID and per-node results. `/sp verbose paste` includes recorded subjects, queried permissions, results, sources, and captured call stacks. Nothing uploads until an administrator explicitly runs one of these commands. The public relay reports `ttlSeconds=3600` and in-memory storage at its [health endpoint](https://stonyperms-paste.192015145.xyz/v1/health); apply payloads are deleted on apply and expired session blobs are unavailable after TTL.

---

## StonyPerms Family

| Variant | Platform | Source & Docs |
| :--- | :--- | :--- |
| **StonyPerms Paper & Velocity** *(this listing)* | Paper `26.4.1` / Folia & Velocity `4.4.2` (Java 25+) | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Fabric & NeoForge** | Fabric / Quilt `26.4.1` & NeoForge `26.4.1` | [GitHub](https://github.com/andreisugu/stonyperms-java) |
| **StonyPerms Gate** | Minekube Gate Proxy (Go) | [GitHub](https://github.com/andreisugu/stonyperms-gate) |
| **StonyPerms Pumpkin** | PumpkinMC WebAssembly Plugin (Rust) | [GitHub](https://github.com/andreisugu/stonyperms-pumpkin) |

---

## Links & Support

- **Web Editor & Wiki:** [stonyperms.192015145.xyz](https://stonyperms.192015145.xyz/)
- **Source & Docs:** [github.com/andreisugu/stonyperms-java](https://github.com/andreisugu/stonyperms-java)
- **Install Guide:** [docs/install.md](https://github.com/andreisugu/stonyperms-java/blob/main/docs/install.md)
- **Community Discord:** [discord.gg/hMpK3QpXKn](https://discord.gg/hMpK3QpXKn)
