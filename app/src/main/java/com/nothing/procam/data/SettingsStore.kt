package com.nothing.procam.data

import android.content.Context
import android.content.SharedPreferences

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): CameraSettings {
        val version = prefs.getInt(KEY_VERSION, 1)
        if (version < CURRENT_VERSION) {
            // Migrate existing Build #2 users from slow Mode A reopen to instant Mode B logical multi-cam
            prefs.edit()
                .putString(KEY_SWITCH_MODE, LensSwitchMode.CONCURRENT_LOGICAL.name)
                .putInt(KEY_VERSION, CURRENT_VERSION)
                .apply()
        }

        val codec = prefs.getString(KEY_CODEC, VideoCodecType.HEVC.name)
            ?.let { runCatching { VideoCodecType.valueOf(it) }.getOrNull() }
            ?: VideoCodecType.HEVC

        val switchMode = prefs.getString(KEY_SWITCH_MODE, LensSwitchMode.CONCURRENT_LOGICAL.name)
            ?.let { runCatching { LensSwitchMode.valueOf(it) }.getOrNull() }
            ?: LensSwitchMode.CONCURRENT_LOGICAL

        val preset = prefs.getString(KEY_PRESET, VideoPreset.UHD_4K_30.name)
            ?.let { runCatching { VideoPreset.valueOf(it) }.getOrNull() }
            ?: VideoPreset.UHD_4K_30

        val orientationMode = prefs.getString(KEY_ORIENTATION, VideoOrientationMode.AUTO.name)
            ?.let { runCatching { VideoOrientationMode.valueOf(it) }.getOrNull() }
            ?: VideoOrientationMode.AUTO

        val teleZoomRatio = prefs.getFloat(KEY_TELE_ZOOM, 3.55f).coerceIn(3.5f, 4.5f)
        val bitrate = prefs.getInt(KEY_BITRATE, preset.defaultBitrateMbps).coerceIn(10, 150)
        val eis = prefs.getBoolean(KEY_EIS, true)
        val grid = prefs.getBoolean(KEY_GRID, true)

        val overrides = mutableMapOf<LensRole, String>()
        LensRole.entries.forEach { role ->
            val savedId = prefs.getString(overrideKey(role), null)
            if (!savedId.isNullOrBlank()) {
                overrides[role] = savedId
            }
        }

        return CameraSettings(
            videoCodec = codec,
            lensSwitchMode = switchMode,
            preset = preset,
            orientationMode = orientationMode,
            teleZoomRatio = teleZoomRatio,
            bitrateMbps = bitrate,
            eisEnabled = eis,
            gridEnabled = grid,
            manualLensIds = overrides
        )
    }

    fun save(settings: CameraSettings) {
        prefs.edit().apply {
            putInt(KEY_VERSION, CURRENT_VERSION)
            putString(KEY_CODEC, settings.videoCodec.name)
            putString(KEY_SWITCH_MODE, settings.lensSwitchMode.name)
            putString(KEY_PRESET, settings.preset.name)
            putString(KEY_ORIENTATION, settings.orientationMode.name)
            putFloat(KEY_TELE_ZOOM, settings.teleZoomRatio)
            putInt(KEY_BITRATE, settings.bitrateMbps)
            putBoolean(KEY_EIS, settings.eisEnabled)
            putBoolean(KEY_GRID, settings.gridEnabled)
            LensRole.entries.forEach { role ->
                val value = settings.manualLensIds[role]
                if (value.isNullOrBlank()) {
                    remove(overrideKey(role))
                } else {
                    putString(overrideKey(role), value.trim())
                }
            }
        }.apply()
    }

    private fun overrideKey(role: LensRole) = "lens_override_${role.name}"

    companion object {
        private const val PREFS_NAME = "nothing_procam_settings"
        private const val KEY_VERSION = "settings_version"
        private const val CURRENT_VERSION = 2
        private const val KEY_CODEC = "video_codec"
        private const val KEY_SWITCH_MODE = "lens_switch_mode"
        private const val KEY_PRESET = "video_preset"
        private const val KEY_ORIENTATION = "video_orientation_mode"
        private const val KEY_TELE_ZOOM = "tele_zoom_ratio"
        private const val KEY_BITRATE = "bitrate_mbps"
        private const val KEY_EIS = "eis_enabled"
        private const val KEY_GRID = "grid_enabled"
    }
}
