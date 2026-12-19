package com.homecam.viewer

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** 설정 → AI 비서: 카메라 음성 비서(assistd)의 상태, 대화·타이머 기록 (카메라 assist.cgi) */
class AssistActivity : Activity() {

    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var status: TextView
    private lateinit var stats: TextView
    private lateinit var swTest: Switch
    private lateinit var swRec: Switch
    private lateinit var recInfo: TextView
    private lateinit var timers: LinearLayout
    private lateinit var talks: LinearLayout
    private var ignoreSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        build()
    }

    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }

    private val tick = object : Runnable {
        override fun run() { load(""); ui.postDelayed(this, 5000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun group(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(PANEL, 14, LINE)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
    }
    private fun label(parent: LinearLayout, s: String) =
        parent.addView(text(s, 12f, SUB, true).apply { setPadding(dp(4), dp(6), 0, dp(6)) })

    private fun build() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(8), dp(12), dp(8)) }
        top.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = null
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tc.addView(text("AI 비서", 18f, bold = true))
        tc.addView(text("'홈캠' 하고 부르면 대답하는 음성 비서", 12f, SUB))
        top.addView(tc)
        root.addView(top)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

        val g1 = group(body)
        status = text("카메라에서 불러오는 중…", 14f)
        g1.addView(status)
        stats = text("", 12f, SUB).apply { setPadding(0, dp(4), 0, 0) }
        g1.addView(stats)
        val tr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        val tcol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tcol.addView(text("테스트 모드", 15f))
        tcol.addView(text("부르면 띠링만 울리고 대답은 안 해요", 12f, SUB))
        tr.addView(tcol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swTest = Switch(this).apply {
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, 0xFF2C3A4C.toInt()))
            setOnCheckedChangeListener { _, on -> if (!ignoreSwitch) load(if (on) "test=1" else "test=0") }
        }
        tr.addView(swTest)
        g1.addView(tr)
        // 호출어 녹음: 아이들 목소리 등을 홈캠 마이크로 모아 호출어를 다시 학습할 때 씀
        val rr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, 0) }
        val rcol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rcol.addView(text("호출어 녹음", 15f))
        recInfo = text("켜면 홈캠 마이크로 녹음해요 (최대 10분). '홈캠'을 여러 번 말해 주세요", 12f, SUB)
        rcol.addView(recInfo)
        rr.addView(rcol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        swRec = Switch(this).apply {
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xFFE5484D.toInt(), 0xFF2C3A4C.toInt()))
            setOnCheckedChangeListener { _, on -> if (!ignoreSwitch) load(if (on) "rec=1" else "rec=0") }
        }
        rr.addView(swRec)
        g1.addView(rr)

        label(body, "타이머")
        timers = group(body)
        label(body, "대화 기록 (최근 순)")
        talks = group(body)

        body.setPadding(dp(16), dp(4), dp(16), dp(96))
        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val frame = android.widget.FrameLayout(this)
        frame.addView(root)

        // ── 떠 있는 아래 탭: 실시간 · 녹화영상 · AI 비서 · 설정 (녹화영상 화면과 같은 모양)
        val nav = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(0xF2161F2C.toInt(), 28, 0xFF263345.toInt())
            elevation = dp(10).toFloat()
        }
        fun navItem(res: Int, label: String, on: Boolean, onClick: () -> Unit) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setOnClickListener { onClick() }
            }
            val c = if (on) Color.WHITE else 0xFF7D8A9C.toInt()
            col.addView(android.widget.ImageView(this).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(c) }, LinearLayout.LayoutParams(dp(20), dp(20)))
            col.addView(text(label, 10f, c, on))
            nav.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        navItem(R.drawable.ic_videocam, "실시간", false) { finish() }
        navItem(R.drawable.ic_folder, "녹화영상", false) {
            startActivity(android.content.Intent(this, PlaybackActivity::class.java))
            finish()
        }
        navItem(R.drawable.ic_assistant, "AI 비서", true) { }
        navItem(R.drawable.ic_settings, "설정", false) {
            startActivity(android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open", "settings"))
            finish()
        }
        frame.addView(nav, android.widget.FrameLayout.LayoutParams(dp(300), dp(56), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
        setContentView(frame)
    }

    private fun load(query: String) {
        Thread {
            val j = runCatching {
                okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(prefs.assistUrl(query)).build()).execute()
                    .use { org.json.JSONObject(it.body!!.string()) }
            }.getOrNull()
            ui.post {
                if (isFinishing) return@post
                if (j == null) {
                    status.text = "카메라에 연결할 수 없어요"
                    if (query.isNotEmpty()) Toast.makeText(this, "바꾸지 못했어요", Toast.LENGTH_SHORT).show()
                    return@post
                }
                show(j)
            }
        }.start()
    }

    /** 한 번 부른 것 (호출어 → 질문 → 대답) */
    private class Talk(val time: String) {
        var heard = ""; var answer = ""; var error = ""; var end = ""; var test = false
    }

    private fun show(j: org.json.JSONObject) {
        val running = j.optBoolean("running")
        val test = j.optBoolean("test")
        val wake = j.optString("wake")
        status.text = (if (running) "● 켜짐" else "○ 꺼짐 (비서 프로그램이 안 돌아요)") +
            " · 호출어 " + when (wake) { "home_cam_ko" -> "홈캠 (한국어)"; "home_cam" -> "홈캠 (영어 발음)"; "hey_jarvis" -> "헤이 자비스"; else -> wake }
        status.setTextColor(if (running) Color.WHITE else 0xFFFF9A8A.toInt())
        val rec = j.optBoolean("rec")
        val recS = j.optInt("rec_s")
        ignoreSwitch = true; swTest.isChecked = test; swRec.isChecked = rec; ignoreSwitch = false
        val saved = if (recS >= 60) "${recS / 60}분 ${recS % 60}초" else "${recS}초"
        recInfo.text = when {
            rec -> "● 녹음 중 · 지금까지 $saved · '홈캠'을 여러 번 말해 주세요 (알아들으면 띠링)"
            recS > 0 -> "모아 둔 녹음 $saved · 켜면 이어서 녹음해요 (최대 10분씩)"
            else -> "켜면 홈캠 마이크로 녹음해요 (최대 10분). '홈캠'을 여러 번 말해 주세요"
        }
        recInfo.setTextColor(if (rec) 0xFFFF8A8A.toInt() else SUB)

        val lines = j.optJSONArray("lines") ?: org.json.JSONArray()
        val list = ArrayList<Talk>()
        val tm = ArrayList<Pair<String, String>>()
        var cur: Talk? = null
        for (i in 0 until lines.length()) {
            val l = lines.optString(i)
            if (l.length < 10) continue
            val t = l.substring(0, 8)
            val m = l.substring(9)
            when {
                m.startsWith("wake word (test)") -> list.add(Talk(t).apply { this.test = true })
                m.startsWith("wake word:") -> { cur = Talk(t); list.add(cur) }
                m.startsWith("heard: ") -> cur?.heard = m.removePrefix("heard: ")
                m.startsWith("answer: ") -> cur?.answer = m.removePrefix("answer: ")
                m.startsWith("error: ") -> cur?.error = m.removePrefix("error: ")
                m.startsWith("back to wake word") -> { cur?.end = m.substringAfter("(", "").removeSuffix(")"); cur = null }
                m.startsWith("timer started: ") -> tm.add(t to "⏱ 시작 · " + timerText(m.removePrefix("timer started: ")))
                m.startsWith("timer finished: ") -> tm.add(t to "🔔 끝남 · " + m.removePrefix("timer finished: ").let { if (it == "-") "타이머" else it })
                m.startsWith("timer cancelled: ") -> tm.add(t to "✕ 취소 · " + m.removePrefix("timer cancelled: ").ifEmpty { "타이머" })
            }
        }
        val asked = list.count { it.heard.isNotEmpty() }
        val noQ = list.count { !it.test && it.heard.isEmpty() && it.end.isNotEmpty() }
        val tests = list.count { it.test }
        stats.text = "최근 기록: 부름 ${list.size}번 · 질문 ${asked}번 · 질문 없이 끝남 ${noQ}번" +
            (if (tests > 0) " · 테스트 띠링 ${tests}번" else "") +
            "\n질문 없이 끝난 건 잘못 알아들었을 수 있어요"

        timers.removeAllViews()
        if (tm.isEmpty()) timers.addView(text("아직 없어요 · \"홈캠, 5분 타이머\"처럼 말해 보세요", 13f, SUB))
        tm.asReversed().take(10).forEach { (t, s) ->
            timers.addView(text("$t  $s", 14f).apply { setPadding(0, dp(4), 0, dp(4)) })
        }

        talks.removeAllViews()
        if (list.isEmpty()) talks.addView(text("아직 없어요", 13f, SUB))
        list.asReversed().take(40).forEachIndexed { i, k ->
            if (i > 0) talks.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            box.addView(text(k.time + when {
                k.test -> "  · 테스트 (띠링만)"
                k.heard.isEmpty() && k.error.isEmpty() && k.end.isNotEmpty() -> "  · 질문 없음 (잘못 알아들었을 수 있음)"
                k.end.isEmpty() && k.heard.isEmpty() && k.error.isEmpty() -> "  · 듣는 중…"
                else -> ""
            }, 12f, SUB))
            if (k.heard.isNotEmpty()) box.addView(text("🗣 " + k.heard, 15f).apply { setPadding(0, dp(3), 0, 0) })
            if (k.answer.isNotEmpty()) box.addView(text("🤖 " + k.answer, 14f, 0xFFB8C8FF.toInt()).apply { setPadding(0, dp(3), 0, 0) })
            if (k.error.isNotEmpty()) box.addView(text("⚠ " + errText(k.error), 13f, 0xFFFFB38A.toInt()).apply { setPadding(0, dp(3), 0, 0) })
            talks.addView(box)
        }
    }

    /** "안녕 알림 (120 s)" -> "안녕 알림 · 2분" */
    private fun timerText(s: String): String {
        val m = Regex("""^(.*) \((\d+) s\)$""").find(s) ?: return s
        val name = m.groupValues[1].let { if (it == "-") "타이머" else it }
        val sec = m.groupValues[2].toLong()
        val len = when {
            sec >= 3600 -> "${sec / 3600}시간" + if (sec % 3600 >= 60) " ${sec % 3600 / 60}분" else ""
            sec >= 60 -> "${sec / 60}분" + if (sec % 60 > 0) " ${sec % 60}초" else ""
            else -> "${sec}초"
        }
        return "$name · $len"
    }

    private fun errText(e: String) = when {
        e.startsWith("stt-stream-failed") -> "말을 알아듣지 못했어요"
        e.startsWith("stt-no-text-recognized") -> "아무 말도 안 들렸어요"
        e.startsWith("intent-failed") -> "대답을 만들지 못했어요"
        e.startsWith("tts-failed") -> "대답을 소리로 바꾸지 못했어요"
        else -> e
    }

    companion object {
        private const val BG = 0xFF0E1621.toInt()
        private const val PANEL = 0xFF151F2C.toInt()
        private const val LINE = 0xFF1F2B3A.toInt()
        private const val ACCENT = 0xFF4D7CFF.toInt()
        private const val SUB = 0xFF8A97A8.toInt()
    }
}
