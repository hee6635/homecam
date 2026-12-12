package com.homecam.viewer

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** 카메라에 저장된 위치 하나 (이름은 카메라에 UTF-8 hex 로 들어 있음) */
data class Preset(val id: String, val name: String)

object Presets {
    fun hex(s: String) = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
    fun unhex(h: String): String = runCatching {
        String(ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, Charsets.UTF_8)
    }.getOrDefault(h)

    /** cam.cgi 상태에서 위치 목록. 예전 카메라(목록 없음)는 기본/절전 두 개 */
    fun list(st: JSONObject?): List<Preset> {
        val a = st?.optJSONArray("presets")
            ?: return listOf(Preset("home", "기본 위치"), Preset("sleep", "절전 위치"))
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Preset(o.getString("id"), unhex(o.optString("name")).ifBlank { o.getString("id") })
        }
    }
}

/**
 * 프리셋 위치 시트 (아래에서 올라옴).
 *  보기: 카드를 누르면 그 위치로 이동.  위치 편집: 이름 바꾸기 · 지금 위치로 저장 · 삭제 · 새 위치 추가.
 */
class PresetSheet(
    private val ctx: Context,
    private val cam: (String, (JSONObject?) -> Unit) -> Unit,
    private val toast: (String) -> Unit,
    private val onGo: (Preset) -> Unit,
) {
    private val dp = ctx.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private val dlg = Dialog(ctx)
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private var presets: List<Preset> = emptyList()
    private var editing = false

    fun show() {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF161F2C.toInt())
                cornerRadii = floatArrayOf(22 * dp, 22 * dp, 22 * dp, 22 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(px(18), px(10), px(18), px(22))
        }
        root.addView(View(ctx).apply {
            background = GradientDrawable().apply { setColor(0xFF4A5566.toInt()); cornerRadius = 3 * dp }
        }, LinearLayout.LayoutParams(px(40), px(5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = px(10) })
        root.addView(ScrollView(ctx).apply { addView(body) })
        dlg.setContentView(root)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        render()
        dlg.show()
        cam("") { st -> if (st != null) { presets = Presets.list(st); render() } else if (presets.isEmpty()) toast("카메라에 연결하지 못했어요") }
    }

    private fun iconFor(p: Preset) = when (p.id) {
        "home" -> R.drawable.ic_home
        "sleep" -> R.drawable.ic_moon
        else -> R.drawable.ic_place
    }

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun card(dashed: Boolean = false) = GradientDrawable().apply {
        setColor(if (dashed) 0x14468CFF else 0xFF1C2635.toInt())
        cornerRadius = 16 * dp
        if (dashed) setStroke(px(1), 0x88468CFF.toInt(), 6 * dp, 4 * dp) else setStroke(px(1), 0xFF2A3647.toInt())
    }

    private fun icon(res: Int, tint: Int, size: Int) = ImageView(ctx).apply {
        setImageResource(res); setColorFilter(tint)
        layoutParams = LinearLayout.LayoutParams(px(size), px(size))
    }

    private fun render() {
        body.removeAllViews()
        // 위쪽 줄
        val head = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, px(14)) }
        if (editing) {
            head.addView(icon(R.drawable.ic_back, 0xFFE6ECF3.toInt(), 26).apply {
                setPadding(0, 0, px(4), 0); setOnClickListener { editing = false; render() }
            })
            head.addView(text("위치 편집", 20f, 0xFFF2F5F9.toInt(), true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = px(6) })
            head.addView(text("완료", 17f, 0xFF4DA3FF.toInt(), true).apply {
                setPadding(px(10), px(6), px(4), px(6)); setOnClickListener { editing = false; render() }
            })
        } else {
            head.addView(text("프리셋 위치", 20f, 0xFFF2F5F9.toInt(), true), LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(text("✎  위치 편집", 14f, 0xFFE6ECF3.toInt()).apply {
                background = GradientDrawable().apply { setColor(0xFF222D3D.toInt()); cornerRadius = 20 * dp; setStroke(px(1), 0xFF334156.toInt()) }
                setPadding(px(14), px(7), px(14), px(7))
                setOnClickListener { editing = true; render() }
            })
            head.addView(text("✕", 20f, 0xFFAAB6C5.toInt()).apply {
                setPadding(px(16), px(4), px(4), px(4)); setOnClickListener { dlg.dismiss() }
            })
        }
        body.addView(head)
        if (presets.isEmpty()) {
            body.addView(text("불러오는 중…", 14f, 0xFF8A97A8.toInt()).apply { setPadding(0, px(10), 0, px(16)) })
            return
        }
        if (editing) renderEdit() else renderCards()
    }

    /** 보기: 두 칸(넓으면 세 칸) 카드. 누르면 이동 */
    private fun renderCards() {
        val cols = if (ctx.resources.configuration.screenWidthDp >= 600) 3 else 2
        presets.chunked(cols).forEach { row ->
            val line = LinearLayout(ctx)
            row.forEachIndexed { i, p ->
                val c = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = card()
                    setPadding(px(18), px(18), px(14), px(18))
                    addView(icon(iconFor(p), 0xFFE6ECF3.toInt(), 26))
                    addView(text(p.name, 17f, 0xFFF2F5F9.toInt(), true).apply {
                        setPadding(0, px(14), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    })
                    isClickable = true
                    setOnClickListener { dlg.dismiss(); onGo(p) }
                }
                line.addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i > 0) marginStart = px(10)
                })
            }
            repeat(cols - row.size) { line.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = px(10) }) }
            body.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(10) })
        }
    }

    /** 편집: 위치마다 이름 · 지금 위치로 저장 · 삭제, 맨 아래 새 위치 추가 */
    private fun renderEdit() {
        presets.forEach { p ->
            val r = LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = card()
                setPadding(px(16), px(10), px(8), px(10))
            }
            r.addView(icon(iconFor(p), 0xFFE6ECF3.toInt(), 22))
            r.addView(text(p.name, 16f, 0xFFF2F5F9.toInt()).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = px(14) })
            fun act(label: String, color: Int, f: () -> Unit) = text(label, 13f, color).apply {
                background = GradientDrawable().apply { setColor(0xFF243042.toInt()); cornerRadius = 14 * dp }
                setPadding(px(11), px(7), px(11), px(7))
                setOnClickListener { f() }
                r.addView(this, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(6) })
            }
            act("이름", 0xFFE6ECF3.toInt()) { askName("이름 바꾸기", p.name) { n -> send("pren=${p.id},${Presets.hex(n)}", "이름을 바꿨어요") } }
            act("여기로 저장", 0xFFE6ECF3.toInt()) {
                send("psave=${p.id}", "지금 카메라 방향을 '${p.name}'(으)로 저장했어요")
            }
            if (p.id != "home") act("삭제", 0xFFFF7A7A.toInt()) {
                AlertDialog.Builder(ctx).setMessage("'${p.name}' 위치를 지울까요?")
                    .setPositiveButton("삭제") { _, _ -> send("pdel=${p.id}", "지웠어요") }
                    .setNegativeButton("취소", null).show()
            }
            body.addView(r, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(10) })
        }
        if (presets.size < 12) {
            val add = LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = card(dashed = true)
                setPadding(px(16), px(16), px(16), px(16))
                addView(text("+", 22f, 0xFF6FA8FF.toInt()))
                addView(text("새 위치 추가 (지금 카메라 방향)", 16f, 0xFF6FA8FF.toInt()).apply { setPadding(px(14), 0, 0, 0) })
                setOnClickListener { askName("새 위치 이름", "") { n -> send("padd=${Presets.hex(n)}", "'$n' 위치를 추가했어요") } }
            }
            body.addView(add, LinearLayout.LayoutParams(-1, -2))
        }
        body.addView(text("기본 위치는 앱을 열 때 '기본 위치로 이동' 버튼이 쓰는 곳이라 지울 수 없어요.", 12f, 0xFF8A97A8.toInt()).apply {
            setPadding(px(4), px(12), px(4), 0)
        })
    }

    private fun askName(title: String, now: String, then: (String) -> Unit) {
        val et = EditText(ctx).apply {
            setText(now); setSelection(now.length); inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(android.text.InputFilter.LengthFilter(20))
        }
        val box = FrameLayout(ctx).apply { setPadding(px(20), px(8), px(20), 0); addView(et) }
        AlertDialog.Builder(ctx).setTitle(title).setView(box)
            .setPositiveButton("확인") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty() && Presets.hex(n).length <= 120) then(n) else toast("이름이 비었거나 너무 길어요")
            }
            .setNegativeButton("취소", null).show()
    }

    private fun send(q: String, ok: String) {
        cam(q) { st ->
            if (st == null) { toast("카메라에 못 보냈어요"); return@cam }
            if (st.optJSONArray("presets") == null) { toast("카메라 쪽이 아직 예전 버전이에요"); return@cam }
            presets = Presets.list(st); render(); toast(ok)
        }
    }
}
