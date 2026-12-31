import java.util.Properties

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    id("com.android.application")
    id("org.jetbrains.compose")
}

val keyProperties = Properties()
val keyPropertiesFile = rootProject.file("key.properties")
if (keyPropertiesFile.exists()) {
    keyPropertiesFile.inputStream().use { keyProperties.load(it) }
}

fun signingValue(envName: String, propertyName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: keyProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseStorePath = signingValue("ANDROID_KEYSTORE_PATH", "storeFile")
val releaseStorePassword = signingValue("ANDROID_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("ANDROID_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("ANDROID_KEY_PASSWORD", "keyPassword")
val hasReleaseSigning = listOf(
    releaseStorePath,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

// Names only (never values) of the missing release-signing inputs, for error
// messages. A partially configured signing setup counts as not configured.
val missingReleaseSigning = listOfNotNull(
    if (releaseStorePath.isNullOrBlank()) "ANDROID_KEYSTORE_PATH (or key.properties: storeFile)" else null,
    if (releaseStorePassword.isNullOrBlank()) "ANDROID_KEYSTORE_PASSWORD (or key.properties: storePassword)" else null,
    if (releaseKeyAlias.isNullOrBlank()) "ANDROID_KEY_ALIAS (or key.properties: keyAlias)" else null,
    if (releaseKeyPassword.isNullOrBlank()) "ANDROID_KEY_PASSWORD (or key.properties: keyPassword)" else null
)
val releaseStoreFile = releaseStorePath?.takeIf { it.isNotBlank() }?.let { rootProject.file(it) }

// Explicit opt-in for local trial builds only: -PallowDebugSignedRelease=true
// signs the release build with the debug key. Default off; never set this in
// CI or for anything that will be distributed.
val allowDebugSignedRelease =
    findProperty("allowDebugSignedRelease")?.toString()?.toBoolean() == true
if (allowDebugSignedRelease && !hasReleaseSigning) {
    logger.warn(
        "WARNING: -PallowDebugSignedRelease=true is set and no release signing " +
            "is configured, so the release build will be signed with the DEBUG " +
            "key. Do not distribute this APK."
    )
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":shared"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.animation)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.ui)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            }
        }
        val androidMain by getting {
            dependencies {
                implementation("androidx.activity:activity-compose:1.10.1")
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

android {
    namespace = "com.rsync.app"
    compileSdk = 36
    // The lint toolchain resolves kotlin-stdlib 2.4.21 whose metadata version is
    // newer than the project compiler understands; skip vital checks in release.
    lint {
        checkReleaseBuilds = false
    }

    defaultConfig {
        applicationId = "com.rsync.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        getByName("release") {
            // Fail closed: never silently fall back to the debug key. Without
            // release signing (and without the explicit local-trial opt-in)
            // the signing config is left unset and verifyReleaseSigning
            // fails assembleRelease/bundleRelease before packaging; even if
            // that check were skipped with -x, the result would be an
            // unsigned APK, not a debug-signed one masquerading as release.
            when {
                hasReleaseSigning -> signingConfig = signingConfigs.getByName("release")
                allowDebugSignedRelease -> signingConfig = signingConfigs.getByName("debug")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

// Guards release packaging only: debug builds, unit tests, IDE sync and the
// desktop distributable are unaffected. Wired as a dependency of the Android
// release assemble/bundle/package tasks below, so it runs before packaging.
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Fails the Android release build unless release signing is " +
        "configured (or debug signing was explicitly opted into for local trials)."
    doLast {
        when {
            hasReleaseSigning -> {
                if (releaseStoreFile == null || !releaseStoreFile.isFile) {
                    throw GradleException(
                        "Release signing is configured but the keystore file " +
                            "does not exist: ${releaseStoreFile?.absolutePath}. " +
                            "Check ANDROID_KEYSTORE_PATH / key.properties storeFile."
                    )
                }
            }
            allowDebugSignedRelease -> {
                println(
                    "WARNING: building a DEBUG-signed release APK because " +
                        "-PallowDebugSignedRelease=true was passed. " +
                        "Do not distribute this APK."
                )
            }
            else -> throw GradleException(
                "Refusing to build an Android release APK without release " +
                    "signing (it would otherwise fall back to the debug key). " +
                    "Missing: ${missingReleaseSigning.joinToString(", ")}. " +
                    "Configure them via environment variables or key.properties " +
                    "(see key.properties.example), or pass " +
                    "-PallowDebugSignedRelease=true for a local trial build " +
                    "signed with the debug key."
            )
        }
    }
}
tasks.matching {
    it.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "installRelease")
}.configureEach {
    dependsOn(verifyReleaseSigning)
}

compose.desktop {
    application {
        mainClass = "com.rsync.app.MainKt"
        buildTypes.release.proguard {
            configurationFiles.from(rootProject.file("compose-desktop.pro"))
        }
        nativeDistributions {
            targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi)
            packageName = "rsync"
            packageVersion = "1.0.0"
            windows {
                menuGroup = "rsync"
                upgradeUuid = "5c8e7a2f-3b17-4a64-9d8e-2f6b0c1d4e93"
            }
        }
    }
}
