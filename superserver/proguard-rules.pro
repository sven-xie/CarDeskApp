# MySuperServer 由 app_process 通过类名启动；R8 不能混淆/裁剪入口类、
# AIDL 生成类和 Parcel 代理协议相关成员。
#-keep class com.sven.cardesk.superserver.** { *; }
#-keep interface com.sven.cardesk.superserver.** { *; }

# UserService.create 使用 Class.forName("android.app.ActivityThread") 等
# framework 类名。关闭优化，避免 R8 把字符串常量改写成被混淆的 class literal。
-dontoptimize

-keep class com.google.** { *; }
-keep class android.** {*;}
-keep class dalvik.** { *; }

-dontpreverify
-dontoptimize
-overloadaggressively
-keepattributes *Annotation*, InnerClasses
-keep class com.sven.cardesk.superserver.MySuperServer {
    *;
}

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

# 隐藏 API 存根类（compileOnly 提供，运行时替换）
-dontwarn refine.**

# 如果用了 HiddenApiBypass
-dontwarn org.lsposed.hiddenapibypass.**

# Keep Gson TypeToken generic signatures
-keepattributes Signature
