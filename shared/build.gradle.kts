plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
    id("com.google.devtools.ksp")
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
        val jvmCommonMain by creating {
            dependsOn(commonMain.get())
        }
        val commonMain by getting {
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                implementation("io.ktor:ktor-client-core:3.4.5")
                implementation("io.ktor:ktor-client-websockets:3.4.5")
                implementation("io.ktor:ktor-client-content-negotiation:3.4.5")
                implementation("io.ktor:ktor-serialization-kotlinx-json:3.4.5")
                implementation("com.ionspin.kotlin:multiplatform-crypto-libsodium-bindings:0.9.6")
                implementation("androidx.room:room-runtime:2.8.5")
                implementation("androidx.sqlite:sqlite-bundled:2.7.1")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
            }
        }
        val androidMain by getting {
            dependsOn(jvmCommonMain)
            dependencies {
                implementation("io.ktor:ktor-client-okhttp:3.4.5")
                implementation("androidx.security:security-crypto:1.1.0")
            }
        }
        val desktopMain by getting {
            dependsOn(jvmCommonMain)
            dependencies {
                implementation("io.ktor:ktor-client-cio:3.4.5")
                implementation("net.java.dev.jna:jna-platform:5.19.1")
            }
        }
    }
}

android {
    namespace = "com.rsync.shared"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    add("kspAndroid", "androidx.room:room-compiler:2.8.5")
    add("kspDesktop", "androidx.room:room-compiler:2.8.5")
}

// Room only needs KSP for production source sets; skip KSP test tasks (KSP2 bug with custom source sets).
tasks.matching { it.name.startsWith("kspTest") }.configureEach { enabled = false }
