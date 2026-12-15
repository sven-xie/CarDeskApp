
编译superServer

./gradlew :superserver:assembleRelease

## 内置 root 服务（Magisk）

只把 MySuperServer 内置到 Magisk、APP 可独立卸载重装：

```bash
./system/make-superserver-magisk-module.sh
```

产物：`system/build/CarDesk-superserver-<version>.zip`。
详细说明见 [`system/SUPERSERVER.md`](system/SUPERSERVER.md)。



./gradlew :superserver:assembleRelease
打包系统APP；
./gradlew :superserver:packageSystemApk
