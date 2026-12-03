/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.xiaomi.aon;

import android.util.Log;

final class XiaomiAonBridge {
    private static final String TAG = "XiaomiAonBridge";
    static final int SERVICE_TYPE_FD_PRO = 3;
    static final int SERVICE_TYPE_MI_ALGO = 6;

    private static volatile boolean sLibraryLoaded = false;

    static {
        try {
            System.loadLibrary("xiaomi_aon_jni");
            sLibraryLoaded = true;
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load libxiaomi_aon_jni", e);
        }
    }

    interface EventCallback {
        void onAonEvent(int type, int[] data);
    }

    private XiaomiAonBridge() {}

    static boolean isAvailable() {
        return sLibraryLoaded && nativeGetCapability() > 0;
    }

    static int getCapability() {
        return sLibraryLoaded ? nativeGetCapability() : -1;
    }

    static int startSession(int serviceType, float fps, int timeoutMs, EventCallback callback) {
        if (!sLibraryLoaded || callback == null) {
            return -1;
        }
        return nativeStartSession(serviceType, fps, timeoutMs, callback);
    }

    static void stopSession() {
        if (sLibraryLoaded) {
            nativeStopSession();
        }
    }

    private static native int nativeGetCapability();
    private static native int nativeStartSession(
            int serviceType, float fps, int timeoutMs, EventCallback callback);
    private static native void nativeStopSession();
}
