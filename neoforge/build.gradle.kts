plugins {
    id("net.neoforged.moddev") version "2.0.151"
    java
}

val minecraftVersion = "26.4.1"
val neoForgeVersion = "26.4.1.5-beta"

base {
    archivesName.set("stonyperms-java-neoforge")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

neoForge {
    version = neoForgeVersion

    mods {
        create("stonyperms") {
            sourceSet(sourceSets.main.get())
        }
    }

    addModdingDependenciesTo(sourceSets.test.get())
}

dependencies {
    jarJar(implementation(project(":core"))!!)
    jarJar(implementation("com.google.re2j:re2j:1.8")!!)
    jarJar(implementation("com.zaxxer:HikariCP:7.1.0") {
        exclude(group = "org.slf4j")
    })
    jarJar(implementation("org.xerial:sqlite-jdbc:3.54.1.0")!!)
    jarJar(implementation("org.mariadb.jdbc:mariadb-java-client:4.0.0") {
        exclude(group = "org.slf4j")
    })
    jarJar(implementation("org.postgresql:postgresql:42.7.14")!!)

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.24.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    val mcParts = minecraftVersion.split(".")
    val minecraftNextMinor = "${mcParts[0]}.${mcParts[1].toInt() + 1}"
    val props = mapOf(
        "version" to project.version.toString(),
        "minecraftVersion" to minecraftVersion,
        "minecraftNextMinor" to minecraftNextMinor,
        "neoForgeVersion" to neoForgeVersion
    )
    inputs.properties(props)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand(props)
    }
}
