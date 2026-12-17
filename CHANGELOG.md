# Changelog

All notable changes to `stonyperms-java`. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the version is the tag:
`0.4.0` on `v0.4.0`, `0.4.0-dev.N+g<sha>` after it. The three StonyPerms repositories are
released together, so a version here names the same release in
[`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate) and
[`stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin). See
[`docs/versioning.md`](docs/versioning.md).

Entries carry no dates: the tag is the release, and `git log` has the dates.

## [0.4.0]

History begins here. The earlier history of this repository was rewritten and no reliable
record of what came before survives, so nothing above this line is reconstructed, dated or
guessed at. Everything below comes from the commits in the tree that carries this entry, and
some of it had already shipped as `v0.1.0` and `v0.2.0` before the rewrite.

### Added

- Standalone mode: the Go-Java parity engine, JSON storage, and the conformance suite that
  keeps the two implementations honest.
- SQLite, MariaDB/MySQL and PostgreSQL storage backends for standalone mode, alongside the JSON
  store.
- Permission engine second pass: shorthand and regex nodes, search, bulkupdate, tracks, and
  PlaceholderAPI support.
- Backend catalog sync, rich contexts, and config migration.
- Dynamic display names, teams and chat formatting driven by StonyPerms.
- The network nickname is rendered from StonyPerms meta.
- Fabric answers Permission API v1 identifier checks, resolves those checks from cached
  snapshots before a player joins, and resends the command tree when a snapshot arrives after
  the join.
- Releases publish one jar per module, and a rolling nightly is built from `main`.

### Changed

- The version is derived from git in `build.gradle.kts` and set as `project.version`, which the
  jar names, `plugin.yml` and `fabric.mod.json` all read. There is no `VERSION` file any more,
  and no `-PreleaseVersion` to override it.
- The project is named `stonyperms-java`.
- Nightly assets are pruned when they go stale, and their file names carry the version they
  were built from.

### Removed

- The `/spb` command is gone; `/stonyperms` replaces it.

### Fixed

- Fabric reports world contexts as dimension identifiers, so a `world`-conditioned node matches
  in the server's terms rather than in the level folder's.
- The backend catalog is repushed after an SSE reconnect, instead of staying stale until the
  next restart.
