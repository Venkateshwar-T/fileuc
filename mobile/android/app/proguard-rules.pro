# UniFFI + JNA bindings & native callbacks
-keep class uniffi.** { *; }
-keep interface uniffi.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keepclassmembers class * extends com.sun.jna.Structure {
    public <fields>;
}
-dontwarn com.sun.jna.**
-dontwarn java.awt.**
-dontwarn java.beans.**

# WorkManager Workers instantiated reflectively
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# EncryptedSharedPreferences / Google Tink reflective keysets
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite {
    <fields>;
}
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.Nullable
-dontwarn javax.annotation.concurrent.GuardedBy

# Keep FileProvider & ContentProvider entry points
-keep public class com.fileuc.mobile.security.DeviceStoreProvider { *; }
-keep public class com.fileuc.mobile.sync.BackgroundSyncService { *; }

# Strip verbose debug logging from Release APK
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
