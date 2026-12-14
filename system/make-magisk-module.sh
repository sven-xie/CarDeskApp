#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
APK="$ROOT_DIR/system/MyCarDesk.apk"
PERMISSIONS="$ROOT_DIR/system/privapp-permissions-mycardesk.xml"
SIGNATURE_PERMISSIONS="$ROOT_DIR/system/signature-permissions-mycardesk.xml"
DEFAULT_PERMISSIONS="$ROOT_DIR/system/default-permissions-mycardesk.xml"
SERVER_JAR="$ROOT_DIR/app/src/main/res/raw/superserver.jar"
SERVER_RUN_SCRIPT="$ROOT_DIR/app/src/main/res/raw/run_superserver.sh"
OUT_DIR="$ROOT_DIR/system/build"
MODULE_ID="mycardesk"

if [[ ! -f "$APK" ]]; then
    echo "Missing $APK. Run ./gradlew :app:packageSystemApk first." >&2
    exit 1
fi
if [[ ! -f "$PERMISSIONS" || ! -f "$DEFAULT_PERMISSIONS" || ! -f "$SIGNATURE_PERMISSIONS" ]]; then
    echo "Missing privileged/signature permission XML files under system/." >&2
    exit 1
fi
if [[ ! -f "$SERVER_JAR" || ! -f "$SERVER_RUN_SCRIPT" ]]; then
    echo "Missing superserver.jar / run_superserver.sh. Run ./gradlew :app:assembleRelease first." >&2
    exit 1
fi

METADATA="$ROOT_DIR/app/build/outputs/apk/release/output-metadata.json"
VERSION_NAME="local"
VERSION_CODE="1"
if [[ -f "$METADATA" ]]; then
    VERSION_NAME="$(
        grep -o '"versionName"[[:space:]]*:[[:space:]]*"[^"]*"' "$METADATA" \
            | head -1 \
            | sed 's/.*"\([^"]*\)"$/\1/'
    )"
    [[ -n "$VERSION_NAME" ]] || VERSION_NAME="local"
    PARSED_CODE="$(
        grep -o '"versionCode"[[:space:]]*:[[:space:]]*[0-9]*' "$METADATA" \
            | head -1 \
            | grep -o '[0-9]*$'
    )"
    [[ -n "$PARSED_CODE" ]] && VERSION_CODE="$PARSED_CODE"
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
MODULE_DIR="$WORK_DIR/$MODULE_ID"

mkdir -p "$MODULE_DIR/system/priv-app/MyCarDesk"
mkdir -p "$MODULE_DIR/system/etc/permissions"
mkdir -p "$MODULE_DIR/system/etc/default-permissions"
cp "$APK" "$MODULE_DIR/system/priv-app/MyCarDesk/MyCarDesk.apk"
cp "$PERMISSIONS" "$MODULE_DIR/system/etc/permissions/"
cp "$SIGNATURE_PERMISSIONS" "$MODULE_DIR/system/etc/permissions/"
cp "$DEFAULT_PERMISSIONS" "$MODULE_DIR/system/etc/default-permissions/"
cp "$SCRIPT_DIR/service.sh" "$MODULE_DIR/service.sh"
cp "$SERVER_JAR" "$MODULE_DIR/superserver.jar"
cp "$SERVER_RUN_SCRIPT" "$MODULE_DIR/run_superserver.sh"
chmod 755 "$MODULE_DIR/service.sh"
chmod 755 "$MODULE_DIR/run_superserver.sh"
chmod 644 "$MODULE_DIR/superserver.jar"

cat > "$MODULE_DIR/module.prop" <<EOF
id=$MODULE_ID
name=MyCarDesk System Privileges
version=$VERSION_NAME
versionCode=$VERSION_CODE
author=MyCarDesk
description=Installs com.sven.cardesk as a privileged system app with allowlisted signature permissions.
EOF

mkdir -p "$OUT_DIR"
OUTPUT="$OUT_DIR/MyCarDesk-system-$VERSION_NAME.zip"
rm -f "$OUTPUT"
# Magisk / KernelSU 要求 module.prop 位于 zip 根目录，不能多包一层模块目录。
(
    cd "$MODULE_DIR"
    zip -qr "$OUTPUT" .
)

echo "$OUTPUT"
