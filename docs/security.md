# Security model

## Trust boundary

The StonyPerms HTTP API is an internal service-to-service control interface, not a public endpoint. Read access exposes resolved permission snapshots, group weights, metadata, prefixes, and user records; write access grants full mutating control over users, groups, tracks, reloads, and audit logs. Never expose port `8737` to the public internet.

The only routes that do not require a bearer token are:
- `GET /healthz` (minimal liveness check returning `{"status":"ok"}`)
- Embedded StonyPermsWeb static/SPA routes (`/`, `/editor`, `/verbose`, `/tree`, `/wiki`, `/wiki/*`, and static `.js`/`.css`/`.svg` assets)
- Unguessable token-addressed web session routes (`GET /v1/{editor,verbose,tree}/sessions/{token}` and `POST /v1/editor/sessions/{token}/save`, plus `OPTIONS` CORS preflight)

## Dual-Tier Authentication & Least Privilege

- **Separate Read and Write tiers:**
  - Read tokens (`STONYPERMS_API_TOKEN` / `[http_api] token_file` on Gate and Velocity; `STONYPERMS_TOKEN` / `bridge.token_file` or `bridge.token-file` on bridges) allow read queries, `/v1/check`, and `GET /v1/events` SSE only.
  - Write tokens (`STONYPERMS_API_WRITE_TOKEN` / `[http_api] write_token_file` on Gate and Velocity; `STONYPERMS_WRITE_TOKEN` / `bridge.write_token_file` or `bridge.write-token-file` on bridges) are opt-in and only accepted when `[http_api] write_enabled = true` on the hub.
- **No silent fallback & overlap rejection:**
  - Gate and Velocity fail closed if `[http_api] write_enabled = true` and the write token fails to load — writes are disabled rather than falling back to read tokens.
  - Both hubs reject any configuration where a read token also appears in the write token list.
  - A read-only token hitting a write route or `GET /v1/logs` fails with `403 insufficient_scope` (or `403 writes_disabled` when `[http_api] write_enabled = false`).
- **Backends remain least-privilege by default:** `bridge.write_enabled` (`bridge.write-enabled` on Paper) defaults to `false` across Paper / Folia (`config.yml`), Fabric / Quilt (`stonyperms.toml`), NeoForge (`stonyperms.toml`), and Velocity bridge mode (`config.toml`). Only backends that genuinely execute trusted console fulfillment or cross-server admin commands should hold a write token; gameplay backends should stay read-only (`write_enabled = false` with no write token on disk, and `write_token_file` is skipped when disabled) and rely on SSE for instant updates.

## Token Handling & Parsing

- Constant-time comparison (`crypto/subtle` on Gate, `MessageDigest.isEqual` via `HttpServerConfig.constantTimeEquals` on Java), minimum 16 characters, 32+ random hex characters (`openssl rand -hex 32`) recommended.
- Store token files with mode `0600` owned strictly by the service user. Never place tokens in git, URLs, logs, or error responses.
- **Bridge resolution precedence:**
  - Read: `STONYPERMS_TOKEN` env var -> `bridge.token_file` (`bridge.token-file` on Paper) -> inline `bridge.token`.
  - Write (resolved only when `bridge.write_enabled` / `bridge.write-enabled` is `true`): `STONYPERMS_WRITE_TOKEN` env var -> `bridge.write_token_file` (`bridge.write-token-file` on Paper) -> inline `bridge.write_token`.
- **Multi-line & secret-file handling:** All Java adapters (`PaperConfig`, `CanonicalAdapterConfig` for Fabric/Quilt and NeoForge, and `VelocityConfig`) parse bridge tokens with `HttpServerConfig.parseTokenLines(...)`, which strips trailing newlines (Docker/systemd secrets), skips blank lines and `#` comment lines, de-duplicates entries, and accepts up to 4 rotation tokens per tier. `StonyPermsClient` tries tokens in file order and retries with the next token after `401 Unauthorized`; the last token's response is surfaced when all are rejected. Proxy hubs (`stonyperms-gate` and Velocity `[http_api]`) use the same rotation limit.

## Network & Transport

- Default hub bind: `127.0.0.1:8737`. Non-loopback binds require `[http_api] allow_remote = true`.
- Remote backends should connect only over Tailscale/WireGuard with host firewall rules allowing backend IPs only, plus TLS (`[http_api] tls_cert` / `tls_key` or TLS-terminating reverse proxy) when crossing untrusted hops.
- Paper, Fabric/Quilt, NeoForge, and Velocity adapters log a warning on both startup and reload when configured for plain HTTP against a non-loopback host (loopback covers `localhost`, `127.0.0.0/8`, `::1`, and `[::1]`), disable redirects (`Redirect.NEVER`), and apply bounded timeouts (`connect_timeout_ms = 1500`, `request_timeout_ms = 2500`).

## Backend Command & Platform Isolation

- **Command permission nodes** (default `op`):
  - `stonyperms.admin` and `stonyperms.*` satisfy every command node.
  - `stonyperms.write` authorizes generic mutations and serves as a fallback for read commands.
  - Fine-grained nodes (`stonyperms.info`, `check`, `search`, `sync`, `log`, `verbose`, `tree`, `export`, `import`, `user`, `group`, `track`, `listgroups`, `listtracks`, `editor`, `applyedits`, `bulkupdate`, and related shortcut nodes) authorize only their matching commands or subtrees. Mutating routes still fail closed whenever `write.enabled: false`.
- **Fabric `applyToOps` (`true` default) & break-glass:**
  - When `applyToOps: false`, `FabricRuntime.isOpBypassed` defers `fabric-permissions-api` checks for server ops (`TriState.DEFAULT`) rather than enforcing StonyPerms grants/denials on ops.
  - Independently, Fabric `/stonyperms` retains console and `ops.json` (`playerList.isOp(...)`) break-glass access so admins can always inspect or reload a broken bridge.
  - Fabric `/stonyperms reload` requires `hasAdminPermission`; `/stonyperms reload remote` additionally requires `hasWritePermission` (both admin and write permission plus `write.enabled: true`).
- **Paper zero-shading plugin isolation:** `paper/build.gradle.kts` compiles against `VaultAPI` and `PlaceholderAPI` via `compileOnly` with `softdepend: [Vault, PlaceholderAPI]` in `plugin.yml`. Neither optional dependency JAR is shaded into the plugin artifact, avoiding classpath pollution and letting Paper isolate optional integrations cleanly.

## Abuse Controls, Idempotency & Auditability

- **Per-IP rate limiting on Gate:** Default `60/s` burst `120` for reads and `15/s` burst `30` for write/admin routes (`RemoteAddr`-based, ignoring `X-Forwarded-For`), returning `429 rate_limited` + `Retry-After: 1`.
- **Idempotency & conflict detection:** HTTP writes supporting `Idempotency-Key` verify a SHA-256 digest of canonicalized query parameters and raw JSON body, rejecting payload reuse mismatches with `409 idempotency_conflict`.
- **Fail-closed user resolution:** User mutation paths reject unknown usernames with `404 user_not_found`; offline UUID synthesis only occurs when explicitly requested via `POST /v1/users` with `"createOffline": true`.
- **Audit trail:** Gate records `X-StonyPerms-Actor` (defaults on `/stonyperms` to sender username / `"console"`, and on programmatic bridge API calls to `write.default-actor` or `paper:<server>` / `fabric:<server>`) in StonyPerms' audit log and SSE change events.

## Zero-Knowledge Ephemeral Paste Relay (`SP1E`)

When no proxy HTTP hub is exposed (standalone Paper/Folia, Fabric/Quilt, NeoForge, or Velocity with `[http_api].enabled = false`), StonyPerms can exchange short `/sp editor`, `/sp tree`, `/sp verbose paste`, and `/sp applyedits p1_...` payloads through an untrusted ephemeral paste relay without exposing plaintext permissions or allowing tampering (`spec/SPEC.md` §11, implemented in `PasteE2E` and `PasteRelayClient`).

- **Authenticated encryption (`AES-256-GCM` + AAD):** Payloads are gzip-compressed UTF-8 JSON sealed in an `SP1E` binary envelope: 6-byte header (`"SP1E"`, version `0x01`, purpose byte `0x01` `editor-session` / `0x02` `editor-apply` / `0x03` `tree-session` / `0x04` `verbose-session`), 96-bit random nonce, and `AES-256-GCM` ciphertext with a 128-bit authentication tag. The exact 6-byte header is passed as AAD, and callers verify magic, version, expected purpose, exact 32-byte key length, AEAD tag, and UTF-8 validity before accepting any data.
- **Fragment-only key isolation:** The 256-bit key (43 unpadded base64url chars) is kept strictly inside the browser URL `#fragment` (`#p={id}.{key}`, plus `&relay=<encoded>` only when using a custom relay origin). Browsers never send `#fragment` to web servers, and `PasteRelayClient` never sends or logs encryption keys — the relay stores opaque ciphertext only.
- **SSRF-safe relay fetching & no redirects:** `applyedits p1_{id}.{key}` fetches blobs **exclusively** from the server's locally configured `standalone.web_paste_url` (`standalone.web-paste-url` on Paper), never from any URL embedded in the command code. `PasteRelayClient` sets `HttpClient.Redirect.NEVER` (rejecting any `3xx` response), enforces a wall-clock deadline (`8s` default, `3s` delete) and bounded reads (`1 MiB` wire envelope cap, `16 KiB` upload response cap) before decryption, and issues a best-effort async `DELETE /v1/pastes/{id}` after applying a `0x02` (`editor-apply`) payload.
- **URL validation & opt-out:** The default relay is `https://stonyperms-paste.192015145.xyz`. Setting `web_paste_url` / `web-paste-url` to `""`, `"disabled"`, `"none"`, or `"off"` (or explicit YAML `null` on Paper) disables all external paste requests and forces inline `#data=sp1_...` links (up to 64 KiB). Non-empty URLs must use `https://` (or loopback `http://127.0.0.1`, `http://localhost`, `http://[::1]` for local testing) with no userinfo, query string, fragment, control characters, whitespace, or backslashes.
- **Self-hostable relay:** Operators who prefer not to use the default public relay can host their own instance implementing the `SP1E` HTTP contract (`GET /v1/health`, `POST /v1/pastes`, `GET /v1/pastes/{id}`, and purpose-restricted `DELETE /v1/pastes/{id}` for `0x02`) and point `standalone.web_paste_url` / `standalone.web-paste-url` at it.
