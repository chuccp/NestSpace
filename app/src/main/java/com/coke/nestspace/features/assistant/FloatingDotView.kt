package com.coke.nestspace.features.assistant

import android.animation.ValueAnimator
import com.coke.nestspace.core.i18n.AppLanguage
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.min

internal class DotView(context: Context) : View(context) {

        var dotColor: Int = FloatingDotSettings.DEFAULT_HOST_COLOR
            set(value) {
                field = value
                invalidate()
            }

        var unreadTaskCount: Int = 0
            set(value) {
                field = value.coerceAtLeast(0)
                updateContentDescription()
                invalidate()
            }

        var isSpeaking: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                if (value) startSpeakingPulse() else stopSpeakingPulse()
                updateContentDescription()
                invalidate()
            }

        private fun updateContentDescription() {
            contentDescription = when {
                isSpeaking && unreadTaskCount > 0 -> AppLanguage.tr(
                    "AI 工具正在朗读，${unreadTaskCount.coerceAtMost(99)} 个后台任务已完成",
                    "AI tools are reading aloud; " +
                        "${unreadTaskCount.coerceAtMost(99)} background tasks finished"
                )
                isSpeaking -> AppLanguage.tr(
                    "AI 工具正在朗读，打开工具可停止",
                    "AI tools are reading aloud; open tools to stop"
                )
                unreadTaskCount > 0 -> {
                    AppLanguage.tr(
                        "AI 工具，${unreadTaskCount.coerceAtMost(99)} 个后台任务已完成",
                        "AI tools, ${unreadTaskCount.coerceAtMost(99)} background tasks finished"
                    )
                }
                else -> {
                    AppLanguage.tr("AI 工具", "AI tools")
                }
            }
        }

        var onTap: (() -> Unit)? = null
        var onDrag: ((Float, Float) -> Unit)? = null
        var onDragEnd: (() -> Unit)? = null

        private val density = resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB3261E.toInt()
            style = Paint.Style.FILL
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = 10f * density
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var dragging = false
        private var speakingPulse = 0f
        private var speakingAnimator: ValueAnimator? = null

        init {
            isClickable = true
            contentDescription = AppLanguage.tr("AI 工具", "AI tools")
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    dragging = false
                    animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (!dragging &&
                        (abs(event.rawX - downRawX) > touchSlop ||
                            abs(event.rawY - downRawY) > touchSlop)
                    ) {
                        dragging = true
                    }
                    if (dragging) onDrag?.invoke(dx, dy)
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (dragging) {
                        onDragEnd?.invoke()
                    } else {
                        performClick()
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (dragging) onDragEnd?.invoke()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean {
            super.performClick()
            onTap?.invoke()
            return true
        }

        private fun startSpeakingPulse() {
            if (speakingAnimator != null) return
            speakingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_050L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    speakingPulse = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopSpeakingPulse() {
            speakingAnimator?.cancel()
            speakingAnimator = null
            speakingPulse = 0f
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isSpeaking) startSpeakingPulse()
        }

        override fun onDetachedFromWindow() {
            stopSpeakingPulse()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val side = min(width, height).toFloat() - 6f * density
            val corner = 13f * density
            val bounds = RectF(
                cx - side / 2f,
                cy - side / 2f,
                cx + side / 2f,
                cy + side / 2f
            )

            glowPaint.color = ColorUtils.setAlphaComponent(
                dotColor,
                60 + (speakingPulse * 75f).toInt()
            )
            val glowExpansion = (3f + speakingPulse * 3f) * density
            canvas.drawRoundRect(
                RectF(
                    bounds.left - glowExpansion,
                    bounds.top - glowExpansion,
                    bounds.right + glowExpansion,
                    bounds.bottom + glowExpansion
                ),
                corner + glowExpansion,
                corner + glowExpansion,
                glowPaint
            )

            fillPaint.shader = RadialGradient(
                cx - side * 0.24f,
                cy - side * 0.24f,
                side * 0.95f,
                intArrayOf(
                    ColorUtils.blendARGB(dotColor, Color.WHITE, 0.30f),
                    dotColor,
                    ColorUtils.blendARGB(dotColor, Color.BLACK, 0.18f)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(bounds, corner, corner, fillPaint)
            fillPaint.shader = null

            iconPaint.strokeWidth = side * 0.055f
            if (isSpeaking) {
                drawSpeaker(canvas, cx, cy, side)
            } else {
                drawToolGrid(canvas, cx, cy, side)
            }
            if (unreadTaskCount > 0) {
                drawUnreadBadge(canvas, bounds)
            }
        }

        private fun drawToolGrid(canvas: Canvas, cx: Float, cy: Float, side: Float) {
            val offset = side * 0.17f
            val itemSide = side * 0.19f
            listOf(
                cx - offset to cy - offset,
                cx + offset to cy - offset,
                cx - offset to cy + offset,
                cx + offset to cy + offset
            ).forEach { (x, y) ->
                canvas.drawRoundRect(
                    RectF(
                        x - itemSide / 2f,
                        y - itemSide / 2f,
                        x + itemSide / 2f,
                        y + itemSide / 2f
                    ),
                    itemSide * 0.22f,
                    itemSide * 0.22f,
                    iconPaint
                )
            }
        }

        private fun drawSpeaker(canvas: Canvas, cx: Float, cy: Float, side: Float) {
            val bodyLeft = cx - side * 0.27f
            val bodyRight = cx - side * 0.10f
            val bodyTop = cy - side * 0.12f
            val bodyBottom = cy + side * 0.12f
            canvas.drawRoundRect(
                RectF(bodyLeft, bodyTop, bodyRight, bodyBottom),
                side * 0.035f,
                side * 0.035f,
                iconPaint
            )
            val cone = android.graphics.Path().apply {
                moveTo(bodyRight, bodyTop)
                lineTo(cx + side * 0.06f, cy - side * 0.31f)
                lineTo(cx + side * 0.06f, cy + side * 0.31f)
                lineTo(bodyRight, bodyBottom)
                close()
            }
            canvas.drawPath(cone, iconPaint)
            canvas.drawArc(
                cx - side * 0.01f,
                cy - side * 0.18f,
                cx + side * 0.30f,
                cy + side * 0.18f,
                -55f,
                110f,
                false,
                iconPaint
            )
            canvas.drawArc(
                cx - side * 0.01f,
                cy - side * 0.31f,
                cx + side * 0.45f,
                cy + side * 0.31f,
                -55f,
                110f,
                false,
                iconPaint
            )
        }

        private fun drawUnreadBadge(canvas: Canvas, bounds: RectF) {
            val label = if (unreadTaskCount > 99) "99+" else unreadTaskCount.toString()
            badgeTextPaint.textSize =
                if (label.length >= 2) 8f * density else 10f * density
            val badgeHeight = 18f * density
            val badgeWidth = maxOf(
                badgeHeight,
                badgeTextPaint.measureText(label) + 8f * density
            )
            val left = bounds.left + 1f * density
            val top = bounds.top + 1f * density
            canvas.drawRoundRect(
                RectF(left, top, left + badgeWidth, top + badgeHeight),
                badgeHeight / 2f,
                badgeHeight / 2f,
                badgePaint
            )
            val baseline = top + badgeHeight / 2f -
                (badgeTextPaint.ascent() + badgeTextPaint.descent()) / 2f
            canvas.drawText(
                label,
                left + badgeWidth / 2f,
                baseline,
                badgeTextPaint
            )
        }
    }
