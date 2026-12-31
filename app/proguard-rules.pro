# libxposed API 102 official rules
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# Keep module Application and LSPosed settings helper Activity class names
-keep public class io.github.qianyidd.ksurestore.KsuRestoreApp { public <init>(); }
-keep public class io.github.qianyidd.ksurestore.ui.MainActivity { public <init>(); }

# Avoid warnings for optional org.json or Android stubs during R8 shrinking
-dontwarn org.jetbrains.annotations.**
