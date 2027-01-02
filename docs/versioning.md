# Versioning

`stonyperms-java`, `stonyperms-gate` and `stonyperms-pumpkin` ship as one family: one release
names the same version in all three repositories. The tag is that number, and nothing else is:
no `VERSION` file, no Gradle property to edit, no copy that can fall out of step. The current
release is the tag `v0.4.0`.

## The tag is the source of truth

Every build asks git what it is:

| Checkout | Version |
| :--- | :--- |
| exactly on a tag `v0.4.0` | `0.4.0` |
| 3 commits after `v0.4.0` | `0.4.0-dev.3+gabc1234` |
| no reachable tag at all | `0.0.0-dev+gabc1234` |
| any of the above with uncommitted changes | `…-dirty` |

`abc1234` is `git rev-parse --short=7 HEAD`, the leading `v` of the tag is dropped, and the
`-dev.N` form is real semver: `dev.N` is the prerelease field and `+g<sha>` is build metadata.
The last row is the honest answer for a working copy — a tree with changes to tracked files is
not the tagged code, so it does not claim to be. Untracked files do not count.

[`build.gradle.kts`](../build.gradle.kts) implements exactly that, at configuration time, and
sets it as `project.version` for every subproject. Everything follows from there:

| Consumer | How it follows the derived version |
| :--- | :--- |
| Jar names | `paper/build/libs/stonyperms-java-paper-<version>.jar`, and the same for `fabric` and `core` |
| `paper`'s `plugin.yml` | the `version` field, expanded from `project.version` at build time |
| `fabric`'s `fabric.mod.json` | the `version` field, expanded the same way |
| Release assets | [`scripts/collect-release-assets.sh`](../scripts/collect-release-assets.sh) renames `<module>/build/libs/<module>-<version>.jar` to `stonyperms-java-<module>-<version>.jar` |

There is no override property. A build is named after the commit it was made from, and
`-PreleaseVersion=…` no longer exists to name it after something else: a second way to write
the number down is exactly what this replaced.

Outside a git checkout — a source tarball, an unpacked archive with no `.git` — there is
nothing to ask, and the build falls back to `0.0.0-dev`. A shallow clone cannot answer either,
because `git describe` needs the tags and the history behind `HEAD`; workflows therefore check
out with `fetch-depth: 0`, and [`scripts/git-version.sh`](../scripts/git-version.sh) reports a
shallow clone as an error rather than as an untagged build.

`scripts/git-version.sh` is the same file in all three repositories, implements the table
above, and is what CI prints and validates. Gate's `version.go` and Pumpkin's `build.rs`
follow the same rules.

## Why Gate's number is different, and why ours is not

`stonyperms-gate` cannot be stamped with `-ldflags`, because it is a library compiled into
someone else's proxy; it reports the version the consumer pinned, read at runtime from the
build's own metadata. Its [docs](https://github.com/andreisugu/stonyperms-gate/blob/main/docs/versioning.md)
explain that. This repository and Pumpkin produce files, so the build can name itself, and
both derive the name from git the same way.

## What replaced checking the three `VERSION` files

Agreement used to be a file comparison. A file comparison can only be maintained by editing
three files per release, and it enforced nothing at the moment that matters. Two checks
replace it:

1. **The `version` job in [`.github/workflows/ci.yml`](../.github/workflows/ci.yml)** derives
   the version, prints it, and validates it against the version grammar on every push to
   `main`, every pull request and every `v*` tag. On a tag build it additionally asserts that
   the derived version *is* the tag's version, so a tag and the number its build reports
   cannot disagree. [`release.yml`](../.github/workflows/release.yml) makes the same assertion
   before it builds and publishes.
2. **[`scripts/check-release-parity.sh`](../scripts/check-release-parity.sh) `<tag>`** asks the
   GitHub API whether all three repositories carry that tag, and names the ones that do not.
   `--local` does the same against the sibling checkouts, without a network. This is the
   family check now, and it runs when the answer is meaningful: after the three tags are
   pushed, not from inside one repository's release workflow, because the three pushes are
   sequential and the first would fail waiting for the other two.

A tag build that would be published under a number its build does not report now fails in the
`version` job and again in the release workflow, instead of being mentioned as a warning.

## Releasing

Every versioned tag must include a curated description committed at `docs/releases/vX.Y.Z.md`
with the exact heading `` ## Highlights in `vX.Y.Z` `` and at least one `###` subsection
containing a bulleted highlight (`-`, `*`, or `+` marker). The release script and workflow fail
before publishing when it is missing or malformed; commit-only notes are not accepted.

Minimal valid example:

```markdown
## Highlights in `vX.Y.Z`

### Fixes
- Describe the user-visible change here.
```

The version is not bumped; it is tagged, in all three repositories, identically:

```bash
# in each of stonyperms-java, stonyperms-pumpkin, stonyperms-gate
git tag -a v0.4.0 -m 'StonyPerms v0.4.0'
git push origin v0.4.0
```

Then verify the family agrees:

```bash
scripts/check-release-parity.sh --local v0.4.0   # before the pushes, from any of the three
scripts/check-release-parity.sh v0.4.0           # after them, against GitHub
```

A missing tag exits non-zero and names the repository. An unreachable GitHub API is skipped
with exit 0, so an offline workstation is not a failed release. Nothing is committed to change
the version, so there is no window in which two repositories announce `0.4.0` and the third
still says `0.3.0`.

## Releases

Two channels publish from this repository, and the tag decides which one:

| Channel | Tag | Title | Assets |
| :--- | :--- | :--- | :--- |
| Versioned | `v0.4.0` | `StonyPerms Java v0.4.0` | one jar per Gradle module, plus `SHA256SUMS` |
| Nightly | `nightly` | `StonyPerms Java nightly` | the same jars from the tip of `main`, plus `SHA256SUMS` |

The family's third repository, `stonyperms-gate`, publishes a release with no asset at all, because
it is a Go plugin that is compiled into Gate rather than installed as a file; its
[`docs/versioning.md`](https://github.com/andreisugu/stonyperms-gate/blob/main/docs/versioning.md)
explains why.

### The jars are not interchangeable

Every module in `settings.gradle.kts` produces a jar, and the release publishes all of them
under one version. That is convenient for the build and dangerous for a reader, so the
versioned release body says it outright: `core` is the **library** the platform jars bundle —
the code they share, on their classpath — and it is not what an operator installs. An operator
installs `paper` on a Paper server or `fabric` on a Fabric server. Downloading `core` on its
own leaves a server with nothing to load.

### Cutting a versioned release

```bash
git tag -a v0.4.0 -m 'StonyPerms v0.4.0'
git push origin v0.4.0
```

[`release.yml`](../.github/workflows/release.yml) asserts the tag against the derived version,
verifies the mirrored spec checksums, runs `./gradlew clean build`, collects the jars, and
publishes the release. There is no `-PreleaseVersion` to pass: the jars are named after the
tag because the build reads the tag. Re-running the workflow on the same tag replaces the
assets and the notes instead of failing on the release the previous run published.

### One jar per module, not a list of modules

The release is module-generic: [`scripts/collect-release-assets.sh`](../scripts/collect-release-assets.sh)
asks the build for its module list (`./gradlew -q projects`) and requires every module to have
produced exactly one jar named `<module>/build/libs/*-<version>.jar`. A module that produces none,
or more than one, stops the collection, so a platform module added to `settings.gradle.kts` cannot
be merged and then silently ship without its jar. The same script runs on every pull request,
through the `build` job in `ci.yml`, which is where such a mistake is cheap to catch.

Assets are renamed on the way out: `core/build/libs/core-0.4.0.jar` is published as
`stonyperms-java-core-0.4.0.jar`, because `core-0.4.0.jar` does not say whose it is.

### The rolling nightly

The `nightly` job in [`ci.yml`](../.github/workflows/ci.yml) runs on every green `main` build and
publishes a prerelease from the artifact the `build` job uploaded, so the jars it ships are the
ones that job just tested. It needs `build` and `version`, so a nightly only appears while the
three repositories agree on one number. Its tag is a rolling name, so it has no compare link;
only the versioned releases carry one. The mechanism is the same one
[`stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin) uses:

- `gh release view nightly` decides create-or-update, and only "not found" counts as absent; any
  other failure is reported as itself rather than as a missing release;
- the moving tag is moved through the Git refs API (`PATCH .../git/refs/tags/nightly` with
  `force=true`), because a release's `target_commitish` is documented as unused once the tag
  exists, so `--target` alone leaves the tag on the first commit ever published; the ref is read
  back afterwards and the job fails if the tag does not name the run's commit;
- assets are uploaded with `--clobber` before the body is rewritten, so a failed upload cannot
  leave a body describing bytes that are not attached;
- `--prerelease --latest=false` keeps the nightly out of the "Latest release" slot, which the
  versioned tag owns.

### What a release body carries

Both channels describe themselves the same way, in all three repositories: the commit and its
subject, the build time in UTC, a link to the workflow run, and a table of assets with their
SHA-256 digests. [`scripts/write-release-body.sh`](../scripts/write-release-body.sh) writes it for
both channels, so they cannot drift apart. A versioned body also ends with a **Full changelog**
link to the compare view between the previous tag and this one, which is the change history
`--generate-notes` used to supply; a first release has no previous tag and the line is omitted
rather than left empty. The subject is read as JSON with `jq` and printed as an argument, never
interpolated into a shell, and a `|` in it is escaped so the table survives.

## Two numbers that are not this one

The **spec schema** (`spec/SPEC.md`, `schemaVersion = 1`, mirrored in
`core/src/test/resources/spec/`), Gate's **config schema** (`CurrentConfigVersion`, `5`,
in `stonyperms.toml`), and Java adapter **config schema** (`config_version = 3` in
Fabric/Quilt/NeoForge `stonyperms.toml`) are data-contract versions. They move when the
wire format or the config file changes, on their own schedule, and no build or check
compares them with the product version. A `0.4.0` release still speaks schema `1`.
