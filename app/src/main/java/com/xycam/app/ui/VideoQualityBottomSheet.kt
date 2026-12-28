package com.xycam.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.xycam.app.R
import com.xycam.app.databinding.SheetVideoQualityBinding
import com.xycam.app.media.VideoQualityEvaluator
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution

/**
 * Lightweight bottom-anchored sheet for picking Video Resolution and Frame Rate.
 * Keeps changes live without closing the sheet; supports swipe down, outside tap, and back press.
 */
class VideoQualityBottomSheet(
    context: Context,
    private val onResolutionSelected: (VideoResolution) -> Unit,
    private val onFpsSelected: (VideoFps) -> Unit
) : Dialog(context) {

    private val binding = SheetVideoQualityBinding.inflate(LayoutInflater.from(context))
    private var isBusy = false
    private var dragStartY = 0f
    private var isSwipingDown = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(binding.root)
        setCancelable(true)
        setCanceledOnTouchOutside(true)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.55f)
        }

        setupSwipeToDismiss()
        setupClickListeners()
    }

    private fun setupSwipeToDismiss() {
        val dismissThresholdPx = 72f * context.resources.displayMetrics.density
        binding.sheetContainer.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartY = event.rawY
                    isSwipingDown = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - dragStartY
                    if (dy > 12f) {
                        isSwipingDown = true
                        v.translationY = dy
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isSwipingDown) {
                        val dy = event.rawY - dragStartY
                        if (dy >= dismissThresholdPx) {
                            dismiss()
                        } else {
                            v.animate().translationY(0f).setDuration(140L).start()
                        }
                        isSwipingDown = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    private fun setupClickListeners() {
        binding.btnRes720.setOnClickListener {
            if (!isBusy && it.isEnabled) onResolutionSelected(VideoResolution.HD_720P)
        }
        binding.btnRes1080.setOnClickListener {
            if (!isBusy && it.isEnabled) onResolutionSelected(VideoResolution.FHD_1080P)
        }
        binding.btnRes4K.setOnClickListener {
            if (!isBusy && it.isEnabled) onResolutionSelected(VideoResolution.UHD_4K)
        }
        binding.btnFps30.setOnClickListener {
            if (!isBusy && it.isEnabled) onFpsSelected(VideoFps.FPS_30)
        }
        binding.btnFps60.setOnClickListener {
            if (!isBusy && it.isEnabled) onFpsSelected(VideoFps.FPS_60)
        }
    }

    fun setBusy(busy: Boolean) {
        isBusy = busy
        binding.sheetContainer.alpha = if (busy) 0.7f else 1f
    }

    fun render(state: VideoQualityEvaluator.SheetState) {
        val resMap = state.resolutionOptions.associateBy { it.resolution }
        styleResolutionSegment(
            container = binding.btnRes720,
            title = binding.tvRes720Title,
            sub = binding.tvRes720Sub,
            opt = resMap[VideoResolution.HD_720P],
            selected = state.activeResolution == VideoResolution.HD_720P
        )
        styleResolutionSegment(
            container = binding.btnRes1080,
            title = binding.tvRes1080Title,
            sub = binding.tvRes1080Sub,
            opt = resMap[VideoResolution.FHD_1080P],
            selected = state.activeResolution == VideoResolution.FHD_1080P
        )
        styleResolutionSegment(
            container = binding.btnRes4K,
            title = binding.tvRes4KTitle,
            sub = binding.tvRes4KSub,
            opt = resMap[VideoResolution.UHD_4K],
            selected = state.activeResolution == VideoResolution.UHD_4K
        )

        val fpsMap = state.fpsOptions.associateBy { it.fps }
        styleFpsSegment(
            view = binding.btnFps30,
            opt = fpsMap[VideoFps.FPS_30],
            selected = state.activeFps == VideoFps.FPS_30
        )
        styleFpsSegment(
            view = binding.btnFps60,
            opt = fpsMap[VideoFps.FPS_60],
            selected = state.activeFps == VideoFps.FPS_60
        )

        if (!state.disabledExplanation.isNullOrBlank()) {
            binding.tvDisabledReason.text = state.disabledExplanation
            binding.tvDisabledReason.visibility = View.VISIBLE
        } else {
            binding.tvDisabledReason.visibility = View.GONE
        }

        val dimLine = state.dimensionReport.summaryLine
        if (!dimLine.isNullOrBlank()) {
            binding.tvActualDimensions.text = dimLine
            binding.tvActualDimensions.visibility = View.VISIBLE
        } else {
            binding.tvActualDimensions.visibility = View.GONE
        }

        binding.tvEstimatedSize.text = state.estimatedSizeText
    }

    private fun styleResolutionSegment(
        container: View,
        title: TextView,
        sub: TextView,
        opt: VideoQualityEvaluator.ResolutionOptionState?,
        selected: Boolean
    ) {
        val enabled = opt?.enabled == true
        container.isEnabled = enabled
        container.alpha = if (enabled) 1f else 0.35f
        sub.text = opt?.subtitle ?: sub.text

        if (selected && enabled) {
            container.setBackgroundResource(R.drawable.bg_orientation_active)
            title.setTextColor(Color.BLACK)
            sub.setTextColor(Color.argb(200, 0, 0, 0))
        } else {
            container.setBackgroundResource(R.drawable.bg_orientation_inactive)
            title.setTextColor(Color.WHITE)
            sub.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        }
    }

    private fun styleFpsSegment(
        view: TextView,
        opt: VideoQualityEvaluator.FpsOptionState?,
        selected: Boolean
    ) {
        val enabled = opt?.enabled == true
        view.isEnabled = enabled
        view.alpha = if (enabled) 1f else 0.35f

        if (selected && enabled) {
            view.setBackgroundResource(R.drawable.bg_orientation_active)
            view.setTextColor(Color.BLACK)
        } else {
            view.setBackgroundResource(R.drawable.bg_orientation_inactive)
            view.setTextColor(Color.WHITE)
        }
    }
}
