# ── ONNX Runtime (JNI bindings) ───────────────────────────────────────

# ── OpenCV (JNI 反射 + 原生符号) ──────────────────────────────────────
-keep class org.opencv.** { *; }
-keepclassmembers class org.opencv.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn org.opencv.**

# ── Kotlin metadata —— 反射 / inline class 等需要 ────────────────────
-keep class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }
-dontwarn kotlin.reflect.**

# ── Coroutines（被 OkHttp/Flow 间接使用）─────────────────────────────
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-dontwarn kotlinx.coroutines.**

# ── 我们自己的反射调用：OpenCVLoader.initLocal ────────────────────────
-keep class org.opencv.android.OpenCVLoader {
    public static boolean initLocal();
}

# ── XML 布局里的自定义 View —— LayoutInflater 反射 (Context, AttributeSet) ctor
# 不加这条 release build 首次 inflate 就 ClassNotFoundException
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# ── 保留行号便于 release crash 反符号化 ──────────────────────────────
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ── 抑制对常见可选库的告警 ───────────────────────────────────────────
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
