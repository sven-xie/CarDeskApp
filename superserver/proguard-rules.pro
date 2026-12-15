# MySuperServer 同时支持两种形态：
# 1) 独立安装的 Android APP（SuperServerService / SuperServerApplication / AIDL Stub）
# 2) 旧 root / Magisk 模式的 app_process 入口（MySuperServer.main）
# R8 不能混淆/裁剪入口类、AIDL 生成类和 Parcel 代理协议相关成员。
-dontoptimize

-keep class android.** { *; }
-keep class dalvik.** { *; }
-keep class com.google.** { *; }
-keep class com.sven.cardesk.superserver.** { *; }

# UserService.create 使用 Class.forName 加载 framework / 业务 APP 类名，字符串不能改写。
-keepclassmembers class rikka.hidden.compat.adapter.ProcessObserverAdapter {
    <methods>;
}
-keepclassmembers class rikka.hidden.compat.adapter.UidObserverAdapter {
    <methods>;
}

# 服务端 -> APP 的 Binder 接口
-keep class com.sven.cardesk.appservice.** { *; }

# RikkaRefine 注解与运行时
-keep class dev.rikka.tools.refine.** { *; }
-dontwarn dev.rikka.tools.refine.**
-dontwarn refine.**

# 隐藏 API 存根类（compileOnly 提供，运行时替换）
-dontwarn org.lsposed.hiddenapibypass.**

# Keep Gson TypeToken generic signatures
-keepattributes Signature
