package com.xycam.app.ui

import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.xycam.app.R
import com.xycam.app.camera.CameraCapabilityResolver
import com.xycam.app.databinding.ActivitySettingsBinding
import com.xycam.app.media.EncoderCapabilityChecker
import com.xycam.app.settings.AudioSourceOption
import com.xycam.app.settings.BitrateQuality
import com.xycam.app.settings.CompositionGuide
import com.xycam.app.settings.DualFolderMode
import com.xycam.app.settings.FrameGuideStyle
import com.xycam.app.settings.PreviewLayout
import com.xycam.app.settings.SettingsRepository
import com.xycam.app.settings.TimerDuration
import com.xycam.app.settings.VideoCodec
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution
import com.xycam.app.settings.VolumeAction

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repo: SettingsRepository
    private val encoderChecker by lazy { EncoderCapabilityChecker() }
    private val cameraResolver by lazy { CameraCapabilityResolver(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        repo = SettingsRepository.getInstance(this)
        binding.btnBack.setOnClickListener { finish() }

        renderSettings()
    }

    private fun renderSettings() {
        val container = binding.settingsContent
        container.removeAllViews()
        val cfg = repo.current

        // A. Video
        addSectionHeader(container, "Video")
        val videoCard = createCard(container)
        addChoiceRow(
            parent = videoCard,
            title = "Resolution",
            value = cfg.videoResolution.displayName,
            options = VideoResolution.entries.map { it.displayName },
            selectedIndex = VideoResolution.entries.indexOf(cfg.videoResolution)
        ) { idx ->
            repo.setVideoResolution(VideoResolution.entries[idx])
            renderSettings()
        }
        addDivider(videoCard)
        addChoiceRow(
            parent = videoCard,
            title = "Frame Rate",
            value = cfg.videoFps.label,
            options = VideoFps.entries.map { it.label },
            selectedIndex = VideoFps.entries.indexOf(cfg.videoFps)
        ) { idx ->
            repo.setVideoFps(VideoFps.entries[idx])
            renderSettings()
        }
        addDivider(videoCard)
        addChoiceRow(
            parent = videoCard,
            title = "Video Codec",
            value = cfg.videoCodec.displayName,
            options = VideoCodec.entries.map { it.displayName },
            selectedIndex = VideoCodec.entries.indexOf(cfg.videoCodec)
        ) { idx ->
            repo.setVideoCodec(VideoCodec.entries[idx])
            renderSettings()
        }
        addDivider(videoCard)
        addChoiceRow(
            parent = videoCard,
            title = "Bitrate / Quality",
            value = cfg.bitrateQuality.displayName,
            options = BitrateQuality.entries.map { it.displayName },
            selectedIndex = BitrateQuality.entries.indexOf(cfg.bitrateQuality)
        ) { idx ->
            repo.setBitrateQuality(BitrateQuality.entries[idx])
            renderSettings()
        }
        addDivider(videoCard)
        addSwitchRow(
            parent = videoCard,
            title = "Video Stabilization (EIS / OIS)",
            subtitle = "Automatically adjusts if unsupported at 60fps",
            checked = cfg.videoStabilization
        ) { checked ->
            repo.setVideoStabilization(checked)
        }

        // B. Photo
        addSectionHeader(container, "Photo")
        val photoCard = createCard(container)
        val jpegOptions = listOf(85, 90, 95, 100)
        addChoiceRow(
            parent = photoCard,
            title = "JPEG Quality",
            value = "${cfg.jpegQuality}%",
            options = jpegOptions.map { if (it == 95) "95% (Default)" else "$it%" },
            selectedIndex = jpegOptions.indexOf(cfg.jpegQuality).coerceAtLeast(2)
        ) { idx ->
            repo.setJpegQuality(jpegOptions[idx])
            renderSettings()
        }
        addDivider(photoCard)
        addSwitchRow(
            parent = photoCard,
            title = "Mirror Front Camera",
            subtitle = "Save front-facing photos & videos mirrored",
            checked = cfg.mirrorFrontCamera
        ) { repo.setMirrorFrontCamera(it) }
        addDivider(photoCard)
        addSwitchRow(
            parent = photoCard,
            title = "Shutter Sound",
            subtitle = "Play camera shutter audio cue",
            checked = cfg.shutterSound
        ) { repo.setShutterSound(it) }

        // C. Audio (Video)
        addSectionHeader(container, "Audio")
        val audioCard = createCard(container)
        addSwitchRow(
            parent = audioCard,
            title = "Record Audio",
            subtitle = "Shared single 48kHz AAC track for X & Y",
            checked = cfg.recordAudio
        ) { repo.setRecordAudio(it) }
        addDivider(audioCard)
        addChoiceRow(
            parent = audioCard,
            title = "Audio Source",
            value = cfg.audioSource.displayName,
            options = AudioSourceOption.entries.map { it.displayName },
            selectedIndex = AudioSourceOption.entries.indexOf(cfg.audioSource)
        ) { idx ->
            repo.setAudioSource(AudioSourceOption.entries[idx])
            renderSettings()
        }

        // D. Viewfinder & Composition Guides
        addSectionHeader(container, "Viewfinder and guides")
        val viewCard = createCard(container)
        addChoiceRow(
            parent = viewCard,
            title = "Preview layout",
            value = cfg.previewLayout.displayName,
            options = PreviewLayout.entries.map { it.displayName },
            selectedIndex = PreviewLayout.entries.indexOf(cfg.previewLayout)
        ) { idx ->
            repo.setPreviewLayout(PreviewLayout.entries[idx])
            renderSettings()
        }
        addDivider(viewCard)
        addChoiceRow(
            parent = viewCard,
            title = "Composition Guide",
            value = cfg.compositionGuide.displayName,
            options = CompositionGuide.entries.map { it.displayName },
            selectedIndex = CompositionGuide.entries.indexOf(cfg.compositionGuide)
        ) { idx ->
            repo.setCompositionGuide(CompositionGuide.entries[idx])
            renderSettings()
        }
        addDivider(viewCard)
        addChoiceRow(
            parent = viewCard,
            title = "Frame Guide Style",
            value = cfg.frameGuideStyle.displayName,
            options = FrameGuideStyle.entries.map { it.displayName },
            selectedIndex = FrameGuideStyle.entries.indexOf(cfg.frameGuideStyle)
        ) { idx ->
            repo.setFrameGuideStyle(FrameGuideStyle.entries[idx])
            renderSettings()
        }
        addDivider(viewCard)
        addSwitchRow(
            parent = viewCard,
            title = "Horizon Level Indicator",
            subtitle = "Turns green when level at 0°",
            checked = cfg.horizonLevelEnabled
        ) { repo.setHorizonLevelEnabled(it) }
        addDivider(viewCard)
        addSwitchRow(
            parent = viewCard,
            title = "Keep Screen On",
            subtitle = "Prevent sleep while viewfinder is open",
            checked = cfg.keepScreenOn
        ) { repo.setKeepScreenOn(it) }

        // E. Controls & Utilities
        addSectionHeader(container, "Controls")
        val ctrlCard = createCard(container)
        addChoiceRow(
            parent = ctrlCard,
            title = "Volume Button Action",
            value = cfg.volumeAction.displayName,
            options = VolumeAction.entries.map { it.displayName },
            selectedIndex = VolumeAction.entries.indexOf(cfg.volumeAction)
        ) { idx ->
            repo.setVolumeAction(VolumeAction.entries[idx])
            renderSettings()
        }
        addDivider(ctrlCard)
        addChoiceRow(
            parent = ctrlCard,
            title = "Default Timer",
            value = cfg.timerDuration.label,
            options = TimerDuration.entries.map { it.label },
            selectedIndex = TimerDuration.entries.indexOf(cfg.timerDuration)
        ) { idx ->
            repo.setTimerDuration(TimerDuration.entries[idx])
            renderSettings()
        }

        // F. Storage & File Naming
        addSectionHeader(container, "Storage and privacy")
        val storageCard = createCard(container)
        addChoiceRow(
            parent = storageCard,
            title = "Dual output folders",
            value = "${cfg.dualFolderMode.displayName}\n${cfg.dualFolderMode.description}",
            options = DualFolderMode.entries.map { "${it.displayName} (${it.description})" },
            selectedIndex = DualFolderMode.entries.indexOf(cfg.dualFolderMode)
        ) { idx ->
            repo.setDualFolderMode(DualFolderMode.entries[idx])
            renderSettings()
        }
        addDivider(storageCard)
        addInfoRow(
            parent = storageCard,
            title = "Privacy",
            body = getString(R.string.privacy_note)
        )

        // G. Hardware & Diagnostics (Read-Only)
        addSectionHeader(container, "Hardware diagnostics")
        val diagCard = createCard(container)
        addInfoRow(
            parent = diagCard,
            title = "Video Encoder Capabilities",
            body = encoderChecker.buildEncoderDiagnosticsSummary()
        )
        addDivider(diagCard)
        addInfoRow(
            parent = diagCard,
            title = "Detected Camera Lenses",
            body = cameraResolver.buildLensDiagnosticsSummary()
        )
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private fun addSectionHeader(parent: LinearLayout, title: String) {
        val tv = TextView(this).apply {
            text = title
            setTextColor(ContextCompat.getColor(context, R.color.accent_amber))
            textSize = 12f
            letterSpacing = 0.08f
            setPadding(dp(4), dp(18), dp(4), dp(8))
        }
        parent.addView(tv)
    }

    private fun createCard(parent: LinearLayout): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_settings_card)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        parent.addView(card)
        return card
    }

    private fun addDivider(card: LinearLayout) {
        val div = View(this).apply {
            setBackgroundColor(ContextCompat.getColor(context, R.color.divider_subtle))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
            }
        }
        card.addView(div)
    }

    private fun addChoiceRow(
        parent: LinearLayout,
        title: String,
        value: String,
        options: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)
            setBackgroundResource(outVal.resourceId)
            setOnClickListener {
                AlertDialog.Builder(this@SettingsActivity, R.style.Theme_XYCam_Dialog)
                    .setTitle(title)
                    .setSingleChoiceItems(options.toTypedArray(), selectedIndex) { dialog, which ->
                        dialog.dismiss()
                        onSelected(which)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
        }
        val tvValue = TextView(this).apply {
            text = value
            setTextColor(ContextCompat.getColor(context, R.color.accent_amber))
            textSize = 13f
            setPadding(0, dp(3), 0, 0)
        }
        row.addView(tvTitle)
        row.addView(tvValue)
        parent.addView(row)
    }

    private fun addSwitchRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
        }
        val tvSub = TextView(this).apply {
            text = subtitle
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 12f
            setPadding(0, dp(2), dp(12), 0)
        }
        textCol.addView(tvTitle)
        textCol.addView(tvSub)

        val toggle = SwitchCompat(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }

        row.setOnClickListener { toggle.isChecked = !toggle.isChecked }
        row.addView(textCol)
        row.addView(toggle)
        parent.addView(row)
    }

    private fun addInfoRow(parent: LinearLayout, title: String, body: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        val tvBody = TextView(this).apply {
            text = body
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        }
        row.addView(tvTitle)
        row.addView(tvBody)
        parent.addView(row)
    }
}
