# CineRaw R8 / ProGuard rules.

# --- JNI -----------------------------------------------------------------
# Static JNI names (Java_com_cineraw_app_...) break if R8 renames the classes
# or the native methods. Keep them.
-keepclasseswithmembernames,includedescriptorclasses class com.cineraw.app.jni.** {
    native <methods>;
}
-keep class com.cineraw.app.jni.NativeBridge { *; }

# --- Misc -----------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Camera2 / DngCreator are framework classes — nothing to keep here.
