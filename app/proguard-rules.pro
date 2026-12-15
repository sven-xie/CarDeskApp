# ============================================================
# MyCarDesk R8 / ProGuard 规则
#
# 基础规则使用 Android SDK 默认的 proguard-android.txt（-dontoptimize），
# 只做代码裁剪 + 混淆，避免 Android 14 上 Kotlin 集合字节码优化引发的
# IllegalAccessError。下面仅保留反射 / 序列化 / 第三方 SDK 真正需要的类。
# ============================================================

# 保留行号，Bugly 崩溃堆栈可读
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Gson / Retrofit / EventBus 依赖的注解与泛型签名
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
-keepattributes *Annotation*

# 不做字节码优化，规避平台运行时兼容问题
-dontoptimize

# ------------------------------------------------------------
# 数据模型：所有 data class 统一继承 BaseBean
# 保持类、字段、构造器，供 Gson / EventBus / 序列化反射使用
# ------------------------------------------------------------
-keep class com.sven.cardesk.data.BaseBean { *; }
-keep class * extends com.sven.cardesk.data.BaseBean { *; }

# Gson 注解字段与泛型 TypeToken
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken
-dontwarn com.google.gson.**

# ------------------------------------------------------------
# Retrofit / OkHttp
# ------------------------------------------------------------
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-keepclasseswithmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-dontwarn retrofit2.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ------------------------------------------------------------
# 微信 SDK / 微信回调
# ------------------------------------------------------------
-keep class com.tencent.mm.opensdk.** { *; }
-keep class com.tencent.wxop.** { *; }
-keep class com.tencent.mm.sdk.** { *; }
-keep class com.sven.cardesk.wxapi.** { *; }
-dontwarn com.tencent.mm.**
-dontwarn com.tencent.wxop.**

# ------------------------------------------------------------
# 支付宝 SDK / ZXing 二维码
# ------------------------------------------------------------
-keep class com.alipay.** { *; }
-dontwarn com.alipay.**
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# ------------------------------------------------------------
# Bugly
# ------------------------------------------------------------
-keep class com.tencent.bugly.** { *; }
-dontwarn com.tencent.bugly.**

# ------------------------------------------------------------
# 友盟统计
# ------------------------------------------------------------
-keep class com.umeng.** { *; }
-keep class com.uc.** { *; }
-keep class com.efs.** { *; }
-keep class com.umeng.commonsdk.** { *; }
-keep class com.umeng.analytics.** { *; }
-dontwarn com.umeng.**
-dontwarn com.uc.**
-dontwarn com.efs.**

# ------------------------------------------------------------
# ML Kit 中文 OCR
# ------------------------------------------------------------
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# ------------------------------------------------------------
# JavaMail（日志反馈邮件）
# JavaMail 通过 META-INF/javamail.providers 和 handler 字符串反射加载实现类。
# ------------------------------------------------------------
-keep class javax.mail.** { *; }
-keep class javax.activation.** { *; }
-keep class com.sun.mail.** { *; }
-keep class com.sun.activation.** { *; }
-keep class com.sun.mail.handlers.** { *; }
-dontwarn javax.mail.**
-dontwarn javax.activation.**
-dontwarn com.sun.mail.**
-dontwarn com.sun.activation.**
-dontwarn org.eclipse.angus.**
-dontwarn javax.security.**

# ------------------------------------------------------------
# EventBus：@Subscribe 方法通过注解反射注册
# ------------------------------------------------------------
-keepclassmembers class * {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
-keep enum org.greenrobot.eventbus.ThreadMode { *; }
-dontwarn org.greenrobot.eventbus.**

# ------------------------------------------------------------
# 系统组件：清单中声明但仍显式保留，避免被裁剪
# ------------------------------------------------------------
# FragmentManager 通过反射重建 Fragment，必须保留无参构造
-keep public class * extends androidx.fragment.app.Fragment {
    public <init>();
}
-keep public class * extends android.app.Fragment {
    public <init>();
}
# XML 中声明的自定义 View 通过反射实例化
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# app_process 入口：通过 InputServer::class.java.name 反射启动，
# R8 不能混淆类名或裁剪 main，否则 root 输入服务启动即崩。
-keep class com.sven.cardesk.input.InputServer { *; }

# MySuperServer APP 侧：Binder 回传 Provider、ShizukuBinderWrapper、
# AIDL 生成类和 Parcel 代理协议成员不能被裁剪/混淆。
-keep class com.sven.cardesk.superserver.** { *; }

# UserService 实现类由 MySuperServer 通过类名从 APP APK 加载，
# 类名、Context 构造器和 AIDL 方法必须保留。
-keep class com.sven.cardesk.userservice.** { *; }

# 服务端 -> APP 的 Binder（IMyAppService），AIDL 生成类不能被裁剪。
-keep class com.sven.cardesk.appservice.** { *; }

# 本地 ADB Host：虽然全部是直接引用，保留类名便于日志定位问题。
-keep class com.sven.cardesk.adb.** { *; }

# libadb-android（无线调试配对 / TLS 连接）与 sun-security-android（自签证书）。
# PairingConnectionCtx / SslUtils 内部使用反射与提供商查找，保留整个包避免 R8 裁剪。
-keep class io.github.muntashirakon.adb.** { *; }
-keep class io.github.muntashirakon.crypto.spake2.** { *; }
-keep class android.sun.** { *; }
# 兼容 Android 14+ 的 Conscrypt 外壳：libadb 通过反射按类名加载
# org.conscrypt.OpenSSLProvider / org.conscrypt.Conscrypt.exportKeyingMaterial，不能混淆裁剪。
-keep class org.conscrypt.** { *; }
-dontwarn android.sun.**
-dontwarn io.github.muntashirakon.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**

# rikka.hidden.compat：系统服务 Binder 的创建逻辑依赖隐藏 API 存根，
# 存根只以 compileOnly 参与编译，不能被打进 APK；compat 本身保留类名，
# 避免 R8 依据存根实现做返回值替换（IActivityManager 等会变成 null）。
-keep class rikka.hidden.compat.** { *; }
-dontwarn android.app.IActivityManager
-dontwarn android.app.IActivityManager$*
-dontwarn android.app.IProcessObserver
-dontwarn android.app.IProcessObserver$*
-dontwarn android.app.ActivityManagerNative
-dontwarn android.os.ServiceManager
-dontwarn android.os.IUserManager**
-dontwarn android.content.pm.IPackageManager
-dontwarn android.content.pm.ILauncherApps
-dontwarn android.permission.IPermissionManager**
-dontwarn android.os.IDeviceIdleController**
-dontwarn android.hardware.display.IDisplayManager**
-dontwarn android.view.IWindowManager
-dontwarn com.android.internal.app.IAppOpsService**

-keep class com.sven.cardesk.ui.BootReceiver { *; }
-keep class com.sven.cardesk.update.UpdateInstallReceiver { *; }
-keep class com.sven.cardesk.media.MediaNotificationListenerService { *; }
-keep class com.sven.cardesk.orderassistant.OrderAccessibilityService { *; }
-keep class com.sven.cardesk.wxapi.WXEntryActivity { *; }

# ------------------------------------------------------------
# 红绿灯领航原生 SDK：JNI 通过类名/字段名反射访问
# ------------------------------------------------------------
-keep class com.xlsyn.light.** { *; }
-dontwarn com.xlsyn.light.**

# 可访问性服务配置 / 资源类
-keep class com.sven.cardesk.R$xml { *; }

# ------------------------------------------------------------
# 华为 HMS ML Kit 在线语音识别
# ------------------------------------------------------------
-ignorewarnings
-keepattributes *Annotation*
-keepattributes Exceptions
-keepattributes InnerClasses
-keepattributes Signature
-keepattributes SourceFile,LineNumberTable
-keep class com.huawei.hianalytics.**{*;}
-keep class com.huawei.updatesdk.**{*;}
-keep class com.huawei.hms.**{*;}
