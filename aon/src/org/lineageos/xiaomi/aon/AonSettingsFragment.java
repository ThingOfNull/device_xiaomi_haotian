/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.xiaomi.aon;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.SensorPrivacyManager;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

public class AonSettingsFragment extends PreferenceFragmentCompat {
    private SwitchPreferenceCompat mScreenAttentionPref;
    private SwitchPreferenceCompat mGazeWakePref;

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        addPreferencesFromResource(R.xml.aon_settings);

        mScreenAttentionPref = findPreference(Settings.Secure.ADAPTIVE_SLEEP);
        mGazeWakePref = findPreference(GazeWakeService.SETTING_GAZE_WAKE_ENABLED);

        if (mScreenAttentionPref != null) {
            mScreenAttentionPref.setOnPreferenceChangeListener((pref, newValue) -> {
                boolean enabled = Boolean.TRUE.equals(newValue);
                Settings.Secure.putInt(requireContext().getContentResolver(),
                        Settings.Secure.ADAPTIVE_SLEEP, enabled ? 1 : 0);
                return true;
            });
        }

        if (mGazeWakePref != null) {
            mGazeWakePref.setOnPreferenceChangeListener((pref, newValue) -> {
                boolean enabled = Boolean.TRUE.equals(newValue);
                Settings.Secure.putInt(requireContext().getContentResolver(),
                        GazeWakeService.SETTING_GAZE_WAKE_ENABLED, enabled ? 1 : 0);
                requireContext().startService(new Intent(requireContext(), GazeWakeService.class));
                return true;
            });
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshState();
    }

    private void refreshState() {
        Context context = requireContext();
        SensorPrivacyManager privacyManager = context.getSystemService(SensorPrivacyManager.class);
        PowerManager powerManager = context.getSystemService(PowerManager.class);

        boolean cameraPerm = context.checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        boolean cameraLocked = privacyManager != null
                && privacyManager.isSensorPrivacyEnabled(SensorPrivacyManager.Sensors.CAMERA);
        boolean powerSave = powerManager != null && powerManager.isPowerSaveMode();
        boolean available = cameraPerm && !cameraLocked && !powerSave;

        if (mScreenAttentionPref != null) {
            boolean checked = Settings.Secure.getInt(
                    context.getContentResolver(), Settings.Secure.ADAPTIVE_SLEEP, 0) != 0;
            mScreenAttentionPref.setChecked(available && checked);
            mScreenAttentionPref.setEnabled(available);
            if (!cameraPerm || cameraLocked) {
                mScreenAttentionPref.setSummary(R.string.screen_attention_summary_camera_blocked);
            } else if (powerSave) {
                mScreenAttentionPref.setSummary(R.string.screen_attention_summary_power_save);
            } else {
                mScreenAttentionPref.setSummary(R.string.screen_attention_summary);
            }
        }

        if (mGazeWakePref != null) {
            boolean checked = Settings.Secure.getInt(
                    context.getContentResolver(),
                    GazeWakeService.SETTING_GAZE_WAKE_ENABLED, 0) != 0;
            mGazeWakePref.setChecked(available && checked);
            mGazeWakePref.setEnabled(available);
        }
    }
}
