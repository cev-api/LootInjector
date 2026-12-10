pluginManagement {
    val fabricLoomVersion = providers.gradleProperty("fabric_loom_version").get()

    plugins {
        id("net.fabricmc.fabric-loom") version fabricLoomVersion
    }

    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/")
        maven("https://repo.papermc.io/repository/maven-public/")
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://maven.fabricmc.net/")
    }
}

rootProject.name = "LootInjector"
include("common", "paper", "fabric")
