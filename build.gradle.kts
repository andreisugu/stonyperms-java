// The version comes from VERSION at the repository root: one number shared with
// gate-stonyperms and stonyperms-pumpkin, so a jar is named after the version the other two
// release. release.yml still passes -PreleaseVersion to name a tagged build after its tag.
// See docs/versioning.md.
val releaseVersion = providers.gradleProperty("releaseVersion")
    .orElse(providers.fileContents(layout.projectDirectory.file("VERSION")).asText.map { it.trim() })
    .get()

allprojects {
    group = "dev.stonyperms"
    version = releaseVersion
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
