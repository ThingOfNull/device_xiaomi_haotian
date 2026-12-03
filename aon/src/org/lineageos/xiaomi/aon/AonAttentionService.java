/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.xiaomi.aon;

import android.os.SystemClock;
import android.service.attention.AttentionService;
import android.util.Log;

import androidx.annotation.NonNull;

public class AonAttentionService extends AttentionService {
    private static final String TAG = "AonAttentionService";
    private static final long CHECK_TIMEOUT_MS = 1400L;

    private GazeDetector mDetector;

    @Override
    public void onCreate() {
        super.onCreate();
        mDetector = new GazeDetector(this);
        Log.i(TAG, "Created AonAttentionService (AON cap=0x"
                + Integer.toHexString(XiaomiAonBridge.getCapability()) + ")");
    }

    @Override
    public void onDestroy() {
        if (mDetector != null) {
            mDetector.release();
            mDetector = null;
        }
        super.onDestroy();
    }

    @Override
    public void onCheckAttention(@NonNull AttentionCallback callback) {
        if (mDetector == null) {
            callback.onFailure(ATTENTION_FAILURE_UNKNOWN);
            return;
        }

        mDetector.checkFacePresent(CHECK_TIMEOUT_MS, result -> {
            long now = SystemClock.uptimeMillis();
            if (result == GazeDetector.RESULT_PRESENT) {
                Log.d(TAG, "Attention check: PRESENT");
                callback.onSuccess(ATTENTION_SUCCESS_PRESENT, now);
            } else if (result == GazeDetector.RESULT_ABSENT) {
                Log.d(TAG, "Attention check: ABSENT");
                callback.onSuccess(ATTENTION_SUCCESS_ABSENT, now);
            } else if (result == GazeDetector.RESULT_NO_PERMISSION) {
                Log.d(TAG, "Attention check: CAMERA_PERMISSION_ABSENT");
                callback.onFailure(ATTENTION_FAILURE_CAMERA_PERMISSION_ABSENT);
            } else {
                Log.d(TAG, "Attention check: FAILURE (" + result + ")");
                callback.onFailure(ATTENTION_FAILURE_UNKNOWN);
            }
        });
    }

    @Override
    public void onCancelAttentionCheck(@NonNull AttentionCallback callback) {
        if (mDetector != null) {
            mDetector.cancel();
        }
        callback.onFailure(ATTENTION_FAILURE_CANCELLED);
    }
}
