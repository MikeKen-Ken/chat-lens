# ChatLens ProGuard / R8 rules (reserved for release minification)
# Keep kotlinx.serialization generated serializers for core AI models when minify is enabled.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.chatlens.core.ai.**$$serializer { *; }
-keepclassmembers class com.chatlens.core.ai.** {
    *** Companion;
}
-keepclasseswithmembers class com.chatlens.core.ai.** {
    kotlinx.serialization.KSerializer serializer(...);
}
