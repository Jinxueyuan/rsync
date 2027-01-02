import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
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

// ---- App version (single source for Android, desktop and the UI) ----
// Injected by CI from the release tag, e.g. -PappVersionName=1.2.3 (tag
// v1.2.3); APP_VERSION_NAME / APP_VERSION_CODE env vars work too, and the
// Gradle property wins over the env var. With nothing injected (local dev,
// PR CI) the historical default 1.0.0 / versionCode 1 is kept.
//
// versionCode: pass -PappVersionCode=<int> to set it explicitly. Otherwise,
// when a version name is injected, it is derived from the semver core as
// major * 10000 + minor * 100 + patch (each component must be < 100), so
// v1.2.3 -> 10203 and codes increase monotonically with the version. A
// prerelease/build suffix (-rc.1, +build) is kept in versionName but ignored
// for the code and for the desktop packageVersion (MSI needs numeric x.y.z).
fun injectedValue(propertyName: String, envName: String): String? {
    val raw = findProperty(propertyName)?.toString() ?: System.getenv(envName)
    if (raw != null && raw.isBlank()) {
        throw GradleException(
            "$propertyName/$envName was set but is blank; " +
                "pass a non-empty value or leave it unset."
        )
    }
    return raw?.trim()
}

val injectedVersionName = injectedValue("appVersionName", "APP_VERSION_NAME")
val appVersionName = injectedVersionName ?: "1.0.0"
val semverCore = Regex("""^(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")
    .matchEntire(appVersionName)?.groupValues?.drop(1)?.map { it.toInt() }
if (injectedVersionName != null && semverCore == null) {
    throw GradleException(
        "appVersionName must be semver-like x.y.z (optional -suffix/+build), " +
            "got: \"$appVersionName\"."
    )
}
val explicitVersionCode = injectedValue("appVersionCode", "APP_VERSION_CODE")
    ?.let { raw ->
        raw.toIntOrNull()?.takeIf { it > 0 } ?: throw GradleException(
            "appVersionCode must be a positive integer, got: \"$raw\"."
        )
    }
if (explicitVersionCode == null && injectedVersionName != null &&
    semverCore!!.any { it >= 100 }
) {
    throw GradleException(
        "appVersionName components must each be < 100 for versionCode " +
            "derivation, got: \"$appVersionName\". Pass -PappVersionCode " +
            "explicitly if this is intentional."
    )
}
val appVersionCode: Int = explicitVersionCode
    // Derive only from an injected name; the uninjected default stays 1.
    ?: injectedVersionName?.let {
        val (major, minor, patch) = semverCore!!
        major * 10000 + minor * 100 + patch
    }
    ?: 1
// Desktop (MSI) package version: numeric x.y.z only, suffix stripped.
val desktopPackageVersion = semverCore?.joinToString(".") ?: "1.0.0"

// Generated commonMain constant so the Settings screen shows the same
// version that was packaged, on both Android and desktop.
val generateAppVersion = tasks.register("generateAppVersion") {
    val outputDir = layout.buildDirectory.dir("generated/appVersion/commonMain/kotlin")
    inputs.property("appVersionName", appVersionName)
    inputs.property("appVersionCode", appVersionCode)
    outputs.dir(outputDir)
    doLast {
        val dir = outputDir.get().asFile.resolve("com/rsync/app")
        dir.mkdirs()
        val escapedName = appVersionName
            .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
        dir.resolve("AppVersion.kt").writeText(
            """
            |package com.rsync.app
            |
            |/** Generated by the generateAppVersion Gradle task; do not edit. */
            |object AppVersion {
            |    const val NAME: String = "$escapedName"
            |    const val CODE: Int = $appVersionCode
            |}
            |
            """.trimMargin()
        )
    }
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
            kotlin.srcDir(generateAppVersion)
            dependencies {
                implementation(project(":shared"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.animation)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.ui)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        val androidMain by getting {
            dependencies {
                implementation(libs.activity.compose)
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

android {
    namespace = "com.rsync.app"
    compileSdk = 36
    // The lint toolchain resolves kotlin-stdlib 2.4.21 whose metadata version is
    // newer than the project compiler understands; skip vital checks in release.
    // Full lint still runs in CI via :composeApp:lintDebug. Revisit (restore
    // vital release checks) once the Kotlin/lint toolchain versions align;
    // that needs an Android SDK to verify, so it is not flipped blind here.
    lint {
        checkReleaseBuilds = false
    }

    defaultConfig {
        applicationId = "com.rsync.app"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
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
            // R8 shrink + obfuscate + resource shrinking. Keep rules in
            // proguard-rules.pro are deliberately conservative (Room, Ktor,
            // kotlinx.serialization, libsodium/JNA, sqlite JNI) because
            // reflection/ServiceLoader/JNI breakage only shows at runtime;
            // smoke-test the first R8 release APK before distributing.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
            packageVersion = desktopPackageVersion
            windows {
                menuGroup = "rsync"
                upgradeUuid = "5c8e7a2f-3b17-4a64-9d8e-2f6b0c1d4e93"
            }
        }
    }
}
