# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# ========== Sherpa-ONNX 混淆规则 ==========
# 保持整个包
-keep class com.k2fsa.sherpa.ncnn.** { *; }

# 保持所有 native 方法（关键！）
-keepclasseswithmembernames class com.k2fsa.sherpa.ncnn.** {
    native <methods>;
}



# 保持所有构造函数
-keepclassmembers class com.k2fsa.sherpa.ncnn.** {
    public <init>(...);
    private <init>(...);
}

# 忽略可能的警告
-dontwarn com.k2fsa.sherpa.ncnn.**

# 如果使用 @Keep 注解
-keep @androidx.annotation.Keep class *
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}