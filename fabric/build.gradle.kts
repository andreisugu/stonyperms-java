plugins {
    id("net.fabricmc.fabric-loom") version "1.20.2"
    java
}

val minecraftVersion = "26.4.1"
val loaderVersion = "0.20.1"
val fabricApiVersion = "0.170.1+26.4.1"

base {
    archivesName.set("stonyperms-java-fabric")
}

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    implementation("net.fabricmc:fabric-loader:$loaderVersion")
    implementation("net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    implementation("me.lucko:fabric-permissions-api:0.7.2")
    include("me.lucko:fabric-permissions-api:0.7.2")

    implementation(project(":core"))
    include(project(":core"))
    include("com.google.re2j:re2j:1.8")
    include("com.zaxxer:HikariCP:7.1.0")
    include("org.xerial:sqlite-jdbc:3.54.1.0")
    include("org.mariadb.jdbc:mariadb-java-client:4.0.0")
    include("org.postgresql:postgresql:42.7.14")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.24.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}

val fabricJar = tasks.named<org.gradle.api.tasks.bundling.Jar>("jar")

tasks.test {
    dependsOn(fabricJar)
    systemProperty("stonyperms.fabric.jar", fabricJar.get().archiveFile.get().asFile.absolutePath)
}
