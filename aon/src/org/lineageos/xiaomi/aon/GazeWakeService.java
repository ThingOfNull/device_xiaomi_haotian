/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.xiaomi.aon;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.Nullable;

public class GazeWakeService extends Service {
    private static final String TAG = "XiaomiGazeWake";

    static final String SETTING_GAZE_WAKE_ENABLED = "xiaomi_gaze_wake_enabled";

    private static final long SCREEN_OFF_COOLDOWN_MS = 2500L;
    private static final long WAKE_CHECK_COOLDOWN_MS = 2000L;
    private static final long PROXIMITY_TIMEOUT_MS = 160L;
    private static final long GAZE_CHECK_TIMEOUT_MS = 1100L;
    private static final long WAKELOCK_TIMEOUT_MS = 2000L;

    private PowerManager mPowerManager;
    private SensorManager mSensorManager;
    private AudioManager mAudioManager;
    private Sensor mPickupSensor;
    private Sensor mProximitySensor;
    private GazeDetector mDetector;
    private PowerManager.WakeLock mWakeLock;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private boolean mEnabled = false;
    private boolean mPickupArmed = false;
    private boolean mCheckInFlight = false;
    private long mLastScreenOffElapsed = 0L;
    private long mLastCheckElapsed = 0L;

    private final ContentObserver mSettingObserver = new ContentObserver(mMainHandler) {
        @Override
        public void onChange(boolean selfChange) {
            updateSettingAndArmState();
        }
    };

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                mLastScreenOffElapsed = SystemClock.elapsedRealtime();
                armPickupIfNeeded();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                disarmPickup();
                cancelActiveCheck();
            }
        }
    };

    private final TriggerEventListener mPickupListener = new TriggerEventListener() {
        @Override
        public void onTrigger(TriggerEvent event) {
            mPickupArmed = false;
            onPickupTriggered();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mPowerManager = getSystemService(PowerManager.class);
        mSensorManager = getSystemService(SensorManager.class);
        mAudioManager = getSystemService(AudioManager.class);
        if (mSensorManager != null) {
            mPickupSensor = mSensorManager.getDefaultSensor(Sensor.TYPE_PICK_UP_GESTURE, true);
            mProximitySensor = mSensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY, true);
            if (mProximitySensor == null) {
                mProximitySensor = mSensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            }
        }
        if (mPowerManager != null) {
            mWakeLock = mPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":Check");
            mWakeLock.setReferenceCounted(false);
        }
        mDetector = new GazeDetector(this);

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(mScreenReceiver, filter);

        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(SETTING_GAZE_WAKE_ENABLED),
                false,
                mSettingObserver);

        updateSettingAndArmState();
        Log.i(TAG, "GazeWakeService started (pickupSensor="
                + (mPickupSensor != null ? mPickupSensor.getName() : "none")
                + ", enabled=" + mEnabled + ")");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        updateSettingAndArmState();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        getContentResolver().unregisterContentObserver(mSettingObserver);
        unregisterReceiver(mScreenReceiver);
        disarmPickup();
        cancelActiveCheck();
        if (mDetector != null) {
            mDetector.release();
            mDetector = null;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void updateSettingAndArmState() {
        mEnabled = Settings.Secure.getInt(
                getContentResolver(), SETTING_GAZE_WAKE_ENABLED, 0) != 0;
        if (mEnabled && mPowerManager != null && !mPowerManager.isInteractive()) {
            armPickupIfNeeded();
        } else {
            disarmPickup();
            cancelActiveCheck();
        }
    }

    private void armPickupIfNeeded() {
        if (!mEnabled || mPickupArmed || mSensorManager == null || mPickupSensor == null) {
            return;
        }
        if (mPowerManager == null || mPowerManager.isInteractive()) {
            return;
        }
        mPickupArmed = mSensorManager.requestTriggerSensor(mPickupListener, mPickupSensor);
    }

    private void disarmPickup() {
        if (mPickupArmed && mSensorManager != null && mPickupSensor != null) {
            mSensorManager.cancelTriggerSensor(mPickupListener, mPickupSensor);
        }
        mPickupArmed = false;
    }

    private void cancelActiveCheck() {
        mCheckInFlight = false;
        if (mDetector != null) {
            mDetector.cancel();
        }
        releaseWakeLock();
    }

    private void releaseWakeLock() {
        if (mWakeLock != null && mWakeLock.isHeld()) {
            mWakeLock.release();
        }
    }

    private void onPickupTriggered() {
        if (!mEnabled || mPowerManager == null || mPowerManager.isInteractive() || mCheckInFlight) {
            armPickupIfNeeded();
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (now - mLastScreenOffElapsed < SCREEN_OFF_COOLDOWN_MS
                || now - mLastCheckElapsed < WAKE_CHECK_COOLDOWN_MS) {
            armPickupIfNeeded();
            return;
        }

        if (mPowerManager.isPowerSaveMode()) {
            armPickupIfNeeded();
            return;
        }

        if (mAudioManager != null) {
            int mode = mAudioManager.getMode();
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
                armPickupIfNeeded();
                return;
            }
        }

        if (mDetector == null || mDetector.isCameraBlocked()) {
            armPickupIfNeeded();
            return;
        }

        mCheckInFlight = true;
        mLastCheckElapsed = now;
        if (mWakeLock != null) {
            mWakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        }

        checkPocketThenGaze();
    }

    private void checkPocketThenGaze() {
        if (mSensorManager == null || mProximitySensor == null) {
            runGazeWakeCheck();
            return;
        }

        final float maxRange = mProximitySensor.getMaximumRange();
        final boolean[] handled = {false};
        final SensorEventListener[] listenerHolder = new SensorEventListener[1];

        Runnable timeout = () -> {
            if (handled[0]) {
                return;
            }
            handled[0] = true;
            mSensorManager.unregisterListener(listenerHolder[0]);
            runGazeWakeCheck();
        };

        listenerHolder[0] = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (handled[0]) {
                    return;
                }
                handled[0] = true;
                mMainHandler.removeCallbacks(timeout);
                mSensorManager.unregisterListener(this);

                float distance = event.values.length > 0 ? event.values[0] : maxRange;
                boolean isNear = distance < Math.min(maxRange, 5.0f);
                if (isNear) {
                    Log.d(TAG, "Gaze wake suppressed: proximity covered (distance=" + distance + ")");
                    mCheckInFlight = false;
                    releaseWakeLock();
                    armPickupIfNeeded();
                } else {
                    runGazeWakeCheck();
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };

        mSensorManager.registerListener(
                listenerHolder[0], mProximitySensor, SensorManager.SENSOR_DELAY_FASTEST);
        mMainHandler.postDelayed(timeout, PROXIMITY_TIMEOUT_MS);
    }

    private void runGazeWakeCheck() {
        if (!mCheckInFlight || !mEnabled || mPowerManager == null || mPowerManager.isInteractive()) {
            mCheckInFlight = false;
            releaseWakeLock();
            armPickupIfNeeded();
            return;
        }

        mDetector.checkFacePresent(GAZE_CHECK_TIMEOUT_MS, result -> mMainHandler.post(() -> {
            mCheckInFlight = false;
            if (result == GazeDetector.RESULT_PRESENT
                    && mEnabled
                    && mPowerManager != null
                    && !mPowerManager.isInteractive()) {
                Log.i(TAG, "Gaze detected on pickup -> waking screen");
                mPowerManager.wakeUp(
                        SystemClock.uptimeMillis(),
                        PowerManager.WAKE_REASON_GESTURE,
                        "XiaomiAon:GazeWake");
            }
            releaseWakeLock();
            if (mPowerManager != null && !mPowerManager.isInteractive()) {
                armPickupIfNeeded();
            }
        }));
    }
}
