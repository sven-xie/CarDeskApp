# ========== sherpa-ncnn 混淆规则 ==========
-keep class com.k2fsa.sherpa.ncnn.** { *; }

-keepclasseswithmembernames class com.k2fsa.sherpa.ncnn.** {
    native <methods>;
}

-keepclassmembers class com.k2fsa.sherpa.ncnn.** {
    public <init>(...);
    private <init>(...);
}

-dontwarn com.k2fsa.sherpa.ncnn.**

-keep @androidx.annotation.Keep class *
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
