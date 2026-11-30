# Muse Multi-Account — R8 / ProGuard rules (minification is OFF by default; these keep release builds safe if you enable it)

# JavaScript bridges must keep their @JavascriptInterface methods untouched.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.custom.multimuse.bridge.** { *; }
-keep class com.custom.multimuse.service.** { *; }
-keep class com.custom.multimuse.MuseApplication { *; }

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep line numbers for readable crash logs
-keepattributes SourceFile,LineNumberTable
