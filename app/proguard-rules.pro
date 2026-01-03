# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.

# Keep serialization classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.rkeelan.rune.**$$serializer { *; }
-keepclassmembers class com.rkeelan.rune.** {
    *** Companion;
}
-keepclasseswithmembers class com.rkeelan.rune.** {
    kotlinx.serialization.KSerializer serializer(...);
}
