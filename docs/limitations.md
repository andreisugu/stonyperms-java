# Limitations & Operational Boundaries

These are deliberate design boundaries in `stonyperms-java` and `stonyperms-gate`.

## The Minecraft line this release targets

Paper, Folia, Fabric, Quilt, NeoForge, the Gate plugin, and PumpkinMC (`0.3.1+26.4.1-26.70`, using
the backward-compatible v0.2 WIT / `pumpkin-plugin-api 0.3.0+26.4-26.70` ABI) all target Minecraft
**26.4.1**, the current release.

Paper (`26.4.1.build.90-beta`) and NeoForge (`26.4.1.5-beta`) currently track beta API lines for 26.4.1.
Folia publishes stable builds up through `26.3` (verified live with `stonyperms-java-paper-*.jar`), while
Quilt Loader runs standard Fabric mods with standard `fabric-api` (QSL/QFAPI were discontinued in 2025/2026;
verified live on Quilt Loader `0.30.2` + `26.3`, pending a full Quilt Loader release providing `fabricloader >= 0.20.0`).

## Paper: the 26.4.1 artifact tracks a beta API line

Paper has **no stable 26.4.1 yet**. Paper's `26.4.1` line on `repo.papermc.io` has graduated from
alpha to beta; the newest at the time of writing is `26.4.1.build.90-beta`, and that is the build
the Paper plugin compiles and tests against. The last stable Paper API was the `26.3` line
(`26.3.build.256-stable`), which is what this plugin used before.

This is a deliberate choice, made so the Paper adapter, the Fabric mod and the Gate plugin all
speak the same Minecraft line (`26.4.1`). It is not a claim that Paper's 26.4.1 is
stable, and nothing in this repository should be read as one.

What it means for an operator:

- **Paper has not declared 26.4.1 production-ready.** Beta builds are Paper's pre-release
  channel: the API, the configuration surface and the server jar itself can still change between
  builds. A plugin compiled against `26.4.1.build.90-beta` is not promised to load on
  an older alpha/beta build, and the reverse holds too.
- **Pin the Paper server build as well.** If you run this jar, run a Paper `26.4.1` build close to
  the one above and re-test after each Paper upgrade. The plugin's failure mode is the normal
  one for a binary API skew: a `NoSuchMethodError` or `NoClassDefFoundError` at enable time,
  not a quiet behaviour change.
- **If you need stability on Paper, stay on 26.3.** Use the previous StonyPerms release against
  Paper `26.3` with a stable API. Mixed networks work: a Gate `0.84` proxy and 26.4.1 Fabric
  servers will still talk to a 26.3 Paper backend, because the bridge contract between the
  suite's halves is HTTP + SSE, not the server API.
- **The Fabric and Gate halves are not in this position.** Fabric is pinned to Minecraft `26.4.1`,
  the current release, and Gate `0.84.x` is a stable Gate release.
- The `api-version` in `plugin.yml` is `26.1` so the same jar loads cleanly on both Paper `26.4.1`
  and stable Folia `26.3` without half-running on legacy pre-26.x servers. **Folia** shares the
  Paper artifact; there is no separate Folia build (see the Folia section below).

## Folia: regionized multithreading support

StonyPerms Java supports **Folia** from the same `stonyperms-java-paper-*.jar`. The plugin declares
`folia-supported: true`, so Folia loads it directly and does not reject it as a legacy Bukkit plugin.

- **Scheduler selection:** On Folia, StonyPerms never schedules Bukkit tasks against the removed
  global main thread. Region-sensitive work is dispatched through Folia's schedulers:
  - **`EntityScheduler`** — per-entity/per-player work on the owning region thread: applying or
    refreshing a player's `PermissionAttachment`, targeted refreshes after SSE `user_updated` /
    `user_deleted` events, join/world-change refresh, chat/tablist display updates, and chat output
    from `/stonyperms` / `/sp`.
  - **`GlobalRegionScheduler`** — server/world-wide ticks and periodic refresh sweeps not tied to a
    single entity region, plus reload/`expiry_cleanup` refresh fan-out.
  - **`AsyncScheduler`** — bridge HTTP fetches, SSE reconnect handling, snapshot cache updates, and
    SQL I/O that do not touch Bukkit/region-owned state; results are handed back to the owning
    entity/global region scheduler before mutating game state.
  - On regular Paper, the adapter falls back to the standard Bukkit scheduler; the evaluation engine
    and storage layer remain unchanged.
- **Region-thread safety:** StonyPerms itself avoids cross-region access: attachment mutation and
  chat/tablist updates run on the player's entity scheduler; no Bukkit world/entity state is read or
  written from `AsyncScheduler`. Third-party plugins calling `StonyPermsAPI` from their own threads
  remain responsible for following Folia's region-thread rules (for example scheduling their own
  callbacks through `EntityScheduler` before touching player state).
- **Upstream version status:** Folia publishes builds in lockstep with Paper. Paper's `26.4.1` line
  has no stable release yet (newest tested: `26.4.1.build.90-beta`), so treat Folia `26.4.1` as a
  prerelease line too: pin a Folia build close to the Paper API pin and re-test after each upgrade.
  If you need a stable server, stay on the previous stable `26.3` line with the matching StonyPerms
  release. Do not mix a Folia `26.4.1` server with a plugin compiled for an older API line.
- **Optional integrations:** Vault and PlaceholderAPI are loaded only when present and `softdepend`
  is satisfied; ensure any third-party integration plugin you use is itself Folia-compatible.
- **Contexts and commands:** `server`/`world` contexts, `/stonyperms`, `/sp` (standalone), and the
  web editor flow are identical to Paper; command execution is region-aware on Folia.

## Paper / Folia: no arbitrary on-demand permission hook

Bukkit's `Permissible.hasPermission(String)` is a map lookup rather than a callback hook. The Paper / Folia adapter materializes a finite permission universe:

- every `Permission` registered with `PluginManager` (including `plugin.yml` declarations);
- every literal (non-wildcard) node in the player's StonyPerms snapshot.

Wildcards are expanded against that declared universe:

- Undeclared nodes checked by plugins will not match a StonyPerms wildcard unless the plugin registers the node in `plugin.yml` or a matching literal node exists in StonyPerms.
- If a registered Bukkit parent permission has a declared child not explicitly materialized with the same boolean value, the parent node is omitted from the attachment so child denials or undefined children are not overridden by Bukkit recalculation.
- Dynamically registered permissions appear on the next SSE-triggered or scheduled refresh.
- On Folia, the same materialization runs per player through `EntityScheduler` on that player's
  region thread; registered plugin permission universe collection is done without assuming a single
  global player/world thread.

## Fabric / Quilt: `fabric-permissions-api` scope & provider exclusivity

- Listeners cover `PermissionCheckEvent`, `OptionRequestEvent`, `OfflinePermissionCheckEvent`, and `OfflineOptionRequestEvent`. Mods relying purely on raw vanilla permission levels without `fabric-permissions-api` are not intercepted (intentionally avoiding fragile NMS/mixin `ServerPlayer.permissions()` overrides).
- **Vanilla command permissions (`minecraft.command.*`) on Fabric / Quilt:** Just like LuckPerms on Fabric, StonyPerms does not inject permission checks into vanilla commands on its own. Install **[VanillaPermissions](https://github.com/DrexHD/VanillaPermissions)** (`DrexHD/VanillaPermissions`, mod id `vanilla-permissions`, e.g. `0.4.1+26.4`) alongside StonyPerms to expose `minecraft.command.<cmd>`, sub-nodes (such as `minecraft.command.gamemode.creative`), and `minecraft.bypass.*` nodes through `fabric-permissions-api` (MC `26.4` also adds `minecraft.commands.entity_selectors` natively). StonyPerms does not hardcode a static vanilla command list — autocomplete and hub catalogs strictly record permissions actually queried at runtime by installed mods (use `/sp verbose record` to discover checks that have not fired yet).
- `fabric-permissions-api` uses the first non-`DEFAULT` listener; never run a second standalone permission provider mod alongside the bridge.
- **Quilt Loader compatibility (standard Fabric API):**
  - The same `stonyperms-java-fabric-*.jar` runs on **Quilt Loader** via its built-in Fabric mod compatibility layer; `fabric.mod.json` (`environment: "server"`, plus the declared `fabricloader >=0.18.4`, `fabric-api`, `fabric-permissions-api-v0`, `minecraft ~26.4`, and `java >=25` dependencies) is consumed as-is. There is no separate Quilt artifact or Quilt-only entrypoint; at runtime StonyPerms detects `quilt_loader` and reports `loader=Quilt`.
  - Because QSL and Quilted Fabric API (QFAPI) were discontinued for modern Minecraft versions, install standard **Fabric API** and **`fabric-permissions-api`** alongside StonyPerms on Quilt Loader.
  - Provider exclusivity is unchanged on Quilt: StonyPerms must be the only non-`DEFAULT` `fabric-permissions-api` provider.
  - Quilt Loader `0.30.2` reports `fabricloader 0.19.5`, while Fabric API on Minecraft `26.4.1` requires `fabricloader >= 0.20.0` (and `stonyperms-java-fabric` uses `PermissionPredicates.custom`, added in MC `26.4`). Full Minecraft `26.4.1` Quilt execution therefore awaits a Quilt Loader release providing `fabricloader >= 0.20.0`; `QuiltCompatibilityTest` enforces zero Fabric internals, Jar-in-Jar metadata, and `fabricloader >=0.18.4` in CI meanwhile. Report issues with the Quilt Loader, Fabric API, and `fabric-permissions-api` versions attached.

## NeoForge: `PermissionAPI` auto-activated handler & beta line

- NeoForge selects the active `IPermissionHandler` via `permissionHandler` in `config/neoforge-synced.toml` (defaults to `neoforge:default_handler`). During `PermissionGatherEvent.Handler`, StonyPerms **automatically** switches `neoforge:default_handler` to `stonyperms:handler` so other mods calling `PermissionAPI.getPermission(...)` route through StonyPerms without manual configuration. If another permission mod has explicitly set a non-default `permissionHandler`, StonyPerms preserves it; set `permissionHandler = "stonyperms:handler"` manually only when overriding that third-party handler.
- Like Fabric, mods that check raw vanilla OP levels without calling NeoForge's `PermissionAPI` are not intercepted. Upstream NeoForge does not wrap vanilla commands in `PermissionNode`s (and `DrexHD/VanillaPermissions` is Fabric/Quilt-only), so vanilla commands remain OP-level-only unless another mod routes them through `PermissionAPI`.
- NeoForge `26.4.1.5-beta` is currently on a beta API line for Minecraft `26.4.1`; pin your NeoForge server build close to the tested version.

## Bridge token files & rotation

`stonyperms-gate` (`LoadTokens`) and the Java/Pumpkin bridge adapters support up to 4 newline-separated tokens and `#` comments per tier for zero-downtime key rotation. `HttpServerConfig.parseTokenLines(...)` feeds Paper/Folia (`PaperConfig`), Fabric/Quilt and NeoForge (`CanonicalAdapterConfig`), and Velocity (`VelocityConfig`); `StonyPermsClient` sends the first token and retries with the next tier token on `401 Unauthorized` (the hub rejects the credential before handling, so replaying the request is safe). The last token's response is surfaced when every token is rejected. SSE event streams reconnect with the primary token and fall back to periodic refresh if it is revoked. Read and write rotation lists must not overlap.

## Write path & idempotency boundaries

- Writes are **opt-in and fail closed** (`write.enabled = false` by default). Backends without a distinct write token never issue write requests.
- **Vault async writes:** When `write.enabled = true`, Vault `Permission` and `Chat` mutating calls dispatch asynchronously via `CompletableFuture` on the bridge I/O pool and return `true` immediately without blocking the server main thread; they return `false` when writes are disabled. Group list reads in `StonyPermsVaultPermission` rely on a cached snapshot from `fetchAllGroups`.
- **In-memory idempotency window:** Gate's `Idempotency-Key` store is bounded in-memory (`4096` entries, `15m` TTL) and resets on Gate restart. External callers such as store fulfillment agents must retain their own durable order ledger and treat idempotency keys as short-window retry protection rather than permanent storage.
- **No silent offline UUID creation on path mutations:** Writing by username to `/v1/users/{id}/...` fails with `404 user_not_found` if Gate has never seen that player. Programmatic callers provisioning brand-new offline/pre-join buyers must call `ensureUser(..., createOffline=true)` (`POST /v1/users`) or pass a verified Mojang UUID first.

## Contexts

- Adapters automatically attach `server` (when `server-name` / `serverName` is non-empty) and `world`. Plugins or external callers needing custom context keys (region, gamemode, etc.) must pass them explicitly to `StonyPermsAPI` / `POST /v1/check` / HTTP endpoints.
- During a world-change refresh, the prior world's snapshot briefly serves until the async fetch returns.

## Expiry boundaries & SSE propagation

- SSE (`GET /v1/events`) pushes changes immediately when connected, dropping events only if a single slow subscriber fills its 64-event proxy buffer. Periodic polling (`refresh-seconds = 30`) with `If-None-Match` (`304 Not Modified`) heals any missed frame.
- Proxy `expiry_cleanup` ticks once per minute; the Java `PermissionResolver` also checks `expiry` locally at evaluation time so expired nodes stop granting immediately even before the next refresh tick.

## Reload and sync command semantics

- **`reload`** reloads permission data only: local storage in standalone mode, or cached snapshots from the already-configured hub in bridge mode. It does not re-read platform configuration. `reload remote` asks the configured hub to reload its own storage.
- **`reloadconfig`** re-reads local configuration, then reloads permission data. Java adapters perform their full platform reload, so structural changes such as mode, storage, or hub URL can replace the active backend immediately. Pumpkin applies only settings that are safe to change live (chat/display, IPC allowlists, web URLs, and bridge failure/stale/OP policy); its structural changes are reported as requiring a restart rather than partially applied.
- **`sync` / `networksync`** reload authoritative storage (the local store in standalone mode or the configured hub in bridge mode) and refresh connected backends; `networksync` also broadcasts the change where the host supports it.

## Mid-session command-tree refreshes (`0x11`)

- **Paper / Folia, Fabric / Quilt, and NeoForge:** Automatically resend `ClientboundCommandsPacket` (`0x11`) mid-session via `player.updateCommands()` / `sendCommands(player)` when permissions change, so newly granted or revoked commands update in client tab-complete without reconnecting.
- **Velocity and Gate:** Neither proxy API exposes a standalone `updateCommands()` call. When a player is connected to a bridged Paper, Fabric, or NeoForge backend with SSE enabled, even proxy-only permission changes bounce through the backend's `updateCommands()` push and re-inject proxy commands live. On backends without a StonyPerms SSE bridge, proxy command suggestions refresh on server switch or reconnect.
- **PumpkinMC:** The WIT v0.2 plugin API exposes `reload-commands-for-everyone` on the host context (whole-server, no per-player variant); the adapter resends command trees after refreshes that store a new or changed snapshot, after a snapshot becomes usable again, and after failed refreshes. Execution permission checks update immediately, and root literals filtered from the spawn-time packet (evaluated before the delayed join refresh lands) reappear mid-session without reconnecting.

## Prefix, suffix, and metadata formatting

- Values pass through verbatim (`&` codes, MiniMessage tags, etc.) without format translation.
- Metadata is a flat `Map<String, String>`. Vault `Chat` number/boolean `InfoNode` queries parse cleanly from strings and write string values, with `DEFAULT_VAULT_AFFIX_PRIORITY = 100` for Vault prefix/suffix writes.

## Ops and break-glass

- `apply-to-ops: true` (default) applies StonyPerms permissions to operators on Paper / Folia and Fabric / Quilt. Setting `apply-to-ops: false` skips ops (`Paper`/`Folia` skips attachment application; `Fabric`/`Quilt` `isOpBypassed` yields `TriState.DEFAULT`), leaving them vanilla without denying them.
- Fabric / Quilt console and `ops.json` ops retain break-glass `/stonyperms` access in both modes.

## Standalone Web Editor & `SP1E` Paste Relay Limits

- **Supported `applyedits` code formats:**
  - `sp_...`: short, single-use in-memory code issued by a live hub session.
  - `sp1_...` / `sp2_...`: portable offline gzipped + base64url payload / delta codes (decoded without any network request).
  - `p1_{id}.{key}`: `SP1E` zero-knowledge encrypted relay code fetched solely from the server's locally configured `web_paste_url` (`web-paste-url` on Paper) and deleted best-effort after apply.
- **Payload bounds:**
  - Inline `#data=sp1_...` fallback URLs and portable `sp1_` / `sp2_` codes are capped at **64 KiB** (`65,536` bytes) of uncompressed JSON. Standalone `.spedit` files (`applyedits file <name>`) are capped at **128 KiB** raw file size.
  - Encrypted `SP1E` relay envelopes are capped at **1 MiB** (`1,048,576` bytes) on the wire; decompressed UTF-8 JSON is capped at **1 MiB** for `editor-apply` (`0x02`) and **4 MiB** (`4,194,304` bytes) for session views (`editor-session`, `tree-session`, `verbose-session`).
- **Fallback behavior:** If `web_paste_url` is disabled (`""`, `"disabled"`, `"none"`, `"off"`, or Paper YAML `null`) or the relay fails/times out, session commands fall back automatically to inline `#data=sp1_...` links. Snapshots over 64 KiB fail with `413 portable_payload_too_large` until a filter is applied, the relay is enabled/reachable, or a Gate/Velocity hub is used.
