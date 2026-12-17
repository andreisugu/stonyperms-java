# Versioning

`stonyperms-java`, `gate-stonyperms` and `stonyperms-pumpkin` ship as one family: one
release names the same version in all three repositories. The current version is `0.4.0`.

## `VERSION` is the source of truth

[`VERSION`](../VERSION) at the repository root holds the version and nothing else — no
prefix, no comment, one trailing newline. Everything that needs the number follows it:

| Consumer | How it follows `VERSION` |
| :--- | :--- |
| This build | the `releaseVersion` Gradle property in [`build.gradle.kts`](../build.gradle.kts), which defaults to the file and sets `project.version` for every subproject, so the jars, `plugin.yml`, and `fabric.mod.json` all carry it |
| Gate | `Version` in its `version.go`, which its own test keeps equal to its file |
| Pumpkin | `[workspace.package].version` in its `Cargo.toml`, which its own test keeps equal to its file |

`-PreleaseVersion=<number>` still overrides the default: `release.yml` passes the tag being
released so a tagged build is named after the tag, and a one-off build can be named anything
it likes. The default is the file, so an untagged `./gradlew build` carries the same number
the other two projects release.

## Two numbers that are not this one

The **spec schema** (`spec/SPEC.md`, `schemaVersion = 1`, mirrored in
`core/src/test/resources/spec/`) and Gate's **config schema** (`CurrentConfigVersion`, `4`,
in `stonyperms.toml`) are data-contract versions. They move when the wire format or the
config file changes, on their own schedule, and no build or check compares them with
`VERSION`. A `0.4.0` release still speaks schema `1`.

## Bumping

1. Edit `VERSION` in **all three** repositories in the same change set, to the same number.
2. Update the copies each build keeps: nothing here (the Gradle default is the file),
   `Version` in Gate's `version.go`, and the workspace version in Pumpkin's `Cargo.toml`.
3. Run the checker from this checkout:

   ```bash
   scripts/check-version.sh --local   # the three checkouts side by side, before pushing
   scripts/check-version.sh           # GitHub main, which is what CI runs
   ```

Remote mode reads `https://raw.githubusercontent.com/andreisugu/<repository>/main/VERSION`,
so until the bump is merged and pushed in all three it reports `not published yet` rather
than a mismatch. That is deliberate: a half-pushed bump and a wrong number are different
problems, and the script names them differently.

Both modes print all three versions and name every repository that disagrees; the `version`
job in `.github/workflows/ci.yml` runs remote mode, needs no sibling checkout and no JDK, and
fails the build while the three are apart. Cut the release tag (`v0.4.0`) only once the three
agree on `main`.

## Releases

Two channels publish from this repository, and the tag decides which one:

| Channel | Tag | Title | Assets |
| :--- | :--- | :--- | :--- |
| Versioned | `v0.4.0` | `StonyPerms Java v0.4.0` | one jar per Gradle module, plus `SHA256SUMS` |
| Nightly | `nightly` | `StonyPerms Java nightly` | the same jars from the tip of `main`, plus `SHA256SUMS` |

The family's third repository, `gate-stonyperms`, publishes a release with no asset at all, because
it is a Go plugin that is compiled into Gate rather than installed as a file; its
[`docs/versioning.md`](https://github.com/andreisugu/gate-stonyperms/blob/main/docs/versioning.md)
explains why.

### Cutting a versioned release

```bash
git tag -a v0.4.0 -m 'StonyPerms v0.4.0'
git push origin v0.4.0
```

[`release.yml`](../.github/workflows/release.yml) resolves the version from the tag (warning if
`VERSION` disagrees), verifies the mirrored spec checksums, runs `./gradlew clean build
-PreleaseVersion=<tag>`, collects the jars, and publishes the release. Re-running it on the same tag
replaces the assets and the notes instead of failing on the release the previous run published.

### One jar per module, not a list of modules

The release is module-generic: [`scripts/collect-release-assets.sh`](../scripts/collect-release-assets.sh)
asks the build for its module list (`./gradlew -q projects`) and requires every module to have
produced exactly one jar named `<module>/build/libs/*-<version>.jar`. A module that produces none,
or more than one, stops the collection, so a platform module added to `settings.gradle.kts`
cannot be merged and then silently ship without its jar. The same script runs on every pull
request, through the `build` job in `ci.yml`, which is where such a mistake is cheap to catch.

Assets are renamed on the way out: `core/build/libs/core-0.4.0.jar` is published as
`stonyperms-java-core-0.4.0.jar`, because `core-0.4.0.jar` does not say whose it is. The `core`
jar is included along with the platform jars - it is public API for anyone building on this
library, and the collection has no reason to keep a list of exceptions.

### The rolling nightly

The `nightly` job in [`ci.yml`](../.github/workflows/ci.yml) runs on every green `main` build and
publishes a prerelease from the artifact the `build` job uploaded, so the jars it ships are the
ones that job just tested. It needs `build` and `version`, so a nightly only appears while the
three repositories agree on one number. The mechanism is the same one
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
both channels, so they cannot drift apart. The subject is read as JSON with `jq` and printed as an
argument, never interpolated into a shell, and a `|` in it is escaped so the table survives.
