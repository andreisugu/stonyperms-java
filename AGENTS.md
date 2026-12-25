# StonyPerms Family — Agent & Maintainer Guide (`stonyperms-java`)

`stonyperms-java` is the Java 25 multi-module repository (`core`, `paper`, `fabric`, `neoforge`, `velocity`).
`core` holds the platform-free engine, storage backends (JSON, SQLite, MySQL/MariaDB, PostgreSQL),
HTTP/SSE bridge client, `/stonyperms` command tree, and the Gate-compatible HTTP/SSE/Web UI server
(`dev.stonyperms.core.server`). It ships in lockstep with two sibling repositories expected next to
this checkout:

- `../stonyperms-gate` — Go 1.26 Gate proxy plugin, canonical `spec/`, canonical `web/` UI, HTTP/SSE API reference
- `../stonyperms-java` — this repository (`core`, `paper`, `fabric`, `neoforge`, `velocity`)
- `../stonyperms-pumpkin` — Rust WASM component (`stonyperms-core`, `stonyperms-pumpkin`) for PumpkinMC

## Family Parity Invariant

All three repositories form one product family and MUST maintain **feature, behavioral, and
contract parity** — never add a capability, bug fix, or protocol change to one member and leave the
others silently behind:

- **Hub parity (`stonyperms-gate` ↔ `stonyperms-java` Velocity):** Both proxy hubs must implement
  the same `/v1/*` routes, status codes, error codes, auth tiers, rate limiting, `Idempotency-Key`
  semantics, `GET /v1/events` SSE frames, live-save web sessions, storage backends, and `/sp`
  commands.
- **Adapter & engine parity (`Gate`, `Velocity`, `Paper`, `Fabric`, `NeoForge`, `Pumpkin`):** All engines must
  agree on permission evaluation, wildcards, `r=` regex, contexts, expiry, inheritance weights,
  tracks, affixes/meta, and audit logging as specified in `spec/`. Platform-specific limitations
  (e.g. Bukkit permission materialization, WASM host constraints) must be documented explicitly
  rather than diverging silently.
- **Governance parity:** Keep `AGENTS.md`, `docs/updater-playbook.md`, and `scripts/check-family-parity.sh` aligned across all
  three repositories whenever shared rules or surfaces change.

## Autonomous Upstream Updates

Whenever handling `upstream-release` GitHub issues or bumping Minecraft, proxy, server, loader, or
dependency versions, **read and follow [`docs/updater-playbook.md`](docs/updater-playbook.md)
end-to-end** before editing code. It defines the intake triage rules, canonical pin map,
per-platform upgrade recipes, zero-human-testing verification pyramid (static, live headless
server, protocol bot, 25-bot concurrency/chaos, third-party interop), issue closure rules, and the
living pitfall registry (which you must update across all three repos whenever a new lesson is
discovered).

## Mandatory Cross-Repo Co-Change Matrix

Whenever you touch any shared surface, update all affected modules and sibling repositories together:

| If you change | You MUST also update | Verification |
| :--- | :--- | :--- |
| **Web UI (`velocity/src/main/resources/stonyperms-web/`)** | **Never edit bundled web files directly.** Edit the canonical copy in `../stonyperms-gate/web/`, then run `./scripts/sync-web-assets.sh` here to mirror and regenerate `SHA256SUMS`. If adding a static asset, also update `StonyPermsHttpServer.WEB_STATIC_ASSETS`, `scripts/sync-web-assets.sh` (`ASSETS`), `../stonyperms-gate/web/embed.go`, and `../stonyperms-gate/api/web.go`. | `./scripts/sync-web-assets.sh --check-upstream` and `./gradlew :velocity:test` |
| **HTTP / SSE / Web Session server (`core/src/main/java/dev/stonyperms/core/server/`) or client (`StonyPermsClient`, `StonyPermsEventStream`)** | Keep exact wire parity with `../stonyperms-gate/api/` and `../stonyperms-pumpkin/crates/stonyperms-pumpkin/`. Update `StonyPermsHttpServerTest` for every route, header, error code, or DTO change. | `./gradlew :core:test :velocity:test` + `go test -race -count=1 ./...` in `../stonyperms-gate` |
| **Engine / Storage / Spec (`core/src/main/java/dev/stonyperms/core/local/`)** | Canonical spec lives in `../stonyperms-gate/spec/`. Update `../stonyperms-gate/spec/` first, mirror into `core/src/test/resources/spec/` (with `SHA256SUMS`) and `../stonyperms-pumpkin/spec/` (`./scripts/sync-spec.sh`), and keep all three engines passing conformance. | `(cd core/src/test/resources/spec && sha256sum -c SHA256SUMS)` + `./gradlew :core:test` |
| **Minecraft / Paper / Fabric / NeoForge / Velocity dependency versions** | Update build scripts (`paper/build.gradle.kts`, `fabric/build.gradle.kts`, `neoforge/build.gradle.kts`, `velocity/build.gradle.kts`), `README.md`, `docs/install.md`, `docs/limitations.md`, `docs/storefront/` (`./scripts/generate-storefronts.sh`), and `../stonyperms-gate/web/{app.js,wiki-data.js}` (then run `./scripts/sync-web-assets.sh`). Also check `../stonyperms-gate/go.mod` and `../stonyperms-pumpkin/Cargo.toml` for upstream updates. | `./scripts/generate-storefronts.sh --check` and `./gradlew clean build check` |
| **StoreFront descriptions (`docs/storefront/`)** | **Never hand-edit generated files in `docs/storefront/`.** Edit `scripts/generate-storefronts.sh` (or Gradle build pins) and run `./scripts/generate-storefronts.sh`. Keep `velocity.md`, `paper.md`, `fabric.md`, and `neoforge.md` aligned with `../stonyperms-gate` and `../stonyperms-pumpkin`. | `./scripts/generate-storefronts.sh --check` and `./scripts/check-family-parity.sh` |
| **Modules / Platforms (`settings.gradle.kts`)** | Ensure the module produces one `<archivesName>-<version>.jar` for `scripts/collect-release-assets.sh`, and update `scripts/write-release-body.sh`, `README.md`, `CONTRIBUTING.md`, `docs/install.md`, `docs/architecture.md`, `docs/adding-a-platform.md`, and `../stonyperms-gate/web/{app.js,wiki-data.js}` (+ `./scripts/sync-web-assets.sh`). | `./scripts/collect-release-assets.sh "$(./scripts/git-version.sh)" dist` |
| **Versioned release (`vX.Y.Z`)** | Tag all three repositories together (`stonyperms-gate`, `stonyperms-java`, `stonyperms-pumpkin`). Versions derive from git tags (`build.gradle.kts` / `./scripts/git-version.sh`). | `./scripts/check-release-parity.sh --local vX.Y.Z` before pushing, `./scripts/check-release-parity.sh vX.Y.Z` after |
| **`AGENTS.md`, `docs/updater-playbook.md`, or `scripts/check-family-parity.sh`** | Update all three repositories together (`docs/updater-playbook.md` and `scripts/check-family-parity.sh` must stay byte-for-byte identical). | `./scripts/check-family-parity.sh` |

## Hard Rules

- **Keep `core` strictly platform-free:** zero Bukkit, Paper, Fabric, NeoForge, Minecraft, or Velocity imports in `core/src/main`.
- **Never add commit trailers** (`Co-Authored-By`, `Generated by`, `Signed-off-by`, etc.) in any repository.
- **Never commit secrets or bearer tokens** or hand-edit `CHANGELOG.md`.
- **Run `shellcheck scripts/*.sh`** whenever editing shell scripts.

## Local Verification (run before pushing)

```bash
./scripts/git-version.sh
(cd core/src/test/resources/spec && sha256sum -c SHA256SUMS)
./scripts/sync-web-assets.sh --check
./scripts/generate-storefronts.sh --check
./gradlew build check
./scripts/collect-release-assets.sh "$(./scripts/git-version.sh)" dist
./scripts/check-family-parity.sh
```

When `../stonyperms-gate` is present locally, prefer `./scripts/sync-web-assets.sh --check-upstream`.
For real headless server verification (Velocity 4.4 + Paper + Fabric + NeoForge 26.4.1), run `./scripts/live-smoke.sh all`.
