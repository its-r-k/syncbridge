# SyncBridge ProGuard rules

# Messages are (de)serialised with Gson by field name.
-keep class com.syncbridge.android.core.** { *; }
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn sun.misc.**

# Kotlin coroutines
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
