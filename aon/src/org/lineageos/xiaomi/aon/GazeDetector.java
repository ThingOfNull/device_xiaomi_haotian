/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.xiaomi.aon;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.SensorPrivacyManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.Face;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class GazeDetector {
    private static final String TAG = "XiaomiGazeDetector";

    static final int RESULT_PRESENT = 1;
    static final int RESULT_ABSENT = 0;
    static final int RESULT_BUSY = -1;
    static final int RESULT_NO_PERMISSION = -2;
    static final int RESULT_ERROR = -3;

    private static final long AON_STAGE_MS = 350L;

    interface Callback {
        void onResult(int result);
    }

    private final Context mContext;
    private final CameraManager mCameraManager;
    private final SensorPrivacyManager mPrivacyManager;
    private final HandlerThread mWorkerThread;
    private final Handler mHandler;

    private final Set<String> mBusyCameras = ConcurrentHashMap.newKeySet();
    private final Object mSessionLock = new Object();

    private String mFrontCameraId;
    private int mFaceDetectMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF;
    private Size mCaptureSize = new Size(320, 240);

    private long mActiveSessionId = 0;
    private boolean mInProgress = false;
    private boolean mAonActive = false;
    private CameraDevice mCameraDevice;
    private CameraCaptureSession mCaptureSession;
    private ImageReader mImageReader;
    private Callback mActiveCallback;
    private Runnable mStage2Runnable;
    private Runnable mTimeoutRunnable;

    private final CameraManager.AvailabilityCallback mAvailabilityCallback =
            new CameraManager.AvailabilityCallback() {
                @Override
                public void onCameraAvailable(@NonNull String cameraId) {
                    mBusyCameras.remove(cameraId);
                }

                @Override
                public void onCameraUnavailable(@NonNull String cameraId) {
                    mBusyCameras.add(cameraId);
                }
            };

    GazeDetector(Context context) {
        mContext = context.getApplicationContext();
        mCameraManager = mContext.getSystemService(CameraManager.class);
        mPrivacyManager = mContext.getSystemService(SensorPrivacyManager.class);
        mWorkerThread = new HandlerThread("XiaomiGazeDetector");
        mWorkerThread.start();
        mHandler = new Handler(mWorkerThread.getLooper());

        initFrontCameraInfo();
        if (mCameraManager != null) {
            mCameraManager.registerAvailabilityCallback(mAvailabilityCallback, mHandler);
        }
    }

    private void initFrontCameraInfo() {
        if (mCameraManager == null) {
            return;
        }
        try {
            for (String id : mCameraManager.getCameraIdList()) {
                CameraCharacteristics chars = mCameraManager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_FRONT) {
                    continue;
                }
                mFrontCameraId = id;
                int[] modes = chars.get(
                        CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
                if (modes != null) {
                    for (int mode : modes) {
                        if (mode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL) {
                            mFaceDetectMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL;
                            break;
                        } else if (mode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE) {
                            mFaceDetectMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE;
                        }
                    }
                }
                android.hardware.camera2.params.StreamConfigurationMap map =
                        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                    if (sizes != null && sizes.length > 0) {
                        Size best = null;
                        for (Size s : sizes) {
                            if (s.getWidth() >= 320 && s.getHeight() >= 240) {
                                if (best == null || (long) s.getWidth() * s.getHeight()
                                        < (long) best.getWidth() * best.getHeight()) {
                                    best = s;
                                }
                            }
                        }
                        if (best != null) {
                            mCaptureSize = best;
                        }
                    }
                }
                Log.i(TAG, "Front camera id=" + mFrontCameraId
                        + " faceDetectMode=" + mFaceDetectMode
                        + " size=" + mCaptureSize);
                break;
            }
        } catch (CameraAccessException e) {
            Log.w(TAG, "Failed to inspect front camera characteristics", e);
        }
    }

    boolean isCameraBlocked() {
        if (mContext.checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        return mPrivacyManager != null
                && mPrivacyManager.isSensorPrivacyEnabled(SensorPrivacyManager.Sensors.CAMERA);
    }

    void checkFacePresent(long timeoutMs, Callback callback) {
        if (callback == null) {
            return;
        }
        if (isCameraBlocked()) {
            callback.onResult(RESULT_NO_PERMISSION);
            return;
        }
        if (mFrontCameraId == null || mCameraManager == null) {
            initFrontCameraInfo();
            if (mFrontCameraId == null || mCameraManager == null) {
                callback.onResult(RESULT_ERROR);
                return;
            }
        }

        final long sessionId;
        synchronized (mSessionLock) {
            if (!mInProgress && !mBusyCameras.isEmpty()) {
                Log.d(TAG, "Skipping gaze check: camera currently in use by another client");
                callback.onResult(RESULT_BUSY);
                return;
            }
            cleanupLocked();
            sessionId = ++mActiveSessionId;
            mInProgress = true;
            mActiveCallback = callback;
        }

        final long clampedTimeout = Math.max(600L, Math.min(timeoutMs, 2500L));
        mHandler.post(() -> startSession(sessionId, clampedTimeout));
    }

    void cancel() {
        synchronized (mSessionLock) {
            mActiveSessionId++;
            mActiveCallback = null;
            cleanupLocked();
        }
    }

    void release() {
        cancel();
        if (mCameraManager != null) {
            mCameraManager.unregisterAvailabilityCallback(mAvailabilityCallback);
        }
        mWorkerThread.quitSafely();
    }

    private void startSession(long sessionId, long timeoutMs) {
        synchronized (mSessionLock) {
            if (sessionId != mActiveSessionId || !mInProgress) {
                return;
            }
        }

        // Schedule overall hard timeout so camera/AON can never stay open.
        Runnable timeoutTask = () -> finishSession(sessionId, RESULT_ABSENT);
        synchronized (mSessionLock) {
            if (sessionId != mActiveSessionId || !mInProgress) {
                return;
            }
            mTimeoutRunnable = timeoutTask;
            mHandler.postDelayed(timeoutTask, timeoutMs);
        }

        // Stage 1: Try low-power Xiaomi hardware AON first.
        boolean aonStarted = false;
        if (XiaomiAonBridge.isAvailable()) {
            final AtomicBoolean fired = new AtomicBoolean(false);
            int ret = XiaomiAonBridge.startSession(
                    XiaomiAonBridge.SERVICE_TYPE_MI_ALGO,
                    5.0f,
                    (int) timeoutMs,
                    new XiaomiAonBridge.EventCallback() {
                        @Override
                        public void onAonEvent(int type, int[] data) {
                            if (fired.get()) {
                                return;
                            }
                            if (isPositiveAonEvent(type, data)) {
                                fired.set(true);
                                Log.d(TAG, "Hardware AON reported face/gaze present (type="
                                        + type + ")");
                                mHandler.post(() -> finishSession(sessionId, RESULT_PRESENT));
                            }
                        }
                    });
            if (ret == 0) {
                synchronized (mSessionLock) {
                    if (sessionId != mActiveSessionId || !mInProgress) {
                        XiaomiAonBridge.stopSession();
                        return;
                    }
                    mAonActive = true;
                }
                aonStarted = true;
            }
        }

        if (aonStarted && timeoutMs > AON_STAGE_MS + 350L) {
            Runnable stage2 = () -> startCamera2Stage(sessionId);
            synchronized (mSessionLock) {
                if (sessionId != mActiveSessionId || !mInProgress) {
                    return;
                }
                mStage2Runnable = stage2;
                mHandler.postDelayed(stage2, AON_STAGE_MS);
            }
        } else {
            startCamera2Stage(sessionId);
        }
    }

    private static boolean isPositiveAonEvent(int type, int[] data) {
        if (data != null && data.length > 0) {
            for (int v : data) {
                if (v > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private void startCamera2Stage(long sessionId) {
        synchronized (mSessionLock) {
            if (sessionId != mActiveSessionId || !mInProgress) {
                return;
            }
            if (mAonActive) {
                XiaomiAonBridge.stopSession();
                mAonActive = false;
            }
            if (!mBusyCameras.isEmpty()) {
                finishSession(sessionId, RESULT_BUSY);
                return;
            }
            if (mFaceDetectMode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
                finishSession(sessionId, RESULT_ABSENT);
                return;
            }
        }

        try {
            mCameraManager.openCamera(mFrontCameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    synchronized (mSessionLock) {
                        if (sessionId != mActiveSessionId || !mInProgress) {
                            camera.close();
                            return;
                        }
                        mCameraDevice = camera;
                    }
                    startFaceDetectCapture(sessionId, camera);
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    finishSession(sessionId, RESULT_ERROR);
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    Log.w(TAG, "Front camera open error=" + error);
                    camera.close();
                    finishSession(sessionId, RESULT_ERROR);
                }
            }, mHandler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "Unable to open front camera for gaze check", e);
            finishSession(sessionId, RESULT_ERROR);
        }
    }

    private void startFaceDetectCapture(long sessionId, CameraDevice camera) {
        ImageReader reader = ImageReader.newInstance(
                mCaptureSize.getWidth(), mCaptureSize.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(r -> {
            try (Image img = r.acquireLatestImage()) {
                // Frame consumed solely to drive ISP face detection metadata.
            } catch (Exception ignored) {
            }
        }, mHandler);

        synchronized (mSessionLock) {
            if (sessionId != mActiveSessionId || !mInProgress) {
                reader.close();
                return;
            }
            mImageReader = reader;
        }

        try {
            OutputConfiguration outCfg = new OutputConfiguration(reader.getSurface());
            SessionConfiguration sessionCfg = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(outCfg),
                    command -> mHandler.post(command),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            synchronized (mSessionLock) {
                                if (sessionId != mActiveSessionId || !mInProgress) {
                                    session.close();
                                    return;
                                }
                                mCaptureSession = session;
                            }
                            try {
                                CaptureRequest.Builder builder =
                                        camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                builder.addTarget(reader.getSurface());
                                builder.set(CaptureRequest.CONTROL_MODE,
                                        CameraMetadata.CONTROL_MODE_AUTO);
                                builder.set(CaptureRequest.CONTROL_AE_MODE,
                                        CameraMetadata.CONTROL_AE_MODE_ON);
                                builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                                        mFaceDetectMode);

                                session.setRepeatingRequest(builder.build(),
                                        new CameraCaptureSession.CaptureCallback() {
                                            @Override
                                            public void onCaptureCompleted(
                                                    @NonNull CameraCaptureSession s,
                                                    @NonNull CaptureRequest request,
                                                    @NonNull TotalCaptureResult result) {
                                                Face[] faces = result.get(
                                                        CaptureResult.STATISTICS_FACES);
                                                if (faces != null && faces.length > 0) {
                                                    Log.d(TAG, "ISP face detected count="
                                                            + faces.length + " score="
                                                            + faces[0].getScore());
                                                    finishSession(sessionId, RESULT_PRESENT);
                                                }
                                            }
                                        }, mHandler);
                            } catch (CameraAccessException | IllegalStateException e) {
                                Log.w(TAG, "Failed to start face detection repeating request", e);
                                finishSession(sessionId, RESULT_ERROR);
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                            finishSession(sessionId, RESULT_ERROR);
                        }
                    });
            camera.createCaptureSession(sessionCfg);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "Failed to create front camera capture session", e);
            finishSession(sessionId, RESULT_ERROR);
        }
    }

    private void finishSession(long sessionId, int result) {
        Callback cb;
        synchronized (mSessionLock) {
            if (sessionId != mActiveSessionId || !mInProgress) {
                return;
            }
            cb = mActiveCallback;
            mActiveCallback = null;
            cleanupLocked();
        }
        if (cb != null) {
            cb.onResult(result);
        }
    }

    private void cleanupLocked() {
        mInProgress = false;
        if (mStage2Runnable != null) {
            mHandler.removeCallbacks(mStage2Runnable);
            mStage2Runnable = null;
        }
        if (mTimeoutRunnable != null) {
            mHandler.removeCallbacks(mTimeoutRunnable);
            mTimeoutRunnable = null;
        }
        if (mAonActive) {
            XiaomiAonBridge.stopSession();
            mAonActive = false;
        }
        if (mCaptureSession != null) {
            try {
                mCaptureSession.stopRepeating();
            } catch (Exception ignored) {
            }
            try {
                mCaptureSession.close();
            } catch (Exception ignored) {
            }
            mCaptureSession = null;
        }
        if (mCameraDevice != null) {
            try {
                mCameraDevice.close();
            } catch (Exception ignored) {
            }
            mCameraDevice = null;
        }
        if (mImageReader != null) {
            try {
                mImageReader.close();
            } catch (Exception ignored) {
            }
            mImageReader = null;
        }
    }
}
