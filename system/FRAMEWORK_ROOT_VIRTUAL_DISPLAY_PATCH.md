# Android 13 及以下：root(uid=0) 创建 trusted 虚拟屏需要 ROM 侧放行

## 结论

`MySuperServer` 以 **root(uid=0)** 进程创建 trusted 虚拟屏时，`DisplayManagerService`
会先执行：

```java
private boolean validatePackageName(int uid, String packageName) {
    if (packageName != null) {
        String[] packageNames = mContext.getPackageManager().getPackagesForUid(uid);
        if (packageNames != null) {
            for (String n : packageNames) {
                if (n.equals(packageName)) {
                    return true;
                }
            }
        }
    }
    return false;
}
```

Android 13 及以下的 `validatePackageName()` **没有 root 豁免**。uid=0 不属于任何已安装包，
`getPackagesForUid(0)` 永远返回 null，因此无论传 `com.android.shell` 还是 `com.sven.cardesk`
都会在 `createVirtualDisplayInternal()` 抛出：

```text
SecurityException: packageName must match the calling uid
```

这一步在 `system_server` 中完成，客户端无法通过反射、代理 Binder、切换 Context 包名绕过；
root 进程也不能 `setuid()` 到 system(1000)（u:r:shell:s0 域没有 setuid capability）。

Android 14 起 AOSP 已在同一方法中加入 root 豁免：

```java
private boolean validatePackageName(int uid, String packageName) {
    // Root doesn't have a package name.
    if (uid == ROOT_UID) {
        return true;
    }
    ...
}
```

root(uid=0) 在其他权限检查中本身就被 `ActivityManager.checkComponentPermission()` 放行，
所以只要补上这一处豁免，现有 `MySuperServer` root 进程 + `UserDisplayHelper` 的
`getDisplayFlagForRoot()`（SECURE | TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED 等）
即可正常创建 trusted 虚拟屏，无需修改 APP 侧逻辑。

## ROM 补丁（Android 13 / API 33）

文件：`frameworks/base/services/core/java/com/android/server/display/DisplayManagerService.java`

```diff
     private boolean validatePackageName(int uid, String packageName) {
+        // Backport Android 14 root exemption: root has no package name, but
+        // MySuperServer (uid=0) must be able to create trusted virtual displays.
+        if (uid == android.os.Process.ROOT_UID) {
+            return true;
+        }
         if (packageName != null) {
             String[] packageNames = mContext.getPackageManager().getPackagesForUid(uid);
             if (packageNames != null) {
```

等价地直接写 `if (uid == 0) { return true; }` 也可以（`ROOT_UID == 0`）。

## 验证

刷入补丁后重新打开窗口，日志应出现：

```text
DisplayFlagHelper: MyUserService getDisplayFlagForRoot
createVirtualDisplayWithFlags111 name=MyCarDesk-window-... flags=0x3dcd uid=0
MyUserService startActivity isSuccess=true
AppWindowHostView 首帧已显示 ...
```

不再出现 `packageName must match the calling uid`。

## 替代方案（无法改框架时）

1. 由 ROM 的 init 额外启动一个 `user system`（uid=1000）或 `user shell`（uid=2000）的
   服务端辅助进程负责 `createVirtualDisplay`，root 进程只负责其他能力；这不再是
   uid=0 进程直接创建虚拟屏。
2. 系统签名 / priv-app 预置业务 APP 并授予 `ADD_TRUSTED_DISPLAY`，由 APP 自身进程创建；
   也不满足“root 进程创建”。
