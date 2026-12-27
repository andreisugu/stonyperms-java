# Architecture

## Goal

Provide one authoritative StonyPerms permissions engine and HTTP/SSE hub across **Minekube Gate** and **Velocity**, paired with unified **Paper / Folia**, **Fabric / Quilt**, and **NeoForge** adapters (plus **PumpkinMC** via `stonyperms-pumpkin`). Every Java module can run either in **bridge mode** against a Gate or Velocity hub (near-real-time `GET /v1/events` SSE invalidation, `ETag` polling, opt-in write delegation) or in **standalone mode** using the spec-conformant local engine backed by atomic JSON, SQLite, MySQL/MariaDB, or PostgreSQL.

## Design choice (Proxy-Owned Hub + Scoped HTTP/SSE API + Optional Standalone Engine)

In a proxy network, StonyPerms on Gate or Velocity retains exclusive ownership of storage (JSON, SQLite, MySQL/MariaDB, or PostgreSQL), inheritance, weights, wildcards, contexts, expiry, affixes, metadata, and the audit log. Backends talk to the hub's HTTP/SSE API rather than sharing raw files or DB credentials:

- **One canonical spec:** `stonyperms-gate`, `stonyperms-java:core`, and `stonyperms-pumpkin` all conform to `spec/SPEC.md` and pass the shared `spec/conformance/` test suite.
- **No shared database coupling in bridge mode:** Backends on remote hosts communicate strictly over tailnet/WireGuard or TLS without filesystem locks or DB credentials.
- **Near-real-time invalidation + self-healing polling:** SSE (`GET /v1/events`) triggers immediate targeted refreshes while `ETag` / `If-None-Match` periodic refreshes recover automatically from transient stream drops.
- **Opt-in, fail-closed write delegation:** Cross-server mutations go through the hub's HTTP write routes with separate write-tier authentication, `X-StonyPerms-Actor` attribution, and `Idempotency-Key` support, so the hub's in-memory manager and audit log remain the sole writer.

## Components

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ Proxy Hub: Gate (stonyperms-gate) OR Velocity (stonyperms-java:velocity)│
│  Manager ── Engine ── EventBus (ChangeEvent) ── JSON/SQLite/MySQL/PG    │
│      │                                                                  │
│  HTTP/SSE Server (Read Tier + Opt-In Write Tier + StonyPermsWeb UI)     │
└──────┬──────────────────────────────────────────────────────────────────┘
       │  Read:  GET /v1/events (SSE), GET /v1/players/{uuid}, POST /v1/players/batch,
       │         POST /v1/check, GET /v1/users*, /v1/groups*, /v1/tracks*, /v1/health
       │  Write: POST/PUT/PATCH/DELETE /v1/users*|/v1/groups*|/v1/tracks*|/v1/reload,
       │         POST /v1/{editor,tree,verbose}/sessions, GET /v1/logs
       ▼
┌─────────────────────────────────────────────────────────────────────────┐
│ stonyperms-java:core                                                    │
│  StonyPermsClient / StonyPermsEventStream / SnapshotCache               │
│  PermissionResolver / LocalPermissionEngine / SqlLocalStorage           │
│  StonyPermsHttpServer (embedded hub + StonyPermsWeb for Velocity)       │
│  DefaultStonyPermsAPI / CommandHandler / DisplayFormat (legacy + hex)   │
└───┬───────────────────────┬───────────────────────┬─────────────────────┘
    ▼                       ▼                       ▼
 Paper / Folia (paper)   Fabric / Quilt (fabric) NeoForge (neoforge)
  ├─ Batched Attachment   ├─ fabric-permissions   ├─ IPermissionHandler
  ├─ Folia schedulers     │   + Perm API v1       │   (stonyperms:handler)
  ├─ Vault + PAPI         ├─ Scoreboard/Chat      ├─ Scoreboard/Chat
  └─ /stonyperms + /sp    └─ /stonyperms + /sp    └─ /stonyperms + /sp
```

### Proxy Side (`stonyperms-gate`)

`api.Server` starts when `[http_api] enabled = true`. `[http_api] write_enabled` defaults to `false`; if `write_enabled = true` and write-token loading fails, Gate disables the write tier instead of falling back to read tokens. Overlapping tokens between read and write tiers are rejected by `api.New`. Per-IP token buckets (`[http_api] rate_limit_*`, `write_rate_limit_*`) protect both tiers, and `GET /v1/events` fans out typed `ChangeEvent` records from `manager.EventBus`.

### Core (`core`)

- `StonyPermsClient`: JDK `HttpClient`, Gson, read bearer token + optional write bearer token, `connectTimeoutMs` (default 1500 ms) / `requestTimeoutMs` (default 2500 ms), no redirects (`Redirect.NEVER`), `ETag` (`If-None-Match`), `X-StonyPerms-Actor`, `Idempotency-Key`, and `X-Idempotency-Replayed` inspection. Never exposes tokens or response bodies in exception messages.
- `StonyPermsEventStream`: Daemon SSE client for `GET /v1/events` with no request read timeout on the stream itself and exponential backoff between `reconnectMinMs` (default 1000 ms) and `reconnectMaxMs` (default 30000 ms).
- `SnapshotCache`: Bounded cache (default 4096 entries, evicting expired then oldest) keyed by `(uuid, contextKey)` with fresh TTL (`ttlSeconds`) and grace window (`staleGraceSeconds`). Enforces monotonic revision ordering (ignores stale revisions), resets on hub generation changes or revision regressions from `connected` SSE handshakes, and refreshes freshness cleanly on HTTP `304`.
- `PermissionResolver`: Exact port of `engine.Evaluate` precedence:
  1. Direct user nodes (`user: true`) first.
  2. Inherited groups in snapshot array order (descending weight).
  3. Within each source, exact keys beat wildcards, and the longest matching wildcard wins.
- `PermissionService` & `DefaultStonyPermsAPI`: Fail-closed / stale-grace policy, synchronous cache accessors (`getCachedSnapshot`, `checkCached`, `getPrimaryGroup`, `getGroups`, `inGroup`, `getPrefix`, `getSuffix`, `getMeta`, `getAllMeta`), async authoritative reads (`fetchSnapshot`, `fetchSnapshotsBatch`, `listUsers`, `resolveUser`, `fetchUserRecord`, `fetchAllGroups`, `fetchGroup`, `fetchGroupMembers`, `fetchTracks`, `fetchTrack`, `checkAuthoritative`, `fetchHealth`), reactive listeners (`onUserUpdated`, `onChangeEvent`), and write methods that fail closed before HTTP when `!isWriteEnabled()`.
- `CommandHandler`: Shared CLI parser and tab completer across Velocity (`/spv` & `/stonypermsvelocity`), Paper/Folia, Fabric/Quilt, and NeoForge (`/stonyperms` & `/sp`), including duration parsing (`DurationParser`: `s`/`m`/`h`/`d`/`w`/`mo`/`y`/`permanent`, capped at 10 years), trailing `key=value` contexts (`ContextParser`), quoted argument normalization, and `withOnlineAutoEnsure` for online targets not yet persisted on the hub.

### Paper Adapter (`paper`)

- Materializes registered Bukkit permissions (`PluginManager.getPermissions()`) plus literal nodes from the snapshot into one `PermissionAttachment` per player on the main server thread.
- When `apply-to-ops: false`, ops are skipped (`applyIfOnline` leaves ops untouched). When `true` (default), ops also receive the attachment.
- Hooks SSE events (`user_updated` / `user_deleted` invalidate/refresh the online target; `group_updated` / `group_deleted` / `reload` / `expiry_cleanup` refresh all online players), joins, world changes, and periodic polling (`refresh-seconds`).
- Registers `StonyPermsAPI` in Bukkit `ServicesManager`, emits synchronous `StonyPermsUserUpdateEvent` on applied snapshot changes, and registers `PlaceholderAPI` (`%stonyperms_*%`) and `Vault` (`Permission` & `Chat`) only when `integrations.*` is `true` and the optional plugin is enabled (`softdepend: [Vault, PlaceholderAPI]`; neither API jar is shaded).

### Velocity Hub & Adapter (`velocity`)

- Supports both `standalone` (default) and `bridge` modes via `plugins/stonyperms/config.toml`.
- Registers an on-demand Velocity `PermissionProvider` on `PermissionsSetupEvent` mapping directly to `PermissionService.resolve(...)` with live `server=<backend>` contexts and console fallback to Velocity's default provider.
- In `standalone` mode with `[http_api].enabled = true`, hosts `dev.stonyperms.core.server.StonyPermsHttpServer` (JDK virtual-thread HTTP/HTTPS server, `SseHub` for `GET /v1/events`, `WriteHandlers` for `/v1/*`, `IdempotencyCache`, `IpRateLimiter`, `PemTlsLoader`, and embedded StonyPermsWeb assets) so Paper, Fabric, and Pumpkin backends can bridge directly to Velocity without Gate.
- Bundled Web UI assets under `velocity/src/main/resources/stonyperms-web/` are synced from `stonyperms-gate/web/` using `./scripts/sync-web-assets.sh` and verified by `SHA256SUMS` in both `ci.yml` and `release.yml`, as well as by `VelocityPluginTest` against `StonyPermsHttpServer.requiredWebAssetPaths()`.

### Fabric / Quilt Adapter (`fabric`)

- Registers `fabric-permissions-api` listeners (`PermissionCheckEvent`, `OptionRequestEvent`, `OfflinePermissionCheckEvent`, `OfflineOptionRequestEvent`) plus MC `26.4` `fabric-permission-api-v1` `PermissionPredicates.custom`.
- Runs natively on **Quilt Loader** via `fabric.mod.json` alongside standard **Fabric API** (`loader=Quilt` reported at runtime; zero `net.fabricmc.*.impl` imports).
- `applyToOps` (`true` default): when `false`, `FabricRuntime.isOpBypassed` returns `true` for server ops so `fabric-permissions-api` defers (`TriState.DEFAULT`) rather than applying StonyPerms grants/denials. Independently, `/stonyperms` retains console and `playerList.isOp(...)` break-glass authorization.
- Hooks SSE events (`user_updated` / `user_deleted` -> targeted player refresh if online; `group_updated` / `group_deleted` / `reload` / `expiry_cleanup` -> `refreshAll`), `JOIN`, and periodic polling (`refreshSeconds`).
- Exposes `StonyPermsFabricMod.api()` and fires `StonyPermsEvents.USER_UPDATED` (on the server thread when available) and `StonyPermsEvents.CHANGE_RECEIVED`.

### NeoForge Adapter (`neoforge`)

- Implements NeoForge's `IPermissionHandler` (`stonyperms:handler`, activated via `permissionHandler = "stonyperms:handler"` in `config/neoforge-synced.toml`), supporting online/offline checks, `&#RRGGBB` hex + legacy chat/scoreboard display formatting, live Brigadier command-tree resync, and `StonyPermsNeoForgeMod.api()`.

## Refresh, Invalidation & Failure Modes

| Condition | Behavior |
| --- | --- |
| Mutation on Gate while SSE connected | Proxy emits typed `ChangeEvent` -> backend triggers targeted or full refresh within milliseconds |
| SSE disconnected or event dropped | Exponential backoff reconnect + periodic `refresh-seconds` poll with `If-None-Match` (`304 Not Modified` extends TTL) |
| API down, no cache, `fail-closed=true` | Deny bridge-managed permissions (`Tri.FALSE` / empty attachment); platform defaults for unmanaged nodes |
| API down, cache within `stale-grace-seconds` | Serve cached snapshot when `use-stale-on-error=true` |
| API down, cache past `stale-grace-seconds` | Deny if `fail-closed=true`, else fall back to platform defaults |
| `bridge.write_enabled = false` / `bridge.write-enabled: false` or missing write token | Write API methods and mutating `/stonyperms` subcommands fail closed without issuing HTTP writes |
| Missing read token on startup | Adapter logs a clear error and disables itself cleanly without crashing the server |
