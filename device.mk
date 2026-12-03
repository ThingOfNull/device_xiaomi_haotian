
#
# Copyright (C) 2023 The Android Open Source Project
#
# SPDX-License-Identifier: Apache-2.0
#

# Inherit from sm8650-common
$(call inherit-product, device/xiaomi/sm8750-common/common.mk)

# Get non-open-source specific aspects
$(call inherit-product, vendor/xiaomi/haotian/haotian-vendor.mk)

# Display
PRODUCT_PACKAGES += \
    FrameworkResOverlayHaotian \
    SettingsProviderOverlayHaotian \
    SystemUIOverlayHaotian

# AON Screen Attention & Gaze Wake
PRODUCT_PACKAGES += \
    XiaomiAonAttention \
    default-permissions-xiaomi-aon.xml

PRODUCT_COPY_FILES += \
    device/xiaomi/haotian/configs/displayconfig/display_id_4630946654109872275.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/displayconfig/display_id_4630946654109872275.xml

# Touch
PRODUCT_PACKAGES += \
    HaotianTouch

# Vibrator
PRODUCT_PACKAGES += \
    android.hardware.vibrator-service.xiaomi-sm8750

# Camera
PRODUCT_PACKAGES += \
    ApertureResHaotian \
    libhaotian_camera_provider_cgroup

ifeq ($(TARGET_USES_MIUI_CAMERA),true)
PRODUCT_PACKAGES += \
    XiaomiCtaBroker \
    default-permissions-miuicamera.xml \
    miuicamera-hiddenapi-package-whitelist.xml \
    privapp-permissions-miuicamera.xml
endif

# Soong namespaces
PRODUCT_SOONG_NAMESPACES += \
    $(LOCAL_PATH)
