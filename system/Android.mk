#
# Copyright (C) 2026 The Android Open Source Project
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

LOCAL_PATH := $(call my-dir)

# CarDesk 是以 platform 签名的特权系统应用，不作为系统 Launcher。APK 由
# G:\workspace\MyCar\CarDeskApp 构建，并在 AOSP 构建前复制到此目录。
include $(CLEAR_VARS)
LOCAL_MODULE := MyCarDesk
LOCAL_MODULE_TAGS := optional
LOCAL_SRC_FILES := MyCarDesk.apk
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_CERTIFICATE := platform
LOCAL_PRIVILEGED_MODULE := true
LOCAL_MODULE_PATH := $(TARGET_OUT_APPS_PRIVILEGED)
LOCAL_DEX_PREOPT := false
include $(BUILD_PREBUILT)

# 为预编译的 CarDesk APK 提供特权权限白名单。
include $(CLEAR_VARS)
LOCAL_MODULE := MyCarDeskPrivappPermissions
LOCAL_MODULE_TAGS := optional
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_PATH := $(TARGET_OUT_ETC)/permissions
LOCAL_MODULE_STEM := privapp-permissions-mycardesk.xml
LOCAL_SRC_FILES := privapp-permissions-mycardesk.xml
include $(BUILD_PREBUILT)

# Android 15+ signature permission allowlist：平台签名普通安装（非 priv-app）也授予
# android 包定义的 signature 权限。必须放在 /system/etc/permissions/。
include $(CLEAR_VARS)
LOCAL_MODULE := MyCarDeskSignaturePermissions
LOCAL_MODULE_TAGS := optional
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_PATH := $(TARGET_OUT_ETC)/permissions
LOCAL_MODULE_STEM := signature-permissions-mycardesk.xml
LOCAL_SRC_FILES := signature-permissions-mycardesk.xml
include $(BUILD_PREBUILT)

# 自动授予天气组件使用的运行时定位权限。
include $(CLEAR_VARS)
LOCAL_MODULE := MyCarDeskDefaultPermissions
LOCAL_MODULE_TAGS := optional
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_PATH := $(TARGET_OUT_ETC)/default-permissions
LOCAL_MODULE_STEM := default-permissions-mycardesk.xml
LOCAL_SRC_FILES := default-permissions-mycardesk.xml
include $(BUILD_PREBUILT)

# 独立系统签名 SuperServer APP（com.sven.cardesk.superserver）：
# 集中声明特权权限，运行 UserService 隔离特权操作。
include $(CLEAR_VARS)
LOCAL_MODULE := MySuperServer
LOCAL_MODULE_TAGS := optional
LOCAL_SRC_FILES := MySuperServer.apk
LOCAL_MODULE_CLASS := APPS
LOCAL_MODULE_SUFFIX := $(COMMON_ANDROID_PACKAGE_SUFFIX)
LOCAL_CERTIFICATE := platform
LOCAL_PRIVILEGED_MODULE := true
LOCAL_MODULE_PATH := $(TARGET_OUT_APPS_PRIVILEGED)
LOCAL_DEX_PREOPT := false
LOCAL_REQUIRED_MODULES := privapp-permissions-superserver
include $(BUILD_PREBUILT)

include $(CLEAR_VARS)
LOCAL_MODULE := privapp-permissions-superserver
LOCAL_MODULE_TAGS := optional
LOCAL_MODULE_CLASS := ETC
LOCAL_MODULE_PATH := $(TARGET_OUT_ETC)/permissions
LOCAL_MODULE_STEM := privapp-permissions-superserver.xml
LOCAL_SRC_FILES := privapp-permissions-superserver.xml
include $(BUILD_PREBUILT)
