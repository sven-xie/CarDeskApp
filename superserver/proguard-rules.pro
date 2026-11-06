# MySuperServer 由 app_process 通过类名启动；R8 不能混淆/裁剪入口类、
# AIDL 生成类和 Parcel 代理协议相关成员。
-keep class com.sven.cardesk.superserver.** { *; }
-keep interface com.sven.cardesk.superserver.** { *; }
