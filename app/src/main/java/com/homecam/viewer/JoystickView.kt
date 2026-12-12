package com.homecam.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/** 둥근 방향 조이스틱. 8방향 (대각: upleft, upright, downleft, downright). 떼면 null */
class JoystickView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onDirection: ((String?) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0x55FFFFFF
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDFFFFFF.toInt() }
    private val arrowActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF5B9BFF.toInt() }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x66FFFFFF
    }

    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var knobR = 0f
    private var knobX = 0f
    private var knobY = 0f
    private var dir: String? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        // 남은 공간에 맞춰 크기 결정 (최대 지름 170dp)
        radius = min(min(w, h) / 2f, 85 * density) - rimPaint.strokeWidth
        knobR = radius * 0.34f
        knobX = cx
        knobY = cy
        // 둘레에 은은한 파란 빛
        glowPaint.shader = RadialGradient(
            cx, cy, radius * 1.35f,
            intArrayOf(0x405B9BFF, 0x405B9BFF, 0x00000000), floatArrayOf(0f, 0.72f, 1f), Shader.TileMode.CLAMP,
        )
        basePaint.shader = RadialGradient(
            cx, cy - radius * 0.3f, radius * 1.3f,
            intArrayOf(0xFF3A4A5E.toInt(), 0xFF1B2532.toInt()), null, Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, radius * 1.35f, glowPaint)
        canvas.drawCircle(cx, cy, radius, basePaint)
        canvas.drawCircle(cx, cy, radius, rimPaint)
        val a = radius * 0.11f
        val d = radius * 0.72f
        val dd = dir ?: ""
        drawArrow(canvas, cx, cy - d, 0f, -1f, a, dd.startsWith("up"))
        drawArrow(canvas, cx, cy + d, 0f, 1f, a, dd.startsWith("down"))
        drawArrow(canvas, cx - d, cy, -1f, 0f, a, dd.endsWith("left"))
        drawArrow(canvas, cx + d, cy, 1f, 0f, a, dd.endsWith("right"))
        knobPaint.shader = RadialGradient(
            knobX - knobR * 0.3f, knobY - knobR * 0.4f, knobR * 1.4f,
            intArrayOf(0xFF8A97A8.toInt(), 0xFF46546A.toInt()), null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(knobX, knobY, knobR, knobPaint)
        canvas.drawCircle(knobX, knobY, knobR, knobRim)
    }

    private fun drawArrow(c: Canvas, x: Float, y: Float, dx: Float, dy: Float, s: Float, on: Boolean) {
        // 삼각형: 꼭짓점이 (dx,dy) 방향
        val p = Path()
        p.moveTo(x + dx * s, y + dy * s)
        p.lineTo(x - dx * s * 0.6f - dy * s, y - dy * s * 0.6f + dx * s)
        p.lineTo(x - dx * s * 0.6f + dy * s, y - dy * s * 0.6f - dx * s)
        p.close()
        c.drawPath(p, if (on) arrowActive else arrowPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                // 원 바깥 빈 곳을 누른 건 무시
                if (e.actionMasked == MotionEvent.ACTION_DOWN && hypot(e.x - cx, e.y - cy) > radius) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                var dx = e.x - cx
                var dy = e.y - cy
                val dist = hypot(dx, dy)
                val max = radius - knobR
                if (dist > max) {
                    dx = dx / dist * max
                    dy = dy / dist * max
                }
                knobX = cx + dx
                knobY = cy + dy
                // 8칸 (45도씩): 오른쪽부터 반시계 방향
                val newDir = if (dist < radius * 0.25f) null
                else DIRS[((Math.toDegrees(atan2(-dy.toDouble(), dx.toDouble())) + 360 + 22.5) / 45).toInt() % 8]
                setDir(newDir)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                knobX = cx
                knobY = cy
                setDir(null)
                invalidate()
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun setDir(d: String?) {
        if (d == dir) return
        dir = d
        onDirection?.invoke(d)
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    companion object {
        private val DIRS = arrayOf("right", "upright", "up", "upleft", "left", "downleft", "down", "downright")
    }
}
