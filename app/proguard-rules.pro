## Rules for NewPipeExtractor (Mozilla Rhino JS engine)
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn org.schabi.newpipe.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**

## Rules for PEGO Rust JNI bridge (prevent R8 from renaming/stripping native symbols)
-keep class com.pego.music.core.nativebridge.PegoRustCore { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
