#!/usr/bin/env bash
#
# 构建「仅内置 MySuperServer」的 Magisk / KernelSU 模块。
#
# 与 make-magisk-module.sh 的区别：
#   - make-magisk-module.sh 会把 CarDesk APP 一起装成 /system/priv-app 系统应用；
#   - 本脚本只内置 superserver（root 常驻服务），不包含 CarDesk APK，
#     APP 仍然按普通 APK 安装 / 卸载，重新安装后自动重新接收 Binder。
#
# 产物：
#   system/build/CarDesk-superserver-<版本>.zip
#
# 用法：
#   ./make-superserver-magisk-module.sh
#   SUPERSERVER_JAR=/path/to/superserver.jar ./make-superserver-magisk-module.sh
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

JAR="${SUPERSERVER_JAR:-$ROOT_DIR/app/src/main/res/raw/superserver.jar}"
RUN_SCRIPT="${SUPERSERVER_RUN_SCRIPT:-$ROOT_DIR/app/src/main/res/raw/run_superserver.sh}"
TEMPLATE_DIR="$SCRIPT_DIR/superserver-module"
OUT_DIR="$SCRIPT_DIR/build"
MODULE_ID="cardesk_superserver"
MODULE_NAME="CarDesk MySuperServer (root)"

if [[ ! -f "$JAR" ]]; then
    echo "Missing $JAR, building :superserver:copyServerJar ..."
    (cd "$ROOT_DIR" && ./gradlew :superserver:copyServerJar)
fi

if [[ ! -f "$JAR" ]]; then
    echo "Missing $JAR after build." >&2
    exit 1
fi
if [[ ! -f "$RUN_SCRIPT" ]]; then
    echo "Missing $RUN_SCRIPT." >&2
    exit 1
fi
for file in service.sh watchdog.sh; do
    if [[ ! -f "$TEMPLATE_DIR/$file" ]]; then
        echo "Missing $TEMPLATE_DIR/$file." >&2
        exit 1
    fi
done

# 优先使用 APP release 的版本号；没有构建过 APP 时用日期，保证每次刷入
# Magisk 都能识别为更新。
METADATA="$ROOT_DIR/app/build/outputs/apk/release/output-metadata.json"
VERSION_NAME="$(date +%Y.%m.%d)"
VERSION_CODE="$(date +%Y%m%d)"
if [[ -f "$METADATA" ]]; then
    PARSED_NAME="$(
        grep -o '"versionName"[[:space:]]*:[[:space:]]*"[^"]*"' "$METADATA" \
            | head -1 \
            | sed 's/.*"\([^"]*\)"$/\1/'
    )"
    PARSED_CODE="$(
        grep -o '"versionCode"[[:space:]]*:[[:space:]]*[0-9]*' "$METADATA" \
            | head -1 \
            | grep -o '[0-9]*$'
    )"
    [[ -n "$PARSED_NAME" ]] && VERSION_NAME="$PARSED_NAME"
    [[ -n "$PARSED_CODE" ]] && VERSION_CODE="$PARSED_CODE"
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
MODULE_DIR="$WORK_DIR/$MODULE_ID"
mkdir -p "$MODULE_DIR"

cp "$JAR" "$MODULE_DIR/superserver.jar"
cp "$RUN_SCRIPT" "$MODULE_DIR/run_superserver.sh"
cp "$TEMPLATE_DIR/service.sh" "$MODULE_DIR/service.sh"
cp "$TEMPLATE_DIR/watchdog.sh" "$MODULE_DIR/watchdog.sh"

chmod 644 "$MODULE_DIR/superserver.jar"
chmod 755 "$MODULE_DIR/run_superserver.sh" \
    "$MODULE_DIR/service.sh" \
    "$MODULE_DIR/watchdog.sh"

cat > "$MODULE_DIR/module.prop" <<EOF
id=$MODULE_ID
name=$MODULE_NAME
version=$VERSION_NAME
versionCode=$VERSION_CODE
author=CarDesk
description=Installs MySuperServer as a root app_process service. Survives CarDesk uninstall/reinstall; APP connects through the exported Binder provider.
EOF

mkdir -p "$OUT_DIR"
OUTPUT="$OUT_DIR/CarDesk-superserver-$VERSION_NAME.zip"
rm -f "$OUTPUT"
# Magisk / KernelSU 要求 module.prop 位于 zip 根目录，不能多包一层模块目录。
(
    cd "$MODULE_DIR"
    zip -qr "$OUTPUT" .
)

echo "$OUTPUT"
