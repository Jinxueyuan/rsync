// Repository order is a deliberate trade-off, not an oversight:
// the Aliyun mirrors come first because the maintainer's local network
// cannot reliably reach the official repositories, and reordering to
// official-first would break/slow local builds there. The cost is
// supply-chain surface: artifacts are trusted from the mirror first.
// Official repositories remain as fallbacks. If the build environment
// changes (e.g. CI-only or a network that reaches Maven Central/Google
// directly), prefer google()/mavenCentral()/gradlePluginPortal() first
// and consider Gradle dependency verification metadata either way.
pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven {
            url = uri("https://repo1.maven.org/maven2/")
            content { includeGroupByRegex("io[.]ktor.*") }
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
    }
}

rootProject.name = "rsync"
include(":shared")
include(":composeApp")
