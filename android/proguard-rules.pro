# R8 for release builds (docs/performance.md). What isn't reached from the manifest, the code or
# a library's own rules is left out; nothing is renamed, so stack traces, logs and F-Droid's
# reproducible builds read as the source does.
-dontobfuscate

# The API's models (shared/) and the app's own: kotlinx.serialization's bundled rules keep each
# @Serializable class's serializer; these keep the generated $$serializer classes and companions
# whole as well, so a model the server sends but nothing here constructs still decodes.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,Signature,EnclosingMethod
-keep,includedescriptorclasses class com.health.**$$serializer { *; }
-keepclassmembers class com.health.** {
    *** Companion;
}
-keepclasseswithmembers class com.health.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class com.health.**
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
# Enums sent as their names (Metric, Module, DeviceKind…): every constant stays.
-keepclassmembers enum com.health.** { *; }

# The heart rate strap, rings and monitors: Bluetooth callbacks are framework subclasses (kept by
# use); nothing here is found by name. Workers are kept by WorkManager's own rules.

# Optional platforms OkHttp looks for and Android doesn't have.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
