package com.xycam.app.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<XYCamConfig> = _config.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _config.value = loadConfig()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    val current: XYCamConfig
        get() = _config.value

    private fun loadConfig(): XYCamConfig = XYCamConfig(
        outputMode = OutputMode.fromName(prefs.getString(KEY_OUTPUT_MODE, null)),
        captureMode = CaptureMode.fromName(prefs.getString(KEY_CAPTURE_MODE, null)),
        videoResolution = VideoResolution.fromName(prefs.getString(KEY_VIDEO_RESOLUTION, null)),
        videoFps = VideoFps.fromValue(prefs.getInt(KEY_VIDEO_FPS, 30)),
        videoCodec = VideoCodec.fromName(prefs.getString(KEY_VIDEO_CODEC, null)),
        bitrateQuality = BitrateQuality.fromName(prefs.getString(KEY_BITRATE_QUALITY, null)),
        videoStabilization = prefs.getBoolean(KEY_VIDEO_STABILIZATION, true),
        jpegQuality = prefs.getInt(KEY_JPEG_QUALITY, 95).coerceIn(85, 100),
        mirrorFrontCamera = prefs.getBoolean(KEY_MIRROR_FRONT, true),
        shutterSound = prefs.getBoolean(KEY_SHUTTER_SOUND, true),
        recordAudio = prefs.getBoolean(KEY_RECORD_AUDIO, true),
        audioSource = AudioSourceOption.fromName(prefs.getString(KEY_AUDIO_SOURCE, null)),
        compositionGuide = CompositionGuide.fromName(prefs.getString(KEY_COMPOSITION_GUIDE, null)),
        frameGuideStyle = FrameGuideStyle.fromName(prefs.getString(KEY_FRAME_GUIDE_STYLE, null)),
        previewLayout = PreviewLayout.fromName(prefs.getString(KEY_PREVIEW_LAYOUT, null)),
        horizonLevelEnabled = prefs.getBoolean(KEY_HORIZON_LEVEL, false),
        keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
        volumeAction = VolumeAction.fromName(prefs.getString(KEY_VOLUME_ACTION, null)),
        timerDuration = TimerDuration.fromSeconds(prefs.getInt(KEY_TIMER_SECONDS, 0)),
        dualFolderMode = DualFolderMode.fromName(prefs.getString(KEY_DUAL_FOLDER_MODE, null)),
        flashMode = FlashMode.fromName(prefs.getString(KEY_FLASH_MODE, null)),
        useFrontCamera = prefs.getBoolean(KEY_USE_FRONT_CAMERA, false)
    )

    fun setOutputMode(mode: OutputMode) = edit { putString(KEY_OUTPUT_MODE, mode.name) }
    fun setCaptureMode(mode: CaptureMode) = edit { putString(KEY_CAPTURE_MODE, mode.name) }
    fun setVideoResolution(res: VideoResolution) = edit { putString(KEY_VIDEO_RESOLUTION, res.name) }
    fun setVideoFps(fps: VideoFps) = edit { putInt(KEY_VIDEO_FPS, fps.value) }
    fun setVideoCodec(codec: VideoCodec) = edit { putString(KEY_VIDEO_CODEC, codec.name) }
    fun setBitrateQuality(quality: BitrateQuality) = edit { putString(KEY_BITRATE_QUALITY, quality.name) }
    fun setVideoStabilization(enabled: Boolean) = edit { putBoolean(KEY_VIDEO_STABILIZATION, enabled) }
    fun setJpegQuality(quality: Int) = edit { putInt(KEY_JPEG_QUALITY, quality.coerceIn(85, 100)) }
    fun setMirrorFrontCamera(enabled: Boolean) = edit { putBoolean(KEY_MIRROR_FRONT, enabled) }
    fun setShutterSound(enabled: Boolean) = edit { putBoolean(KEY_SHUTTER_SOUND, enabled) }
    fun setRecordAudio(enabled: Boolean) = edit { putBoolean(KEY_RECORD_AUDIO, enabled) }
    fun setAudioSource(source: AudioSourceOption) = edit { putString(KEY_AUDIO_SOURCE, source.name) }
    fun setCompositionGuide(guide: CompositionGuide) = edit { putString(KEY_COMPOSITION_GUIDE, guide.name) }
    fun setFrameGuideStyle(style: FrameGuideStyle) = edit { putString(KEY_FRAME_GUIDE_STYLE, style.name) }
    fun setPreviewLayout(layout: PreviewLayout) = edit { putString(KEY_PREVIEW_LAYOUT, layout.name) }
    fun setHorizonLevelEnabled(enabled: Boolean) = edit { putBoolean(KEY_HORIZON_LEVEL, enabled) }
    fun setKeepScreenOn(enabled: Boolean) = edit { putBoolean(KEY_KEEP_SCREEN_ON, enabled) }
    fun setVolumeAction(action: VolumeAction) = edit { putString(KEY_VOLUME_ACTION, action.name) }
    fun setTimerDuration(timer: TimerDuration) = edit { putInt(KEY_TIMER_SECONDS, timer.seconds) }
    fun setDualFolderMode(mode: DualFolderMode) = edit { putString(KEY_DUAL_FOLDER_MODE, mode.name) }
    fun setFlashMode(mode: FlashMode) = edit { putString(KEY_FLASH_MODE, mode.name) }
    fun setUseFrontCamera(front: Boolean) = edit { putBoolean(KEY_USE_FRONT_CAMERA, front) }

    fun setVideoPreset(resolution: VideoResolution, fps: VideoFps) = edit {
        putString(KEY_VIDEO_RESOLUTION, resolution.name)
        putInt(KEY_VIDEO_FPS, fps.value)
    }

    private inline fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _config.value = loadConfig()
    }

    companion object {
        private const val PREFS_NAME = "xycam_prefs"
        private const val KEY_OUTPUT_MODE = "output_mode"
        private const val KEY_CAPTURE_MODE = "capture_mode"
        private const val KEY_VIDEO_RESOLUTION = "video_resolution"
        private const val KEY_VIDEO_FPS = "video_fps"
        private const val KEY_VIDEO_CODEC = "video_codec"
        private const val KEY_BITRATE_QUALITY = "bitrate_quality"
        private const val KEY_VIDEO_STABILIZATION = "video_stabilization"
        private const val KEY_JPEG_QUALITY = "jpeg_quality"
        private const val KEY_MIRROR_FRONT = "mirror_front_camera"
        private const val KEY_SHUTTER_SOUND = "shutter_sound"
        private const val KEY_RECORD_AUDIO = "record_audio"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_COMPOSITION_GUIDE = "composition_guide"
        private const val KEY_FRAME_GUIDE_STYLE = "frame_guide_style"
        private const val KEY_PREVIEW_LAYOUT = "preview_layout"
        private const val KEY_HORIZON_LEVEL = "horizon_level"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_VOLUME_ACTION = "volume_action"
        private const val KEY_TIMER_SECONDS = "timer_seconds"
        private const val KEY_DUAL_FOLDER_MODE = "dual_folder_mode"
        private const val KEY_FLASH_MODE = "flash_mode"
        private const val KEY_USE_FRONT_CAMERA = "use_front_camera"

        @Volatile
        private var instance: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context).also { instance = it }
            }
    }
}
