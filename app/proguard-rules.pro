# GeckoView JNI and Reflection
-keep class org.mozilla.geckoview.** { *; }
-keep class org.mozilla.gecko.** { *; }
# Keep SnakeYAML used by GeckoView DebugConfig (geckoview-runtime-config.yaml) in release builds
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.mozilla.geckoview.**
-dontwarn org.mozilla.gecko.**
-dontwarn org.yaml.snakeyaml.**

# Keep Parcelable implementations for Android IPC and state restoration
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# Keep JNI native bindings
-keepclasseswithmembernames class * {
    native <methods>;
}
