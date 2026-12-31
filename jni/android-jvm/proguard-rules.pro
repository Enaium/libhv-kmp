# JNI looks up cn.enaium.hv.Jni and its onEvent callback by name
# (GetStaticMethodID), so R8 must not strip or rename the class or its
# members.
-keep class cn.enaium.hv.Jni { *; }

# Keep native method names on libhv-kmp classes.
-keepclasseswithmembernames class cn.enaium.hv.** {
    native <methods>;
}
