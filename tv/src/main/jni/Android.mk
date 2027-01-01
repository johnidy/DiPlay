LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := diplay_tv_chacha
LOCAL_SRC_FILES := diplay_tv_chacha.c
LOCAL_ARM_MODE := arm
LOCAL_CFLAGS := -O3 -fvisibility=hidden -Wall -Wextra -Werror
LOCAL_LDFLAGS := -Wl,--hash-style=both -Wl,--pack-dyn-relocs=none
include $(BUILD_SHARED_LIBRARY)
