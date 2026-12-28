package com.openrunpod.intervals.overlay

import com.openrunpod.ui.localized
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.openrunpod.intervals.ui.AppColorPalette
import kotlin.math.abs

/** IntervalsGym's draggable overlay layout and urgency animation. */
internal class RunningWorkoutOverlay(
    context: Context,
    onOpen: () -> Unit,
    onAction: () -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val titleView = textView(context, 12f, AppColorPalette.OVERLAY_TEXT)
    private val timeView = textView(context, 24f, AppColorPalette.OVERLAY_TEXT)
    private val targetView = textView(context, 11f, AppColorPalette.OVERLAY_TEXT_MUTED).apply { setLineSpacing(2f, 1f) }
    private val actionButton = Button(context).apply {
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(AppColorPalette.BACKGROUND.toInt())
        background = roundedBackground(AppColorPalette.HIGHLIGHT, 24f)
        minHeight = 58
        minWidth = 0
        setPadding(14, 0, 14, 0)
        setOnClickListener { onAction() }
    }
    private val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(18, 12, 18, 6)
        elevation = 10f
        setOnClickListener { onOpen() }
        addView(titleView, textParams())
        addView(timeView, textParams())
        addView(targetView, textParams())
        addView(Space(context), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(actionButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 })
    }
    private val params = WindowManager.LayoutParams(
        360, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 24
        y = 180
        title = localized("러닝 운동", "Running workout")
    }
    private var attached = false
    private var urgent = false
    private var blinking = false
    private var content: RunningOverlayContent? = null
    private val blink = object : Runnable {
        override fun run() {
            if (!attached || !urgent) return
            blinking = !blinking
            updateBackground()
            handler.postDelayed(this, 250)
        }
    }

    init {
        installDragHandler(ViewConfiguration.get(context).scaledTouchSlop)
        updateBackground()
    }

    fun show(current: RunningOverlayContent) {
        if (!attached) {
            attached = runCatching { windowManager.addView(view, params) }.isSuccess
            if (!attached) return
        }
        if (current == content) return
        content = current
        titleView.visibility = if (current.lastBlock) View.VISIBLE else View.GONE
        titleView.text = localized("완료", "Done")
        timeView.visibility = if (current.timeText.isBlank()) View.GONE else View.VISIBLE
        timeView.text = current.timeText
        targetView.visibility = if (current.details.isBlank()) View.GONE else View.VISIBLE
        targetView.text = current.details
        actionButton.text = current.action
        if (urgent != current.urgent) {
            urgent = current.urgent
            handler.removeCallbacks(blink)
            blinking = false
            updateBackground()
            if (urgent) handler.post(blink)
        }
    }

    fun hide() {
        if (!attached && content == null) return
        handler.removeCallbacks(blink)
        urgent = false
        blinking = false
        content = null
        if (attached) {
            runCatching { windowManager.removeView(view) }
            attached = false
        }
        updateBackground()
    }

    private fun updateBackground() {
        val color = if (blinking) AppColorPalette.OVERLAY_URGENT_BACKGROUND else AppColorPalette.OVERLAY_BACKGROUND
        view.background = roundedBackground(color, 36f)
    }

    private fun installDragHandler(touchSlop: Int) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) dragging = true
                    if (dragging) {
                        val display = windowManager.currentWindowMetrics.bounds
                        params.x = (startX + dx).toInt().coerceIn(0, (display.width() - params.width).coerceAtLeast(0))
                        params.y = (startY + dy).toInt().coerceIn(0, (display.height() - params.height).coerceAtLeast(0))
                        if (attached) runCatching { windowManager.updateViewLayout(touchedView, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) touchedView.performClick()
            }
            true
        }
    }

    private fun textView(context: Context, size: Float, color: Long) = TextView(context).apply {
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(color.toInt())
        gravity = Gravity.CENTER
    }

    private fun textParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun roundedBackground(color: Long, radius: Float) = GradientDrawable().apply {
        setColor(color.toInt())
        cornerRadius = radius
    }
}
