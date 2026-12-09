# gomobile JNI bindings & Go runtime seq bridge
-keep class com.hacrubin.hacbox.libcore.** { *; }
-keep class go.** { *; }

# Keep Android app models / serialization / Room metadata explicitly
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep,includedescriptorclasses class com.hacrubin.hacbox.data.model.** { *; }
-keep,includedescriptorclasses class com.hacrubin.hacbox.data.sync.** { *; }
-keep,includedescriptorclasses class com.hacrubin.hacbox.data.update.** { *; }

# kotlinx.serialization generated serializers & companions
-keepclassmembers class **$Companion {
    *** serializer(...);
}
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}

# Optional JVM/JSSE classes referenced defensively by OkHttp / SnakeYAML
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn java.beans.**
