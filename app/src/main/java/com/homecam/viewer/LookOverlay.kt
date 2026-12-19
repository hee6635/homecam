package com.homecam.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View

/**
 * AI 비서 화면의 실시간 영상 위에 그리는 것:
 *  CALL  파란 테두리 (홈캠 불렀어요)      LISTEN 주황 테두리 (듣는 중)
 *  THINK 파란 테두리가 숨 쉬듯 (생각 중)  LOOK   보라 테두리 + 위에서 아래로 훑는 선 (보는 중)
 *  FOUND 초록 모서리 상자 + 이름표, 상자 밖은 살짝 어둡게 (찾았어요)
 * box = 영상 안의 자리 (0~1 비율: left, top, right, bottom)
 */
class LookOverlay(ctx: Context) : View(ctx) {

    enum class Mode { NONE, CALL, LISTEN, THINK, LOOK, FOUND }

    var mode = Mode.NONE
        set(v) { if (field != v) { field = v; since = SystemClock.uptimeMillis(); invalidate() } }
    var box: RectF? = null
        set(v) { field = v; invalidate() }
    var label = ""
        set(v) { field = v; invalidate() }

    private var since = SystemClock.uptimeMillis()
    private val d = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 13 * d; isFakeBoldText = true }
    private val r = RectF()
    private val path = Path()

    private fun color(m: Mode) = when (m) {
        Mode.CALL, Mode.THINK -> Ui.ACCENT
        Mode.LISTEN -> Ui.ORANGE
        Mode.LOOK -> Ui.PURPLE
        Mode.FOUND -> Ui.GREEN
        Mode.NONE -> 0
    }

    override fun onDraw(c: Canvas) {
        if (mode == Mode.NONE) return
        val w = width.toFloat(); val h = height.toFloat()
        val t = (SystemClock.uptimeMillis() - since) / 1000f
        val col = color(mode)
        val rgb = col and 0xFFFFFF

        // 상자 밖을 살짝 어둡게 (찾았을 때)
        val b = box
        if (mode == Mode.FOUND && b != null) {
            r.set(b.left * w, b.top * h, b.right * w, b.bottom * h)
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, w, h, Path.Direction.CW)
            path.addRoundRect(r, 10 * d, 10 * d, Path.Direction.CW)
            fill.shader = null
            fill.color = 0x59000000
            c.drawPath(path, fill)
        } else if (mode == Mode.LOOK) {
            fill.shader = null
            fill.color = 0x26000000
            c.drawRect(0f, 0f, w, h, fill)
        }

        // 테두리: 안쪽으로 번지는 빛 (선 세 겹), THINK 는 숨 쉬듯
        val breathe = if (mode == Mode.THINK) 0.55f + 0.45f * kotlin.math.sin(t * 4.2f) else 1f
        val glow = intArrayOf(0x22, 0x44, 0xFF)
        val widths = floatArrayOf(14f, 8f, 3f)
        for (i in 0..2) {
            stroke.strokeWidth = widths[i] * d
            stroke.color = ((glow[i] * breathe).toInt().coerceIn(0, 255) shl 24) or rgb
            val inset = stroke.strokeWidth / 2
            r.set(inset, inset, w - inset, h - inset)
            c.drawRoundRect(r, 16 * d, 16 * d, stroke)
        }

        // 보는 중: 위에서 아래로 훑는 선과 그 뒤의 옅은 띠
        if (mode == Mode.LOOK) {
            val p = (t % 1.8f) / 1.8f
            val y = p * h
            val trail = 60 * d
            fill.shader = LinearGradient(0f, y - trail, 0f, y, 0x00000000 or rgb, (0x55 shl 24) or rgb, Shader.TileMode.CLAMP)
            c.drawRect(0f, (y - trail).coerceAtLeast(0f), w, y, fill)
            fill.shader = null
            stroke.strokeWidth = 2 * d
            stroke.color = (0xEE shl 24) or rgb
            c.drawLine(0f, y, w, y, stroke)
        }

        // 찾았어요: 모서리 괄호 + 이름표
        if (mode == Mode.FOUND && b != null) {
            r.set(b.left * w, b.top * h, b.right * w, b.bottom * h)
            val grow = (t / 0.35f).coerceIn(0f, 1f)           // 처음 0.35초 동안 조금 크게에서 제자리로
            val pad = (1 - grow) * 10 * d
            r.inset(-pad, -pad)
            val arm = (minOf(r.width(), r.height()) * 0.28f).coerceIn(10 * d, 28 * d)
            stroke.strokeWidth = 3.5f * d
            stroke.color = col
            fun corner(x: Float, y: Float, dx: Float, dy: Float) {
                c.drawLine(x, y, x + dx * arm, y, stroke); c.drawLine(x, y, x, y + dy * arm, stroke)
            }
            corner(r.left, r.top, 1f, 1f); corner(r.right, r.top, -1f, 1f)
            corner(r.left, r.bottom, 1f, -1f); corner(r.right, r.bottom, -1f, -1f)
            stroke.strokeWidth = 1.2f * d
            stroke.color = (0x99 shl 24) or rgb
            c.drawRoundRect(r, 8 * d, 8 * d, stroke)
            if (label.isNotEmpty()) {
                val tw = text.measureText(label)
                val ph = 24 * d
                var lx = r.left
                var ly = r.top - ph - 6 * d
                if (ly < 4 * d) ly = r.bottom + 6 * d                // 위에 자리가 없으면 아래에
                if (lx + tw + 20 * d > w - 4 * d) lx = w - tw - 24 * d
                lx = lx.coerceAtLeast(4 * d)
                fill.color = col
                c.drawRoundRect(lx, ly, lx + tw + 20 * d, ly + ph, ph / 2, ph / 2, fill)
                c.drawText(label, lx + 10 * d, ly + ph / 2 - (text.ascent() + text.descent()) / 2, text)
            }
        }

        if (mode == Mode.THINK || mode == Mode.LOOK || (mode == Mode.FOUND && t < 0.4f)) postInvalidateOnAnimation()
    }
}
