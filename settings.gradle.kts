pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases")
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases")
        maven("https://repo.extendedclip.com/releases/")
        maven("https://jitpack.io")
    }
}

rootProject.name = "stonyperms-java"

include("core", "paper", "fabric", "neoforge", "velocity")
