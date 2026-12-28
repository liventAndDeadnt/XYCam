package com.xycam.app.settings

import android.media.MediaRecorder

enum class OutputMode(val shortLabel: String, val displayName: String) {
    DUAL("Both", "Both (16:9 and 9:16)"),
    LANDSCAPE("Landscape", "Landscape (16:9)"),
    PORTRAIT("Portrait", "Portrait (9:16)");

    val includesLandscape: Boolean
        get() = this == DUAL || this == LANDSCAPE

    val includesPortrait: Boolean
        get() = this == DUAL || this == PORTRAIT

    companion object {
        fun fromName(name: String?): OutputMode =
            entries.firstOrNull { it.name == name } ?: DUAL
    }
}

enum class CaptureMode(val label: String) {
    PHOTO("Photo"),
    VIDEO("Video");

    companion object {
        fun fromName(name: String?): CaptureMode =
            entries.firstOrNull { it.name == name } ?: PHOTO
    }
}

enum class VideoResolution(
    val longEdge: Int,
    val shortEdge: Int,
    val shortLabel: String,
    val displayName: String
) {
    UHD_4K(3840, 2160, "4K", "4K (2160p)"),
    FHD_1080P(1920, 1080, "1080p", "1080p (Full HD)"),
    HD_720P(1280, 720, "720p", "720p (HD)");

    val landscapeWidth: Int get() = longEdge
    val landscapeHeight: Int get() = shortEdge
    val portraitWidth: Int get() = shortEdge
    val portraitHeight: Int get() = longEdge

    companion object {
        fun fromName(name: String?): VideoResolution =
            entries.firstOrNull { it.name == name } ?: UHD_4K
    }
}

enum class VideoFps(val value: Int, val label: String) {
    FPS_24(24, "24 fps"),
    FPS_30(30, "30 fps"),
    FPS_60(60, "60 fps");

    companion object {
        fun fromValue(value: Int): VideoFps =
            entries.firstOrNull { it.value == value } ?: FPS_30
    }
}

enum class VideoCodec(val mimeType: String, val displayName: String, val shortLabel: String) {
    HEVC("video/hevc", "H.265 (HEVC)", "HEVC"),
    AVC("video/avc", "H.264 (AVC)", "H.264");

    companion object {
        fun fromName(name: String?): VideoCodec =
            entries.firstOrNull { it.name == name } ?: HEVC
    }
}

enum class BitrateQuality(val displayName: String, val multiplier: Float) {
    STANDARD("Standard", 0.75f),
    HIGH("High", 1.0f),
    MAX("Max", 1.45f);

    companion object {
        fun fromName(name: String?): BitrateQuality =
            entries.firstOrNull { it.name == name } ?: HIGH
    }
}

enum class CompositionGuide(val displayName: String) {
    OFF("Off"),
    RULE_OF_THIRDS("Rule of Thirds (3x3)"),
    GOLDEN_RATIO("Golden Ratio (Phi Grid)"),
    GOLDEN_SPIRAL("Golden Spiral (Fibonacci)"),
    CROSSHAIR("Center Crosshair (+)"),
    DIAGONAL("Diagonal / Golden Triangles"),
    SAFE_AREA("Safe Area (90% / 80%)");

    companion object {
        fun fromName(name: String?): CompositionGuide =
            entries.firstOrNull { it.name == name } ?: OFF
    }
}

enum class FrameGuideStyle(val displayName: String) {
    OUTLINE("Outline Only"),
    DIMMED("Dimmed Mask");

    companion object {
        fun fromName(name: String?): FrameGuideStyle =
            entries.firstOrNull { it.name == name } ?: DIMMED
    }
}

enum class PreviewLayout(val displayName: String) {
    OVERLAY("Overlay"),
    PORTRAIT_TOP("Portrait top"),
    LANDSCAPE_TOP("Landscape top");

    fun next(): PreviewLayout = when (this) {
        OVERLAY -> PORTRAIT_TOP
        PORTRAIT_TOP -> LANDSCAPE_TOP
        LANDSCAPE_TOP -> OVERLAY
    }

    companion object {
        fun fromName(name: String?): PreviewLayout =
            entries.firstOrNull { it.name == name } ?: OVERLAY
    }
}

enum class VolumeAction(val displayName: String) {
    SHUTTER("Shutter / Record"),
    ZOOM("Zoom In / Out"),
    SYSTEM("System Volume");

    companion object {
        fun fromName(name: String?): VolumeAction =
            entries.firstOrNull { it.name == name } ?: SHUTTER
    }
}

enum class DualFolderMode(val displayName: String, val description: String) {
    SINGLE_FOLDER("Single Folder", "DCIM/XYCam/ (..._X & ..._Y)"),
    SPLIT_SUBFOLDERS("Split Subfolders", "DCIM/XYCam/Landscape & Portrait");

    companion object {
        fun fromName(name: String?): DualFolderMode =
            entries.firstOrNull { it.name == name } ?: SINGLE_FOLDER
    }
}

enum class AudioSourceOption(val displayName: String, val mediaRecorderSource: Int) {
    CAMCORDER("Camcorder (Default)", MediaRecorder.AudioSource.CAMCORDER),
    INTERNAL_MIC("Internal Mic", MediaRecorder.AudioSource.MIC),
    EXTERNAL_MIC("External / Bluetooth Mic", MediaRecorder.AudioSource.VOICE_COMMUNICATION);

    companion object {
        fun fromName(name: String?): AudioSourceOption =
            entries.firstOrNull { it.name == name } ?: CAMCORDER
    }
}

enum class FlashMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On"),
    TORCH("Torch");

    fun nextForPhoto(): FlashMode = when (this) {
        OFF -> AUTO
        AUTO -> ON
        ON, TORCH -> OFF
    }

    fun nextForVideo(): FlashMode = when (this) {
        TORCH -> OFF
        else -> TORCH
    }

    companion object {
        fun fromName(name: String?): FlashMode =
            entries.firstOrNull { it.name == name } ?: OFF
    }
}

enum class TimerDuration(val seconds: Int, val label: String) {
    OFF(0, "Off"),
    THREE_SEC(3, "3s"),
    TEN_SEC(10, "10s");

    fun next(): TimerDuration = when (this) {
        OFF -> THREE_SEC
        THREE_SEC -> TEN_SEC
        TEN_SEC -> OFF
    }

    companion object {
        fun fromSeconds(seconds: Int): TimerDuration =
            entries.firstOrNull { it.seconds == seconds } ?: OFF
    }
}

data class XYCamConfig(
    val outputMode: OutputMode = OutputMode.DUAL,
    val captureMode: CaptureMode = CaptureMode.PHOTO,
    val videoResolution: VideoResolution = VideoResolution.UHD_4K,
    val videoFps: VideoFps = VideoFps.FPS_30,
    val videoCodec: VideoCodec = VideoCodec.HEVC,
    val bitrateQuality: BitrateQuality = BitrateQuality.HIGH,
    val videoStabilization: Boolean = true,
    val jpegQuality: Int = 95,
    val mirrorFrontCamera: Boolean = true,
    val shutterSound: Boolean = true,
    val recordAudio: Boolean = true,
    val audioSource: AudioSourceOption = AudioSourceOption.CAMCORDER,
    val compositionGuide: CompositionGuide = CompositionGuide.OFF,
    val frameGuideStyle: FrameGuideStyle = FrameGuideStyle.DIMMED,
    val previewLayout: PreviewLayout = PreviewLayout.OVERLAY,
    val horizonLevelEnabled: Boolean = false,
    val keepScreenOn: Boolean = true,
    val volumeAction: VolumeAction = VolumeAction.SHUTTER,
    val timerDuration: TimerDuration = TimerDuration.OFF,
    val dualFolderMode: DualFolderMode = DualFolderMode.SINGLE_FOLDER,
    val flashMode: FlashMode = FlashMode.OFF,
    val useFrontCamera: Boolean = false
) {
    fun resolutionPillLabel(): String = "${videoResolution.shortLabel} ${videoFps.value}fps"
}
