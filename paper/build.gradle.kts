plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

base {
    archivesName.set("stonyperms-java-paper")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

// Paper publishes no stable 26.4.1 yet: the newest 26.4.1 artifact on repo.papermc.io is a beta build.
// It is pinned on purpose so the Paper adapter tracks the same Minecraft line
// as the Fabric and Gate halves of the suite. What that means for an operator is spelled out
// in docs/limitations.md.
val paperApiVersion = "26.4.1.build.90-beta"
val placeholderApiVersion = "2.12.3"

dependencies {
    implementation(project(":core"))
    implementation("com.google.code.gson:gson:2.15.0")
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    compileOnly("me.clip:placeholderapi:$placeholderApiVersion")
    compileOnly("com.github.MilkBowl:VaultAPI:1.7.1") {
        exclude(group = "org.bukkit", module = "bukkit")
    }

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.24.0")
    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation("me.clip:placeholderapi:$placeholderApiVersion")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7.1") {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.shadowJar {
    archiveClassifier.set("")
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    exclude("org/slf4j/**")
    exclude("fabric.mod.json")
    relocate("com.google.re2j", "dev.stonyperms.shaded.re2j")
    relocate("com.zaxxer.hikari", "dev.stonyperms.shaded.hikari")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.jar {
    enabled = false
}
