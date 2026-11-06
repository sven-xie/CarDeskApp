# MySuperServer 由 app_process 通过类名启动；R8 不能混淆/裁剪入口类、
# AIDL 生成类和 Parcel 代理协议相关成员。
-keep class com.sven.cardesk.superserver.** { *; }
-keep interface com.sven.cardesk.superserver.** { *; }

# UserService.create 使用 Class.forName("android.app.ActivityThread") 等
# framework 类名。关闭优化，避免 R8 把字符串常量改写成被混淆的 class literal。
-dontoptimize
