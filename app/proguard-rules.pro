# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses

# Suppress warnings from Tink / ErrorProne missing annotations
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**
-keep class com.google.crypto.tink.** { *; }

# Retain Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Hilt & Dagger
-keep,allowobfuscation,allowshrinking interface dagger.hilt.internal.GeneratedComponent

# Keep DisplayBase internal audio/projection fields accessed by MultiRtmpDisplay for mix volume scaling
-keepclassmembers class com.pedro.library.base.DisplayBase {
    private final com.pedro.encoder.input.audio.MicrophoneManager microphoneManager;
    private android.media.projection.MediaProjection mediaProjection;
    private com.pedro.encoder.audio.AudioEncoder audioEncoder;
    private boolean audioInitialized;
}

# Strip verbose/debug/info logs from release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
