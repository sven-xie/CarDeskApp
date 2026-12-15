# CarDesk MySuperServer（Magisk / KernelSU 内置 root 服务）

> 如果设备厂商可以用平台证书签名并预置系统 APP，推荐使用独立系统签名
> SuperServer APP 方式（权限集中声明在 SuperServer APP，业务 APP 独立签名，
> UserService 运行在 SuperServer 进程内隔离执行），详见
> [`SUPERSERVER_APP.md`](SUPERSERVER_APP.md)。本文档介绍 root / Magisk 兼容方式。

这个模块只把 **MySuperServer** 内置到 Magisk，不包含 CarDesk APK。

- 车小伴 APP 仍按普通 APK 安装、卸载、重装；
- superserver 以 `uid=0` 的 `app_process` 常驻，APP 通过 ContentProvider 接收 Binder；
- 服务端独立于 APP，APP 卸载后继续运行，重装后自动重新下发 Binder；
- 模块被禁用 / 删除后，稳定副本仍在 `/data/adb/mycardesk`，下次开机仍会由
  `/data/adb/service.d/cardesk-superserver.sh` 拉起。

## 构建

```bash
cd CarDesktopApp

# 1. 构建 superserver 并复制到 app/src/main/res/raw/superserver.jar
./gradlew :superserver:copyServerJar

# 2. 生成仅含 superserver 的 Magisk 模块
./system/make-superserver-magisk-module.sh

# 产物
# system/build/CarDesk-superserver-<version>.zip
```

如果已经完整构建过 APP，脚本会复用 `app/src/main/res/raw/superserver.jar`；
也可以用环境变量指定：

```bash
SUPERSERVER_JAR=/path/to/superserver.jar \
SUPERSERVER_RUN_SCRIPT=/path/to/run_superserver.sh \
./system/make-superserver-magisk-module.sh
```

## 刷入

1. 在 Magisk / KernelSU / APatch 中「从本地安装」选择
   `system/build/CarDesk-superserver-<version>.zip`。
2. 重启。
3. 安装 / 打开车小伴 APP。APP 不需要 su 授权，会自动连接内置服务端。

如果平板已经安装过旧版 APP（APP 自己部署过 `/data/adb/mycardesk`），
刷模块后重启即可；模块会覆盖为内置版本。

## 验证

```bash
adb shell su -c "ps -A -o PID,PPID,ARGS | grep -E 'MySuperServer|run_superserver|watchdog.sh' | grep -v grep"
```

正常应该只有一组：

```text
watchdog.sh
  └── run_superserver.sh
        └── MySuperServer
```

查看锁和日志：

```bash
adb shell su -c "cat /data/adb/mycardesk/supervisor.lock; cat /data/adb/mycardesk/watchdog.lock"
adb shell su -c "tail -50 /data/adb/mycardesk/supervisor.log"
adb shell su -c "tail -50 /data/adb/mycardesk/watchdog.log"
```

测试保活：

```bash
# 杀掉 MySuperServer，supervisor 会自动拉起
adb shell su -c "kill -9 \$(pidof MySuperServer)"

# 杀掉 supervisor，watchdog 会在 10 秒内拉起
adb shell su -c "kill -9 \$(cat /data/adb/mycardesk/supervisor.lock)"

# 杀掉 watchdog，supervisor 会在 5 秒内反向拉起它
adb shell su -c "kill -9 \$(cat /data/adb/mycardesk/watchdog.lock)"
```

测试 APP 重装：

```bash
adb uninstall com.sven.cardesk
# 重新安装 CarDesk APK 后打开；服务端日志应出现新的
# "RemoteBinderSender onProcessStarted" / "发送 Binder 成功"。
adb shell su -c "tail -100 /data/adb/mycardesk/supervisor.log"
```

## 文件说明

| 路径 | 作用 |
| --- | --- |
| `/data/adb/modules/cardesk_superserver/` | Magisk 模块目录（可被 Magisk 管理） |
| `/data/adb/mycardesk/superserver.jar` | 服务端 APK/Jar（稳定副本） |
| `/data/adb/mycardesk/run_superserver.sh` | 进程级看护：循环拉起 `MySuperServer` |
| `/data/adb/mycardesk/watchdog.sh` | 看护级看护：循环拉起 `run_superserver.sh` |
| `/data/adb/mycardesk/config.sh` | `PKG` / `TOKEN` / `USER_ID` / `APP_UID=0` / `LOG_DIR` |
| `/data/adb/mycardesk/supervisor.lock` | supervisor 单实例锁（内容为 PID） |
| `/data/adb/mycardesk/watchdog.lock` | watchdog 单实例锁（内容为 PID） |
| `/data/adb/service.d/cardesk-superserver.sh` | 模块外的开机脚本，模块删除后仍保留 |
| `/data/local/tmp/mycardesk_superserver_module` | APP 用来判断“服务端由模块托管”的标记 |

`APP_UID` 固定为 `0`，服务端在收到 APP 进程事件时按包名查询当前 UID。
因此 APP 卸载重装后 UID 变化也能重新下发 Binder。

## 彻底移除

普通用户无法从“设置 → 应用”卸载 superserver（它不是一个普通 APP）。
如果要彻底移除，需要 root 手动删除：

```bash
adb shell su -c "rm -rf /data/adb/mycardesk"
adb shell su -c "rm -f /data/adb/service.d/cardesk-superserver.sh"
adb shell su -c "rm -f /data/adb/service.d/mycardesk-superserver.sh"
adb shell su -c "rm -f /data/local/tmp/mycardesk_superserver_module"
```

然后在 Magisk 中删除 `cardesk_superserver` 模块，重启。
