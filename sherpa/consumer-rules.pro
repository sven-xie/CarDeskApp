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


# ========== sherpa-onnx KWS ==========
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclasseswithmembernames class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}
-dontwarn com.k2fsa.sherpa.onnx.**

-keep class com.k2fsa.sherpa.kws.** { *; }

# ========== 本地流式 ASR ==========
-keep class com.k2fsa.sherpa.asr.** { *; }

# ========== 声纹唤醒 ==========
-keep class com.k2fsa.sherpa.speaker.** { *; }

# ========== 内置离线 TTS ==========
-keep class com.k2fsa.sherpa.tts.** { *; }
-dontwarn com.k2fsa.sherpa.tts.**

