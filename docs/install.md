# Install and configure

Nothing here was applied to a live server. These are the staged steps for the
owner.

## 1. Gate / StonyPerms

On the Gate host:

1. Update to a `stonyperms-gate` build containing the read-only API (PR
   `andreisugu/stonyperms-gate#1`).
2. Enable the API in `config/stonyperms.toml`:

   ```toml
   [http_api]
   enabled = true
   listen = "127.0.0.1:8737"
   token_file = "config/stonyperms-api.token"
   allow_remote = false
   tls_cert = ""
   tls_key = ""
   snapshot_ttl_seconds = 30
   ```

3. Create the token:

   ```bash
   umask 077
   openssl rand -hex 32 > config/stonyperms-api.token
   chmod 600 config/stonyperms-api.token
   ```

4. Restart Gate (or reload, if your build reloads plugin config) and verify:

   ```bash
   TOKEN="$(cat config/stonyperms-api.token)"
   curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8737/v1/health
   curl -s -H "Authorization: Bearer $TOKEN" \
     "http://127.0.0.1:8737/v1/players/069a79f4-44e9-4726-a5be-fca90e38aaf5?server=lobby"
   ```

If the API is remote, bind the tailnet address and set
`[http_api] allow_remote = true`, or terminate TLS in front of it. Never expose it to
the public internet.

## 2. Paper / Folia

Paper has no stable `26.4.1` release yet: this plugin is compiled against the newest `26.4.1` beta API
on purpose, and you should pin your Paper server build close to it. See
[`limitations.md`](limitations.md#paper-the-2641-artifact-tracks-a-beta-api-line) before
deploying, and stay on Paper `26.3` with the previous release if you need a stable server. The
same jar runs on **Folia** (`folia-supported: true`, with region-safe `EntityScheduler`,
`GlobalRegionScheduler`, and `AsyncScheduler` execution); Folia `26.4.1` shares the Paper prerelease
line, so pin a Folia build close to the Paper API pin.

1. Drop `stonyperms-java-paper-0.1.0-SNAPSHOT.jar` into `plugins/`.
2. Start once to create `plugins/StonyPerms/config.yml`, then stop.
3. Configure:

   ```yaml
   mode: "bridge"
   server-name: "lobby"         # must match StonyPerms' backend name
   apply-to-ops: true
   debug: false

   bridge:
     url: "http://127.0.0.1:8737"
     token: ""
     token-file: "token"        # relative to plugins/StonyPerms/
     connect-timeout-ms: 1500
     request-timeout-ms: 2500
     refresh-seconds: 30
     stale-grace-seconds: 300
     fail-closed: true
     use-stale-on-error: true
     sse-enabled: true
   ```

4. Put the token in `plugins/StonyPerms/token` with mode `600`, or set
   `STONYPERMS_TOKEN` in the service environment.

   ```bash
   install -m 600 /path/to/copied/token plugins/StonyPerms/token
   ```

5. Restart Paper (or Folia) and check:

   ```text
   /stonyperms status
   /stonyperms check <player> <node>
   ```

`server-name` must match the name Gate uses in its `server` context. If you do
not use per-server contexts, it can be empty.

### Paper / Folia behavior

- Permissions are materialized for the Bukkit permission universe at apply
  time: everything registered by plugins plus literal StonyPerms nodes.
- Wildcards (`*`, `prefix.*`) are expanded against that universe.
- A node that no plugin declares and that is not a literal in the snapshot
  cannot be intercepted. If a plugin checks such a node, it sees its own
  default. Ask the plugin to declare its permissions in `plugin.yml`, or add a
  literal StonyPerms node for it.
- `apply-to-ops: true` (default) applies StonyPerms attachments to ops; `false` skips ops entirely and leaves them vanilla.
- On Folia, attachments, refreshes, and chat/tablist updates are scheduled on the player's region thread via `EntityScheduler`; global ticks use `GlobalRegionScheduler`; bridge/SSE/SQL I/O uses `AsyncScheduler`. See [`limitations.md`](limitations.md#folia-regionized-multithreading-support).
- In `standalone` mode, configure the `SP1E` paste relay via `standalone.web-paste-url` in `plugins/StonyPerms/config.yml` (defaults to `"https://stonyperms-paste.192015145.xyz"`; set `""`, `"disabled"`, `"none"`, `"off"`, or YAML `null` to opt out).

## 3. Fabric / Quilt

Requirements on the Fabric (or Quilt) server:

- Minecraft 26.4.1
- Fabric Loader matching the mod's `fabricloader` dependency (or Quilt Loader with a matching `fabricloader` compatibility target)
- Standard **Fabric API** `0.170.x+26.4.1` (used on both Fabric Loader and Quilt Loader — QSL/QFAPI were discontinued in late 2025/early 2026)
- `fabric-permissions-api` `0.7.2` (`fabric-permissions-api-v0`) is **bundled inside `stonyperms-java-fabric-<version>.jar` via Jar-in-Jar** — no separate download needed

1. Drop `stonyperms-java-fabric-<version>.jar` and `fabric-api-*.jar` into `mods/`.
2. Start once to create `config/stonyperms.toml` (any legacy `config/stonyperms.json` or `config/stonyperms-bridge.json` is migrated automatically with a backup), then stop.
3. Configure:

   ```toml
   config_version = 3
   mode = "bridge"
   server_name = "survival"
   debug = false

   [bridge]
   url = "http://127.0.0.1:8737"
   token = ""
   token_file = "token"
   connect_timeout_ms = 1500
   request_timeout_ms = 2500
   refresh_seconds = 30
   stale_grace_seconds = 300
   fail_closed = true
   use_stale_on_error = true
   sse_enabled = true
   ```

4. Put the token in `config/token` (relative to the Fabric config directory)
   with mode `600`, or set `STONYPERMS_TOKEN`.
5. Restart and check `/stonyperms status` in the server console or as an op.

### Fabric / Quilt behavior

- `fabric-permissions-api`'s `PermissionCheckEvent` (v0) and `PermissionEvents.ON_REQUEST` (v1) are answered on demand: wildcards, contexts, `/` path normalization, and non-boolean `PermissionNode<T>` codec meta decoding work automatically.
- `Options` (`prefix`, `suffix`, arbitrary meta keys) are provided.
- Offline checks use the last snapshot fetched for that UUID.
- The same Fabric mod jar loads natively on Quilt Loader with standard **Fabric API**; there is no separate Quilt artifact (QSL/QFAPI are discontinued). Quilt Loader consumes the standard `fabric.mod.json` metadata; `fabric-permissions-api` exclusivity is unchanged (StonyPerms must be the only non-`DEFAULT` provider). See [`limitations.md`](limitations.md) for current Quilt Loader version readiness.
- Mods that never call `fabric-permissions-api` are not covered. That includes
  vanilla `/gamemode`-style permission-level checks in 26.4 unless you install
  **[VanillaPermissions](https://github.com/DrexHD/VanillaPermissions)** (`DrexHD/VanillaPermissions`,
  mod id `vanilla-permissions`, e.g. `0.4.1+26.4`), which routes vanilla commands and bypasses
  through `fabric-permissions-api` as `minecraft.command.<cmd>` (same requirement as LuckPerms
  on Fabric). Autocomplete records only nodes actually queried at runtime by installed mods —
  use `/sp verbose record` to discover checks that have not fired yet.
- Do not run another `PermissionCheckEvent` provider (for example a second
  permissions mod) expecting deterministic ordering: the first non-`DEFAULT`
  listener wins. Run the bridge as the only provider.

## 3b. NeoForge

Requirements on the NeoForge server:

- Minecraft 26.4.1 (Java 25+)
- NeoForge `26.4.1.x` (currently tracks NeoForge's `26.4.1` beta line)

1. Drop `stonyperms-java-neoforge-<version>.jar` into `mods/`.
2. Start once to create `config/stonyperms.toml` (legacy `config/stonyperms.json` auto-migrates with a backup). During `PermissionGatherEvent.Handler`, StonyPerms automatically activates `stonyperms:handler` whenever `config/neoforge-synced.toml` is still set to `neoforge:default_handler` (while preserving any third-party permission handler you explicitly configured — only edit `permissionHandler = "stonyperms:handler"` in `config/neoforge-synced.toml` if overriding another permission mod).
3. Configure `config/stonyperms.toml` (defaults to `mode = "standalone"` with local JSON/SQLite/MariaDB/MySQL/PostgreSQL, or switch to `mode = "bridge"` with `[bridge].url` + `token_file` / `STONYPERMS_TOKEN`).
4. Restart and check `/stonyperms status` in console or as an op.

## 3c. Velocity (Full Proxy Hub or Bridge)

Drop `stonyperms-java-velocity-<version>.jar` into Velocity's `plugins/` folder (Velocity `4.4.x`, Java 25+) and start once to generate `plugins/stonyperms/config.toml`.

- Defaults to `mode = "standalone"` with local JSON/SQLite/MySQL/MariaDB/PostgreSQL storage, live `server=<backend>` contexts, and `/stonyperms` + `/sp`. Set `[standalone] write_enabled = false` for a read-only standalone hub.
- Enable `[http_api]` (`enabled = true`, configure `token` / `token_file`, optionally `write_enabled = true` + distinct `write_token`) to expose the full Gate-compatible HTTP/SSE API (`GET /v1/events`, `/v1/*`) and embedded StonyPermsWeb UI with live-save — Paper / Folia, Fabric / Quilt, and Pumpkin backends point directly at Velocity's `http_api.listen` URL without needing Gate.
- When `[http_api].enabled = false`, standalone `/sp editor`, `/sp tree`, and `/sp verbose paste` use `[standalone].web_paste_url` (see [Standalone Web Editor & `SP1E` Paste Relay](#3d-standalone-web-editor--sp1e-paste-relay) below).
- Set `mode = "bridge"` and configure `[bridge]` if you instead want Velocity to connect as a client to an upstream Gate or Velocity hub.

## 3d. Standalone Web Editor & `SP1E` Paste Relay

When no proxy HTTP hub is exposed (`standalone` mode on Paper / Folia, Fabric / Quilt, NeoForge, or Velocity with `[http_api].enabled = false`), `/sp editor`, `/sp tree`, and `/sp verbose paste` upload an AES-256-GCM encrypted `SP1E` envelope to an ephemeral paste relay and emit short clickable `#p={id}.{key}` URLs (with decryption keys kept strictly in `#fragment`).

- **Configuration key:**
  - **Paper / Folia (`plugins/StonyPerms/config.yml`):** `standalone.web-paste-url: "https://stonyperms-paste.192015145.xyz"`
  - **Fabric / Quilt & NeoForge (`config/stonyperms.toml`), Velocity (`plugins/stonyperms/config.toml`):** `web_paste_url = "https://stonyperms-paste.192015145.xyz"` under `[standalone]`
- **Self-hosting:** Point the key at your own `https://` relay origin (loopback `http://127.0.0.1`, `http://localhost`, or `http://[::1]` is allowed for local testing). Custom relay origins are appended as `&relay=<encoded>` inside `#fragment`.
- **Opt-out:** Set to `""`, `"disabled"`, `"none"`, or `"off"` (or explicit YAML `null` / blank `web-paste-url:` on Paper) to skip all external requests and always generate inline `#data=sp1_...` links.
- **Applying edits:** Run `/sp applyedits p1_<id>.<key>` (or `/stonyperms applyedits p1_<id>.<key>`). The server fetches the encrypted blob exclusively from its locally configured `web_paste_url` / `web-paste-url`, decrypts and applies it, then issues a best-effort `DELETE /v1/pastes/{id}`. Portable `sp1_...` / `sp2_...` codes, in-memory `sp_...` codes, and standalone `applyedits file <name>` (`imports/<name>.spedit`) remain supported.
- **Automatic fallback:** If the relay is disabled, unreachable, times out, or returns a non-2xx status, session commands log a warning and automatically fall back to inline `#data=sp1_...` URLs (when within the 64 KiB offline limit; larger snapshots return a `413` error suggesting a filter or relay/hub).

## 4. Upgrading from StonyPermsBridge

The project was renamed to StonyPerms Java, which moved the Paper plugin name
and the Fabric mod id and therefore the config locations. The upgrade happens
by itself on first start:

| Platform | Old location | New location |
| --- | --- | --- |
| Paper | `plugins/StonyPermsBridge/` | `plugins/StonyPerms/` |
| Fabric | `config/stonyperms-bridge.json` / `config/stonyperms.json` | `config/stonyperms.toml` |

- If only the old location exists it is moved, and the log names both paths.
- If only the new location exists nothing happens.
- If **both** exist the plugin logs a warning and leaves both untouched: nothing
  is merged automatically. Copy what you still need from the old location into
  the new one, then delete the old one.
- The move happens before any default config is written, and it never repeats
  once the old location is gone.

Updated env var names, if you set them in a service unit:

| Before | After |
| --- | --- |
| `STONYPERMS_BRIDGE_TOKEN` | `STONYPERMS_TOKEN` |
| `STONYPERMS_BRIDGE_WRITE_TOKEN` | `STONYPERMS_WRITE_TOKEN` |
| `STONYPERMS_BRIDGE_DB_PASSWORD` | `STONYPERMS_DB_PASSWORD` |

Permission nodes lost the `bridge` segment as well: `stonyperms.bridge.admin`
and `stonyperms.bridge.write` are now `stonyperms.admin` and
`stonyperms.write`. Update any LuckPerms grants that name the old nodes.

## 5. Upgrading from `/spb`

The administration command was renamed from `/spb` to `/stonyperms`. The old
name is gone: there is no alias, so `/spb` fails as an unknown command on both
Paper and Fabric.

| Mode | After this rename |
| --- | --- |
| `mode: "bridge"` | `/stonyperms` only. `/sp` is still left to Gate on the proxy. |
| `mode: "standalone"` | `/stonyperms` and `/sp`. |

- Nothing else changed. Subcommands, arguments, and durations are identical, so
  `/spb user Steve group add vip 30d` becomes
  `/stonyperms user Steve group add vip 30d`.
- This rename did **not** touch permission nodes. They are `stonyperms.admin`
  and `stonyperms.write`, exactly as in section 4 above.
- Anything that dispatches the command by name needs updating: PayNow or store
  fulfillment console commands, RCON/scripts, command blocks, cron jobs, and any
  permission plugin `allowed-commands` style allowlist that names `spb`.

## 6. Common checks

```bash
# proxy truth
/sp check Steve example.node

# backend snapshot/attachment
/stonyperms status
/stonyperms check Steve example.node

# force a refresh after a group change
/stonyperms refresh Steve
```

If `/stonyperms status` shows a last error, check in this order:

1. Is `[http_api] enabled = true` and is Gate listening?
2. Does the token match (environment variable first)?
3. Is `server-name` the same backend name StonyPerms uses?
4. Is the backend clock sane? Expiry and TTL use wall-clock time.
5. For Paper / Folia, is the node declared by a plugin or present literally in the
   snapshot?

## 7. Ports and network

| From | To | Port | Notes |
| --- | --- | --- | --- |
| Paper / Folia / Fabric / Quilt host | Gate host | 8737/tcp | loopback or tailnet/WireGuard |
| Backend | Gate | 25565/tcp | existing player traffic |

Do not open 8737 to the internet. If you must cross an untrusted network, set
`[http_api] tls_cert` / `tls_key` and use `https://`.
