# ChatLens ProGuard / R8 rules for release minification
# Keep kotlinx.serialization generated serializers and serialized models
-keepattributes *Annotation*, InnerClasses, Signature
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
-keep,includedescriptorclasses class com.chatlens.core.archive.**$$serializer { *; }
-keepclassmembers class com.chatlens.core.archive.** {
    *** Companion;
}
-keepclasseswithmembers class com.chatlens.core.archive.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.chatlens.core.ocr.**$$serializer { *; }
-keepclassmembers class com.chatlens.core.ocr.** {
    *** Companion;
}
-keepclasseswithmembers class com.chatlens.core.ocr.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.chatlens.core.ai.ChatAnalysisResult { *; }
-keep class com.chatlens.core.ai.ReplySuggestion { *; }
-keep class com.chatlens.core.ai.RemoteModelInfo { *; }
-keep enum com.chatlens.core.ai.VisionSupport { *; }
-keep class com.chatlens.core.archive.** { *; }
-keep class com.chatlens.core.ocr.** { *; }

# Bundled Google ML Kit Chinese Text Recognition (offline, no GMS required)
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.android.gms.**
-keepclasseswithmembernames class * {
    native <methods>;
}

# Optional TLS/bytecode provider references inside OkHttp / Okio
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
