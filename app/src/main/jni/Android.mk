LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := subhub_window
LOCAL_SRC_FILES := window_readback.c rgb_input.c
LOCAL_CFLAGS := -Wall -Wextra -Werror
LOCAL_LDLIBS := -landroid -ljnigraphics
include $(BUILD_SHARED_LIBRARY)
