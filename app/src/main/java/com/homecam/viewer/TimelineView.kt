package com.homecam.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * 하루(0~24시) 타임라인. 가운데 선이 지금 보는 시각이고, 손가락으로 끌어 시각을 옮김.
 * 두 손가락으로 벌리고 오므리면 확대/축소 (10분 ~ 24시간).
 * 녹화 구간 = 옅은 칸 (초록 홈어시스턴트, 파랑 SD카드), 그 위에 움직임 막대(주황).
 */
class TimelineView(ctx: Context) : View(ctx) {

    class Seg(val start: Int, val end: Int, val ha: Boolean)

    var segs: List<Seg> = emptyList()
        set(v) { field = v; invalidate() }

    /** 그날 움직임 (10초 칸 8640개), 없으면 null */
    var motion: ByteArray? = null
        set(v) { field = v; invalidate() }

    /** 가운데 선의 시각 (그날 0시부터 초) */
    var time = 0.0
        private set

    /** 손가락으로 움직이는 중 (플레이어가 시각을 덮어쓰지 않게) */
    val busy get() = touching || flinging

    var onMove: ((Double) -> Unit)? = null
    var onSeek: ((Double) -> Unit)? = null
    var onRelease: (() -> Unit)? = null

    private val d = resources.displayMetrics.density
    private var pps = 0f                       // 1초에 몇 픽셀
    private val scroller = OverScroller(ctx)
    private var touching = false
    private var flinging = false
    private var downTime = 0.0

    private val pBand = Paint().apply { color = 0xFFF2F2F7.toInt() }
    private val pBandLine = Paint().apply { color = 0xFFE5E5EA.toInt(); strokeWidth = d }
    private val pSdFill = Paint().apply { color = 0x2E3D5AFE }
    private val pHaFill = Paint().apply { color = 0x3834C759 }
    private val pSdEdge = Paint().apply { color = 0xFF3D5AFE.toInt() }
    private val pHaEdge = Paint().apply { color = 0xFF34C759.toInt() }
    private val pMotion = Paint().apply { color = 0xFFFF9500.toInt() }
    private val pTick = Paint().apply { color = 0xFFD1D1D6.toInt(); strokeWidth = d }
    private val pMajor = Paint().apply { color = 0xFFAEAEB2.toInt(); strokeWidth = d }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8E8E93.toInt(); textSize = 11 * resources.displayMetrics.scaledDensity; textAlign = Paint.Align.CENTER
    }
    private val pNow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D5AFE.toInt(); strokeWidth = 2 * d }
    private val pGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x333D5AFE; strokeWidth = 6 * d }
    private val rect = RectF()
    private val knob = Path()

    fun setTime(t: Double) {
        if (busy) return
        time = t.coerceIn(0.0, DAY)
        invalidate()
    }

    /** 바깥(코드)에서 시각을 옮길 때: 날을 바꿨을 때 등 */
    fun jumpTo(t: Double) {
        scroller.forceFinished(true)
        flinging = false
        time = t.coerceIn(0.0, DAY)
        invalidate()
    }

    fun zoom(f: Float) {
        if (width == 0) return
        pps = (pps * f).coerceIn(minPps(), maxPps())
        invalidate()
    }

    private fun minPps() = width / DAY.toFloat()
    private fun maxPps() = width / 600f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        pps = if (pps == 0f || ow == 0) w / (2.5f * 3600f) else (pps * w / ow)
        pps = pps.coerceIn(minPps(), maxPps())
    }

    private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            zoom(det.scaleFactor)
            return true
        }
    })

    private val gesture = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scale.isInProgress || pps <= 0f) return true
            time = (time + dx / pps).coerceIn(0.0, DAY)
            onMove?.invoke(time)
            invalidate()
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scale.isInProgress || pps <= 0f) return true
            flinging = true
            scroller.fling((time * pps).toInt(), 0, (-vx).toInt(), 0, 0, (DAY * pps).toInt(), 0, 0)
            postInvalidateOnAnimation()
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            flinging = false
            touching = true
            downTime = time
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        scale.onTouchEvent(e)
        gesture.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            if (!flinging) finishMove()
        }
        return true
    }

    private fun finishMove() {
        onRelease?.invoke()
        if (abs(time - downTime) >= 1) onSeek?.invoke(time)
    }

    override fun onDraw(c: Canvas) {
        if (flinging) {
            if (scroller.computeScrollOffset()) {
                time = (scroller.currX / pps).toDouble().coerceIn(0.0, DAY)
                onMove?.invoke(time)
                postInvalidateOnAnimation()
            } else {
                flinging = false
                finishMove()
            }
        }
        val w = width.toFloat()
        val h = height.toFloat()
        if (pps <= 0f) return
        val cx = w / 2
        fun x(sec: Double) = cx + ((sec - time) * pps).toFloat()
        fun tAt(px: Float) = time + (px - cx) / pps

        val bandTop = 24 * d
        val bandBot = h - 2 * d
        val bandH = bandBot - bandTop
        // 하루 범위
        rect.set(x(0.0).coerceAtLeast(0f), bandTop, x(DAY).coerceAtMost(w), bandBot)
        c.drawRect(rect, pBand)
        c.drawLine(rect.left, bandTop, rect.right, bandTop, pBandLine)
        c.drawLine(rect.left, bandBot, rect.right, bandBot, pBandLine)
        // 녹화 구간
        for (s in segs) {
            val l = x(s.start.toDouble())
            val r = maxOf(x(s.end.toDouble()), l + 10 * d)       // 짧은 영상도 칸으로 보이게
            if (r < 0 || l > w) continue
            rect.set(l.coerceAtLeast(0f), bandTop, r.coerceAtMost(w), bandBot)
            c.drawRect(rect, if (s.ha) pHaFill else pSdFill)
            val edge = if (s.ha) pHaEdge else pSdEdge
            if (l >= 0) c.drawRect(l, bandTop, l + 2 * d, bandBot, edge)
            if (r <= w) c.drawRect(r - 2 * d, bandTop, r, bandBot, edge)
        }
        // 움직임 막대 (한 막대에 들어가는 10초 칸들 중 가장 큰 값)
        motion?.let { m ->
            val binPx = Motion.BIN_SEC * pps
            val colW = maxOf(binPx, 3 * d)
            val gap = if (colW >= 3 * d) d else 0f
            val colSec = (colW / pps).toDouble()
            var t0 = floor(tAt(0f) / colSec) * colSec        // 칸을 시각에 맞춰 두면 끌 때 막대가 흔들리지 않음
            while (true) {
                val px = x(t0)
                if (px > w) break
                val b0 = floor(t0 / Motion.BIN_SEC).toInt()
                val b1 = (Math.ceil((t0 + colSec) / Motion.BIN_SEC).toInt() - 1).coerceAtLeast(b0)
                var v = 0
                for (b in maxOf(b0, 0)..minOf(b1, m.size - 1)) v = maxOf(v, m[b].toInt() and 0xFF)
                val lv = ((v - 45).coerceAtLeast(0) / 160f).coerceAtMost(1f)
                if (lv > 0.02f) c.drawRect(px + gap / 2, bandBot - lv * (bandH - 4 * d), px + colW - gap / 2, bandBot, pMotion)
                t0 += colSec
            }
        }
        // 눈금
        val step = STEPS.firstOrNull { it * pps >= 64 * d } ?: STEPS.last()
        val minor = step / 6
        var t = floor((time - cx / pps) / minor) * minor
        val tEnd = time + (w - cx) / pps
        while (t <= tEnd) {
            if (t >= 0 && t <= DAY) {
                val xx = x(t)
                val major = (t.toLong() % step) == 0L
                c.drawLine(xx, bandTop, xx, bandTop + (if (major) 7 else 4) * d, if (major) pMajor else pTick)
                if (major) {
                    val sec = t.toLong()
                    c.drawText(String.format(Locale.US, "%02d:%02d", sec / 3600, sec / 60 % 60), xx, 15 * d, pText)
                }
            }
            t += minor
        }
        // 가운데 선
        c.drawLine(cx, 20 * d, cx, h, pGlow)
        c.drawLine(cx, 20 * d, cx, h, pNow)
        knob.reset()
        knob.moveTo(cx - 6 * d, 17 * d); knob.lineTo(cx + 6 * d, 17 * d); knob.lineTo(cx, 25 * d); knob.close()
        c.drawPath(knob, pNow)
    }

    companion object {
        const val DAY = 86400.0
        private val STEPS = intArrayOf(60, 300, 600, 1800, 3600, 7200, 10800, 21600)
    }
}
