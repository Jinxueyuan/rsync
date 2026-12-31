# Android release (R8) keep rules. Deliberately conservative: the libraries
# below load classes reflectively, via ServiceLoader, or through JNI, and a
# missing keep only surfaces at runtime in the release build. Mirrors the
# desktop rules in ../compose-desktop.pro, plus Android/serialization rules.
# Library AAR consumer rules (Compose, Room, AndroidX) still apply on top.

# Keep generic signatures and annotations: kotlinx.serialization and Room
# resolve serializers/entities from them at runtime.
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# Room loads the generated <Database>_Impl reflectively by name.
-keepnames class * extends androidx.room.RoomDatabase
-keep class **_Impl { *; }
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# BundledSQLiteDriver calls JNI methods whose names are registered by the
# native library; obfuscating them causes NoSuchMethodError when a DB opens.
-keep class androidx.sqlite.** { *; }
-dontwarn androidx.sqlite.**

# Ktor discovers engines/serialization providers via ServiceLoader and
# reflection; shrinking or renaming breaks client setup at runtime.
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**

# kotlinx.serialization: generated serializers are looked up reflectively
# (companion serializer() / $$serializer classes), and @Serializable DTOs
# must keep their fields and serializer accessors.
-keep class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class **$$serializer { *; }
-keep @kotlinx.serialization.Serializable class com.rsync.** { *; }

# libsodium bindings (ionspin) sit on lazysodium/JNA-style native access
# that reflects on its own members.
-keep class com.ionspin.kotlin.crypto.** { *; }
-keep class com.goterl.** { *; }
-keep class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**
-dontwarn com.ionspin.kotlin.crypto.**

# Turnstile WebView JS bridge: methods are invoked from JavaScript by
# name through @JavascriptInterface; renaming breaks token delivery.
-keep class com.rsync.app.TurnstileBridge { *; }
-keepclassmembers class com.rsync.app.TurnstileBridge {
    @android.webkit.JavascriptInterface <methods>;
}
