# 独立系统签名 SuperServer APP（推荐量产交付方式）

## 目标与结构

把 `:superserver` 打包成一个独立的 Android APP：

- 包名：`com.sven.cardesk.superserver`
- 厂商使用 ROM 平台证书签名，预置到 `/system/priv-app/MySuperServer/MySuperServer.apk`
- 权限声明集中在 SuperServer APP 的 `AndroidManifest.xml`，配合
  `system/priv-app-permissions-superserver.xml` 白名单
- 业务 APP（`com.sven.cardesk`）保持独立签名、普通安装 / 升级，不再需要
  system 签名或 `priv-app`，manifest 也不再声明特权权限
- 业务 APP 通过绑定 `com.sven.cardesk.superserver.SuperServerService` 获取
  `IMySuperServer` Binder，再通过 `createUserService` 把业务 APK 里的
  `MyUserService` 加载到 **SuperServer APP 进程内** 执行
- `MyUserService` 使用 SuperServer APP 的 Context（包名 / UID / 已授予特权
  权限），因此虚拟屏、输入注入、媒体键、剪贴板、任务栈、WiFi / 蓝牙开关等
  特权操作全部在 SuperServer 进程内完成，与业务 APP 进程隔离

```text
业务 APP com.sven.cardesk（独立签名）
  │ bindService(ComponentName("com.sven.cardesk.superserver",
  │                         "com.sven.cardesk.superserver.SuperServerService"))
  ▼
SuperServer APP com.sven.cardesk.superserver（平台签名 + priv-app）
  │ MySuperServerService (IMySuperServer)
  │   └── createUserService(pkg, apkPath, className, uid, versionCode)
  │          └── PathClassLoader(业务 APK) -> MyUserService
  │                 运行在 SuperServer 进程，使用 SuperServer Context / 权限
  ▼
系统服务 / DisplayManager / InputManager / MediaSessionManager ...
```

## 安全边界

- SuperServer APP 声明 `exported=true` 的绑定 Service，但：
  - 每次 Binder 事务在 `MySuperServerService.onTransact` 中校验真实调用方 UID
    对应包名是否在白名单（默认只有 `com.sven.cardesk`）；
  - `createUserService` 额外校验 `apkPath` 必须是该包当前的 `sourceDir`，
    防止加载任意 APK；
  - 业务 APP 侧绑定前校验 SuperServer 包存在且与 `android` 包签名一致
    （平台签名），防止被伪造包冒充。
- 业务 APP 与 SuperServer APP 不使用相同签名，因此没有使用 `signature` 权限
  做绑定保护，而是采用“平台签名校验 + 调用方 UID/包名白名单 + APK 路径校验”。

## 构建

```bash
cd CarDesktopApp

# 生成独立 SuperServer APP（release，使用与业务 APP 相同的签名配置）
./gradlew :superserver:packageSystemApk
# 产物：system/MySuperServer.apk

# 调试构建同样沿用 release 签名配置（与 app 模块一致）
./gradlew :superserver:assembleDebug
```

`superserver/build.gradle.kts` 与 `app/build.gradle.kts` 读取同一份根目录
`keystore.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`），
`packageSystemApk` 和 `copyServerJar` 都会优先复制已签名的 `superserver-release.apk`；
未配置 `keystore.properties` 时自动回退为 `superserver-release-unsigned.apk`。
可用 `apksigner verify --print-certs system/MySuperServer.apk` 确认证书与业务 APP 一致。

厂商侧二选一：

### 方式 A：AOSP 源码树集成（推荐）

把下面两个文件复制到 device / vendor 的 `system/` 对应目录（本仓库 `CarDesktopApp/system/`
已提供 `Android.bp` / `Android.mk` 模板）：

- `MySuperServer.apk`
- `privapp-permissions-superserver.xml`

`Android.bp` 中已包含 `prebuilt_etc` 与 `android_app_import`：

```bp
android_app_import {
    name: "MySuperServer",
    apk: "MySuperServer.apk",
    certificate: "platform",
    privileged: true,
    required: ["privapp-permissions-superserver"],
    dex_preopt: { enabled: false },
}
```

编译后系统路径：

```text
/system/priv-app/MySuperServer/MySuperServer.apk
/system/etc/permissions/privapp-permissions-superserver.xml
```

### 方式 B：厂商自行签名后预置

```bash
apksigner sign --key <platform.pk8> --cert <platform.x509.pem> \
  --out MySuperServer-signed.apk system/MySuperServer.apk
```

然后把 `MySuperServer-signed.apk` 预置到 `/system/priv-app/MySuperServer/`，
把 `privapp-permissions-superserver.xml` 预置到 `/system/etc/permissions/`，重启。

业务 APP 使用自己的证书正常打包、普通安装：

```bash
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/<apk>
```

## 权限归属

| 位置 | 权限 |
| --- | --- |
| SuperServer APP `superserver/src/main/AndroidManifest.xml` | `INJECT_EVENTS`、`ADD_TRUSTED_DISPLAY`、`ADD_ALWAYS_UNLOCKED_DISPLAY`、`INTERNAL_SYSTEM_WINDOW`、`CAPTURE_SECURE_VIDEO_OUTPUT`、`CAPTURE_VIDEO_OUTPUT`、`MANAGE_ACTIVITY_TASKS`、`MANAGE_ACTIVITY_STACKS`、`SET_ACTIVITY_WATCHER`、`GET_TASKS`、`REAL_GET_TASKS`、`REMOVE_TASKS`、`START_ACTIVITIES_FROM_BACKGROUND`、`FORCE_STOP_PACKAGES`、`DEVICE_POWER`、`MEDIA_CONTENT_CONTROL`、`SET_MEDIA_KEY_LISTENER`、`WRITE_SECURE_SETTINGS`、`WRITE_SETTINGS`、`MANAGE_APP_OPS_MODES`、`MANAGE_NOTIFICATION_LISTENERS`、`RETRIEVE_WINDOW_CONTENT`、`BLUETOOTH_PRIVILEGED`、`NETWORK_SETTINGS`、`READ_PRIVILEGED_PHONE_STATE`、`MODIFY_PHONE_STATE`、`GRANT_RUNTIME_PERMISSIONS`、`INSTALL_PACKAGES`、`QUERY_ALL_PACKAGES` 等 |
| 业务 APP `app/src/main/AndroidManifest.xml` | 仅保留普通 / 运行时权限（网络、录音、定位、通知、相机无关、蓝牙连接用户授权、悬浮窗特殊权限等） |

以后业务 APP 新增需要特权权限的能力时：

1. 在 SuperServer APP manifest + `privapp-permissions-superserver.xml` 声明权限；
2. 在 `MyUserService` / `IMyUserService` 增加对应方法，让代码运行在 SuperServer 进程内；
3. 业务 APP 通过 `UserServiceClient` 调用，不在业务进程直接申请系统签名权限。

## 验证

```bash
# 1. 确认 SuperServer APP 安装位置和签名
adb shell pm path com.sven.cardesk.superserver
adb shell dumpsys package com.sven.cardesk.superserver | grep -E "versionName|INJECT_EVENTS|ADD_TRUSTED_DISPLAY"

# 2. 确认业务 APP 不需要系统签名 / 特权权限
adb shell dumpsys package com.sven.cardesk | grep -E "userId=|INJECT_EVENTS"

# 3. 查看绑定和 UserService 日志
adb logcat -d | grep -E "SuperServerAppClient|SuperServerService|MyUserService impl=|UserService.create standalone"

# 4. 业务 APP 日志应出现
#    SuperServerAppClient 检测到系统签名 SuperServer APP
#    MySuperServerClient 绑定独立 SuperServer APP 服务
#    MySuperServerClient 已连接 MySuperServer Binder
#    UserServiceClient UserService 已创建
```

旧交付方式（Magisk / root 模块、无 SuperServer APP 时的 ADB shell 降级）仍保留，
见 `system/SUPERSERVER.md`。

## 后台保活（前台服务 + 电池优化白名单）

SuperServer APP 作为系统特权常驻服务，额外做了以下保活：

- `SuperServerService` 启动后立即 `startForeground`，显示低优先级常驻通知
  （渠道 `cardesk_superserver_foreground`，通知 ID `10001`）；
- `onStartCommand` 返回 `START_STICKY`，进程被系统回收后自动重建；
- 不监听开机广播，不做开机自启动；只有在车小伴绑定 SuperServer 时才启动服务，
  随后转为前台常驻（`startForeground` + `START_STICKY`），车小伴退出后继续运行；
- `SuperServerKeepAlive.applyBatteryWhitelist()` 通过隐藏 DeviceIdleController
  接口把 `com.sven.cardesk.superserver` 加入电池优化白名单；
  Magisk 模块 `service.sh` 同时执行
  `cmd deviceidle whitelist +com.sven.cardesk.superserver` 兜底；
- 前台通知设置 `setOngoing(true)` + `FLAG_ONGOING_EVENT | FLAG_NO_CLEAR`；
  Android 13+ 系统允许滑动移除非系统豁免的前台服务通知，因此额外设置
  `deleteIntent -> SuperServerNotificationReceiver`，通知被划掉时立即
  `NotificationManager.notify` 重新显示；
- 车小伴绑定 Service 时使用 `BIND_AUTO_CREATE | BIND_IMPORTANT`，提升服务进程优先级。
- 即使车小伴被划掉 / force-stop，SuperServer 前台服务与 root helper 仍保持运行，
  车小伴重新打开后可立即重新绑定。
