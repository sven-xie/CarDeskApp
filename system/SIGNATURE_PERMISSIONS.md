# Android 15+ 系统签名非 priv-app 权限说明

## 现象

APP 已经用 ROM 的 platform 证书签名（`SystemPrivilege` 日志 `platformSigned=true`），
但安装在 `/data/app`、不在 `/system/priv-app` 时，manifest 里声明的
`INJECT_EVENTS`、`ADD_TRUSTED_DISPLAY`、`CAPTURE_SECURE_VIDEO_OUTPUT`、
`SET_MEDIA_KEY_LISTENER`、`WRITE_SECURE_SETTINGS` 等 signature 权限全部是
`granted=false`，只有 normal 权限（如 `GET_TASKS`、`QUERY_ALL_PACKAGES`）生效。
`dumpsys package com.sven.cardesk` 的 `install permissions` 里根本不会出现这些权限。

## 原因

Android 15+ 上了 **signature permission allowlist** 特性：

```bash
adb shell device_config list permissions | grep signature
# permissions/android.permission.flags.signature_permission_allowlist_enabled=true
```

系统侧 `AppIdPermissionPolicy.shouldGrantPermissionBySignature()` 的判定是：

1. 先比较 APK 签名与权限定义包（`android`）签名，匹配则继续；
2. 若 `signature_permission_allowlist_enabled=true`：
   - `/system/app` 等预置系统应用（`PackageState.isSystem()`）直接通过；
   - 普通 `/data/app` 包必须出现在 **`<signature-permissions>`** 清单中，否则
     `Slog.w("Signature permission X for package Y not in signature permission allowlist")`
     并返回 false（`user` 构建 `Build.isDebuggable()=false`，不会放行）。

所以“平台签名”只是必要条件，不再是 `/data/app` 应用的充分条件。这不是 APP 代码问题，
是 Android 15+ 的权限策略变化。

## 解决方案

### 方案 A（推荐，保持 APK 普通安装，不放 priv-app）

把 `signature-permissions-mycardesk.xml` 预置到 `/system/etc/permissions/` 后重启。
APK 继续按普通 APK 安装 / 升级 / 卸载，系统里只多一个权限清单 XML。

文件已在本目录：`system/signature-permissions-mycardesk.xml`。

ROM 集成：

- `system/Android.bp` 已新增 `prebuilt_etc` 模块 `signature-permissions-mycardesk`，
  并加入 `MyCarDesk` 的 `required`，安装路径 `/system/etc/permissions/`；
- `system/Android.mk` 已新增 `MyCarDeskSignaturePermissions`。

已有 root / Magisk 的设备：

```bash
./system/make-signature-permissions-magisk-module.sh
# 产物：system/build/MyCarDesk-signature-permissions.zip
# 刷入后重启；APK 仍按普通 APK 安装
```

手动验证（需要可写 /system）：

```bash
adb push system/signature-permissions-mycardesk.xml \
  /system/etc/permissions/signature-permissions-mycardesk.xml
adb reboot
```

### 方案 B（不想加 XML，把 APK 改成预置系统应用，但仍不是 priv-app）

把 APK 预置到 `/system/app/MyCarDesk/MyCarDesk.apk`（`privileged: false`，
`LOCAL_PRIVILEGED_MODULE := false` / `LOCAL_MODULE_PATH := $(TARGET_OUT_APPS)`）。
`packageState.isSystem()` 为 true，直接绕过 signature permission allowlist。
之后覆盖安装仍按 updated system app 处理，只要原厂包声明过这些权限就继续授予。
注意：不要同时放 `/system/priv-app`。

### 方案 D（公签 / 平台签名普通安装的可行方案）：`sharedUserId="android.uid.system"`

参考 `YecaiLauncher-platform-latest.apk`：它由 AOSP 公签（platform testkey，
`CN=Android, android@android.com`）签名，Manifest 声明
`android:sharedUserId="android.uid.system"`，并申请了
`INSTALL_PACKAGES / SET_MEDIA_KEY_LISTENER / INJECT_EVENTS / ADD_TRUSTED_DISPLAY /
REAL_GET_TASKS / WRITE_SECURE_SETTINGS / BLUETOOTH_PRIVILEGED ...` 等一批
signature|privileged 权限；它没有放 priv-app，也没有签名权限白名单，却能拿到权限。

原因在于 `android.uid.system` 是 **uid=1000（system）**，Android 对 appId 1000/0
有硬编码的系统身份放行：

- `ActivityManager.checkComponentPermission()` → `canAccessUnexportedComponents(uid)`
  对 `appId == 0 || appId == 1000` 直接返回 true，随后在查询任何权限状态/白名单之前
  直接返回 `PERMISSION_GRANTED`（0）。`Context.checkSelfPermission` /
  `checkCallingPermission` / `PermissionManager.checkPermission` 都走这条路径。
- `DisplayManagerService.createVirtualDisplayInternal` 等多处直接判断
  `callingUid == 1000` 跳过权限检查（包括 SECURE / TRUSTED 等）。
- SELinux `seapp_contexts`：`user=system seinfo=platform domain=system_app
  type=system_app_data_file`，进程进入 `system_app` 域。

所以它不是“合并继承了 SystemUI 的权限”，而是**直接以系统 UID 运行**；这要求 APK
签名与 ROM 的 `android.uid.system` shared user 证书完全一致（公签 ROM 用公签；厂商
私钥 ROM 用厂商 platform 私钥）。本工程支持构建切换：

```bash
# 默认构建不声明 sharedUserId（debug/普通安装保持原样）
./gradlew :app:assembleRelease

# 公签 / 平台签名普通安装版本：
./gradlew :app:assembleRelease -PcardeskSharedUserId=android.uid.system
# 或在 local.properties 写：cardesk.sharedUserId=android.uid.system
```

注意与限制：

- 必须先卸载旧包再安装（uid 从应用 uid 变为 1000，否则 `INSTALL_FAILED_UID_CHANGED`），
  会清空应用数据；厂商必须用与 ROM platform 完全一致的证书重新签名。
- 这是以 `system` 身份运行，安全边界与系统应用相同；需安全评审；`sharedUserId`
  自 Android 10 起废弃，未来 Android 版本可能移除该机制（当前 Android 15 仍可用，
  YecaiLauncher 即为实例）。
- 因为与 Settings / Telecom 等共享 uid 1000，退出 APP 时不能再调用
  `forceStopPackage(self)`（会波及其他系统包），`AppExit` 已改为直接结束本进程。
- 验证：安装后 `dumpsys package com.sven.cardesk` 应显示 `uid=1000` / sharedUser
  `android.uid.system`；APP 日志应出现 `SystemPrivilege ownProcess=true
  inProcess=true uid=1000 sharedUid=android.uid.system ... inject=true
  trustedDisplay=true secureDisplay=true ... mediaKeys=true`。
- 之前提到的 `sharedUserId="android.uid.systemui"`（uid 10188）**不是**这个机制：
  uid 10188 没有 1000 的硬编码放行，仍受 allowlist 与包级权限授予限制，不能作为
  方案；现已从文档与构建建议中更正。

### 方案 D2（正确的 ROM 协作方式）：特权方暴露受签名保护的 IPC

如果 ROM 团队可以改系统侧代码（但不是简单预置权限 XML），由 SystemUI 或系统服务中
的现有特权组件暴露受保护接口，APP 只发起请求，不在 APP 进程里直接要特权权限：

- 例如在 SystemUI/系统服务中增加一个 `Service`/Binder/AIDL，或接收显式 `Intent`/
  受控 `Broadcast`，由特权方创建 trusted 虚拟屏、注入事件、注册媒体键监听或代执行
  特权操作；
- 访问控制：由系统侧组件定义一个 `android:protectionLevel="signature"` 的自定义
  权限（注意：Android 15 的 signature permission allowlist 只对**定义在 `android`
  包下**的权限生效；系统组件自定义的 signature 权限，平台签名 APK 可直接获批），
  并在 Service/Binder 入口校验调用方 UID/包名/签名；
- 这样 APP 仍是普通 `/data/app` 平台签名包，不需要 root、不需要写
  `/system/etc/permissions`。

### 方案 E（不 root）：复用现有 MySuperServer（ADB shell）路径

如果不使用方案 D，平台签名 APK 的 `inProcess=false`，APP 会自动走已有的
`MySuperServer` 降级路径：`LocalAdbClient` 连接 `127.0.0.1:5555`，以 shell(2000)
启动 `app_process`。shell 在本机拥有
`INJECT_EVENTS`、`ADD_TRUSTED_DISPLAY`、`ADD_ALWAYS_UNLOCKED_DISPLAY`、
`INTERNAL_SYSTEM_WINDOW`、`MANAGE_ACTIVITY_TASKS`、`SET_MEDIA_KEY_LISTENER`、
`MEDIA_CONTENT_CONTROL`、`WRITE_SECURE_SETTINGS`、`INSTALL_PACKAGES` 等权限
（仅缺 `CAPTURE_SECURE_VIDEO_OUTPUT` / `MANAGE_ACTIVITY_STACKS`），不需要 root。
前提是设备开启了 ADB（USB 调试或网络 ADB 5555）并信任 APP 生成的 RSA 密钥；
量产车机通常默认关闭 ADB，需要厂商在设备配置中允许（这属于设备开关，不是修改
权限白名单或系统固件分区）。本机 T1160 曾以该路径验证多窗口、触控、媒体键、
剪贴板全部可用。

### 方案 C（仅临时调试，不推荐量产）

关闭全局开关（需要 shell/root 有写 device_config 的权限，并重启 system_server）：

```bash
adb shell device_config put permissions \
  android.permission.flags.signature_permission_allowlist_enabled false
```

这是全局削弱所有应用的签名权限保护，只适合定位验证，不建议交付设备使用。

## 验证

部署方案 A 或 B 并重启后：

```bash
adb shell dumpsys package com.sven.cardesk | \
  grep -E "INJECT_EVENTS|ADD_TRUSTED_DISPLAY|CAPTURE_SECURE_VIDEO_OUTPUT|SET_MEDIA_KEY_LISTENER"
# 期望：granted=true

adb logcat -d | grep SystemPrivilege
# 期望：ownProcess=true inProcess=true platformSigned=true ... inject=true
#       trustedDisplay=true secureDisplay=true mediaKeys=true ...
```

`SystemPrivilege` 现在会在 `platformSigned=true` 但 `inProcess=false` 时输出一条
warning，直接提示本原因与处理方式。
