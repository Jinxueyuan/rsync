# JNA initialization reflects on its own members (e.g. private static dispose()).
-keep class com.sun.jna.** { *; }
-keep class com.goterl.** { *; }
-keep class com.ionspin.kotlin.crypto.** { *; }
-dontwarn com.sun.jna.**

# Room loads generated database implementations reflectively; the desktop JVM
# build does not consume AAR consumer rules, so keep them explicitly.
-keepnames class * extends androidx.room.RoomDatabase
-keep class **_Impl { *; }
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# Ktor discovers serialization providers via ServiceLoader; shrinking breaks it.
-keep class io.ktor.** { *; }
-keep class kotlinx.serialization.** { *; }
-dontwarn io.ktor.**

# BundledSQLiteDriver calls JNI methods whose names are registered by the native
# library; obfuscating them causes NoSuchMethodError when the engine opens a DB.
-keep class androidx.sqlite.** { *; }
-dontwarn androidx.sqlite.**
