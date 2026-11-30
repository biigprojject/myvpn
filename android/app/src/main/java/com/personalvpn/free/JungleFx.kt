package com.personalvpn.free

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * The living part of the jungle.
 *
 * One canvas draws two layers:
 *   • fireflies — small lime dots that drift slowly and blink;
 *   • leaves     — darker leaves that fall, sway and turn on their way down.
 *
 * It is deliberately cheap (four Paints, no bitmaps, no views) and it stops
 * asking for frames when the phone has animations switched off in accessibility
 * settings, so nobody gets motion they asked not to see.
 */
class JungleFx @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private class Spark(
        var x: Float, var y: Float, var vx: Float, var vy: Float,
        var r: Float, var phase: Float
    )

    private class Leaf(
        var x: Float, var y: Float, var vx: Float, var vy: Float,
        var rot: Float, var vr: Float, var size: Float, var phase: Float
    )

    private val sparks = ArrayList<Spark>(24)
    private val leaves = ArrayList<Leaf>(8)

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(30, 143, 209, 79)
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 186, 240, 130)
    }
    private val leafPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 34, 72, 27)
    }
    private val veinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(80, 143, 209, 79)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }

    private var seeded = false
    private var lastFrame = 0L

    private fun seed(w: Int, h: Int) {
        if (seeded || w <= 0 || h <= 0) return
        seeded = true
        val rnd = Random(7)
        repeat(24) {
            sparks.add(
                Spark(
                    rnd.nextFloat() * w,
                    rnd.nextFloat() * h,
                    (rnd.nextFloat() - 0.5f) * 0.20f,
                    (rnd.nextFloat() - 0.5f) * 0.20f,
                    0.9f + rnd.nextFloat() * 1.4f,
                    rnd.nextFloat() * 6.283f
                )
            )
        }
        repeat(8) {
            leaves.add(
                Leaf(
                    rnd.nextFloat() * w,
                    -rnd.nextFloat() * h,
                    (rnd.nextFloat() - 0.5f) * 0.18f,
                    0.16f + rnd.nextFloat() * 0.30f,
                    rnd.nextFloat() * 360f,
                    (rnd.nextFloat() - 0.5f) * 0.5f,
                    5f + rnd.nextFloat() * 5.5f,
                    rnd.nextFloat() * 6.283f
                )
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        seed(width, height)

        val now = System.nanoTime()
        var step = if (lastFrame == 0L) 0f else (now - lastFrame) / 16_666_666f
        lastFrame = now
        if (step > 3f) step = 3f

        for (s in sparks) {
            s.x += s.vx * step
            s.y += s.vy * step
            s.phase += 0.016f * step
            if (s.x < 0f) s.x = w else if (s.x > w) s.x = 0f
            if (s.y < 0f) s.y = h else if (s.y > h) s.y = 0f
            val blink = 0.42f + sin(s.phase) * 0.30f
            glowPaint.alpha = (blink * 46).toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.r * 4.2f, glowPaint)
            corePaint.alpha = (blink * 220).toInt().coerceIn(0, 255)
            canvas.drawCircle(s.x, s.y, s.r, corePaint)
        }

        for (lf in leaves) {
            lf.x += (lf.vx + sin(lf.phase) * 0.10f) * step
            lf.y += lf.vy * step
            lf.rot += lf.vr * step
            lf.phase += 0.02f * step
            if (lf.y > h + 24f) {
                lf.y = -24f
                lf.x = (lf.x * 7f + 40f) % w
            }
            canvas.save()
            canvas.translate(lf.x, lf.y)
            canvas.rotate(lf.rot)
            canvas.drawOval(-lf.size, -lf.size * 0.58f, lf.size, lf.size * 0.58f, leafPaint)
            canvas.drawLine(-lf.size, 0f, lf.size, 0f, veinPaint)
            canvas.restore()
        }

        val motion = if (Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled() else true
        if (motion) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        lastFrame = 0L
        super.onDetachedFromWindow()
    }
}
