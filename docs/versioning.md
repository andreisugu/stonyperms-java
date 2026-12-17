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
