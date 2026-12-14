#!/usr/bin/env bash
# 适用于“APK 平台签名、普通安装（/data/app，不在 priv-app）”的交付形态：
# 只把 Android 15+ 需要的 signature permission allowlist XML 通过 Magisk/KernelSU
# 挂载到 /system/etc/permissions/，不预置 APK、不把 APP 变成 priv-app。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
SIGNATURE_PERMISSIONS="$ROOT_DIR/system/signature-permissions-mycardesk.xml"
OUT_DIR="$ROOT_DIR/system/build"
MODULE_ID="mycardesk-signature-permissions"

if [[ ! -f "$SIGNATURE_PERMISSIONS" ]]; then
    echo "Missing $SIGNATURE_PERMISSIONS." >&2
    exit 1
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT
MODULE_DIR="$WORK_DIR/$MODULE_ID"

mkdir -p "$MODULE_DIR/system/etc/permissions"
cp "$SIGNATURE_PERMISSIONS" "$MODULE_DIR/system/etc/permissions/"
chmod 644 "$MODULE_DIR/system/etc/permissions/signature-permissions-mycardesk.xml"

cat > "$MODULE_DIR/module.prop" <<EOF
id=$MODULE_ID
name=MyCarDesk Signature Permissions
version=1
versionCode=1
author=MyCarDesk
description=Allowlists com.sven.cardesk signature permissions on Android 15+ without installing the APK as priv-app.
EOF

mkdir -p "$OUT_DIR"
OUTPUT="$OUT_DIR/MyCarDesk-signature-permissions.zip"
rm -f "$OUTPUT"
(
    cd "$MODULE_DIR"
    zip -qr "$OUTPUT" .
)
echo "$OUTPUT"
