// The version comes from git, not from a file: the tag a build sits on names it, and a build
// some commits after a tag names both. Gradle cannot derive that, so this script asks git
// itself, with the same rules as scripts/git-version.sh and the other two repositories:
//
//   exactly on a tag v0.4.0   0.4.0
//   three commits after it    0.4.0-dev.3+gabc1234
//   no reachable tag          0.0.0-dev+gabc1234
//   uncommitted changes       ...-dirty
//
// See docs/versioning.md.

/** Runs git and returns its trimmed stdout, or null when git is missing or the command fails. */
fun git(vararg args: String): String? {
    val executed = providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }
    if (executed.result.get().exitValue != 0) return null
    return executed.standardOutput.asText.get().trim()
}

val derivedVersion: String = run {
    // No git at all - a source tarball, a container image without .git - leaves nothing to ask.
    val shortSha = git("rev-parse", "--short=7", "HEAD") ?: return@run "0.0.0-dev"
    val dirty = if (git("status", "--porcelain", "--untracked-files=no").isNullOrEmpty()) "" else "-dirty"
    val tag = git("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*")
        ?: return@run "0.0.0-dev+g$shortSha$dirty"
    val base = tag.removePrefix("v")
    // `--exact-match` answers only when HEAD is the tag itself, which is the release case.
    if (git("describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", "--exact-match") == tag) {
        base + dirty
    } else {
        val commits = git("rev-list", "--count", "$tag..HEAD") ?: "0"
        "$base-dev.$commits+g$shortSha$dirty"
    }
}

allprojects {
    group = "dev.stonyperms"
    version = derivedVersion
}

subprojects {
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
