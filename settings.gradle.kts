// Repository order depends on where the build runs:
// - Locally the Aliyun mirrors come first because the maintainer's network
//   cannot reliably reach the official repositories.
// - In CI (GitHub-hosted runners) the official repositories come first:
//   resolving hundreds of artifacts through a cross-Pacific mirror first
//   (with inevitable 404 fall-through between mirror repositories) is slow
//   and fragile there, and a transport error against the first repository
//   can fail resolution instead of falling through.
// The other set remains as fallback in both cases. Consider Gradle
// dependency verification metadata either way.
pluginManagement {
    repositories {
        if (System.getenv("CI")?.equals("true", ignoreCase = true) == true) {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        if (System.getenv("CI")?.equals("true", ignoreCase = true) != true) {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        if (System.getenv("CI")?.equals("true", ignoreCase = true) == true) {
            google()
            mavenCentral()
        } else {
            // Locally Ktor is fetched straight from Maven Central's repo1
            // host; in CI mavenCentral() above already covers it, and a
            // direct repo1 entry only adds shared-IP rate-limit exposure.
            maven {
                url = uri("https://repo1.maven.org/maven2/")
                content { includeGroupByRegex("io[.]ktor.*") }
            }
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        if (System.getenv("CI")?.equals("true", ignoreCase = true) != true) {
            google()
            mavenCentral()
        }
    }
}

rootProject.name = "rsync"
include(":shared")
include(":composeApp")
