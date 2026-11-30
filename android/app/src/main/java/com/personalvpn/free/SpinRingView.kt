package com.personalvpn.free

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SweepGradient
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * The two thin arc rings around the power orb (mockup: conic-gradient,
 * masked to a 2–3px circle, counter-rotating). A SweepGradient is the
 * Android twin of CSS conic-gradient, so this draws two "comet" arcs with
 * transparent gaps and spins forever.
 */
class SpinRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 1 = clockwise, -1 = counter-clockwise (the inner ring). */
    var spinDirection: Float = 1f
        set(value) {
            field = value
            rotationAnimator?.cancel()
            startSpinning()
        }

    var spinDurationMs: Long = 9_000L

    private val density = resources.displayMetrics.density
    private val strokeWidth = 3f * density
    private val arcColor = Color.parseColor("#A6E22E")
    private val arcBright = Color.parseColor("#C7F25A")

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = this@SpinRingView.strokeWidth
    }
    private val oval = RectF()
    private var spinning = false
    private var rotationAnimator: ObjectAnimator? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = strokeWidth / 2f + 1f
        oval.set(inset, inset, w - inset, h - inset)
        paint.shader = SweepGradient(
            w / 2f, h / 2f,
            intArrayOf(
                Color.TRANSPARENT, arcColor, Color.TRANSPARENT,
                Color.TRANSPARENT, arcBright, Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.14f, 0.36f, 0.52f, 0.82f, 1f)
        )
        alpha = 0.62f
        if (!spinning) startSpinning()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawOval(oval, paint)
    }

    private fun startSpinning() {
        spinning = true
        rotationAnimator?.cancel()
        val end = 360f * spinDirection
        rotationAnimator = ObjectAnimator.ofFloat(this, View.ROTATION, 0f, end).apply {
            duration = spinDurationMs
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        rotationAnimator?.cancel()
        spinning = false
    }
}
