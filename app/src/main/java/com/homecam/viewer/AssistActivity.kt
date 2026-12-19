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

    override fun onResume() { super.onResume(); ui.post(tick); ui.post(countdown) }
    override fun onPause() { ui.removeCallbacks(tick); ui.removeCallbacks(countdown); super.onPause() }

    /** 도는 타이머: 남은 시간 칸과 끝나는 시각(ms) — 1초마다 다시 씀 */
    private val running = ArrayList<Pair<TextView, Long>>()
    private val countdown = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            for ((v, end) in running) v.text = remainText(end - now)
            ui.postDelayed(this, 1000)
        }
    }

    private fun remainText(ms: Long): String {
        if (ms <= 0) return "곧 울려요"
        val s = (ms + 999) / 1000
        return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)
    }

    /** 타이머 하나: 시작 기록 + 끝남/취소 기록, 그리고 그때 한 말 */
    private class Tm(val day: String, val time: String, val startMs: Long, val raw: String, val name: String, val sec: Long, val why: String) {
        var state = ""          // "" 도는 중, "done" 끝남, "cancel" 취소
        var endTime = ""
        val endMs get() = startMs + sec * 1000
    }

    private val tick = object : Runnable {
        override fun run() { load(""); ui.postDelayed(this, 5000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun text(s: String, size: Float, color: Int = Ui.LABEL, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun group(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(PANEL, 14)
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
            imageTintList = ColorStateList.valueOf(ACCENT)
            background = null
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tc.addView(text("AI 비서", 30f, bold = true))
        tc.addView(text("'홈캠' 하고 부르면 대답하는 음성 비서", 12f, SUB))
        top.addView(tc)
        root.addView(top)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

        // 제미나이로 그린 비서 그림
        body.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.art_assistant); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; background = round(PANEL, 14) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply { bottomMargin = dp(12) })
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
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.GREEN, 0xFFE3E3E8.toInt()))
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
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Ui.RED, 0xFFE3E3E8.toInt()))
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
            background = round(Ui.NAV_BG, 28, LINE)
            elevation = dp(10).toFloat()
        }
        fun navItem(res: Int, label: String, on: Boolean, onClick: () -> Unit) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setOnClickListener { onClick() }
            }
            val c = Ui.navColor(on)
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
        Ui.install(this)
    }

    // ── 대화 기록: 카메라가 날짜와 함께 저장한 것(assist_hist.log)을 폰에도 전부 모아 둠 (카메라 쪽은 오래되면 지워짐)
    private val histFile by lazy { java.io.File(filesDir, "assist_hist.txt") }
    private val hist = ArrayList<String>()          // "YYYYMMDD-HHMMSS message", 오래된 순
    private var histLoaded = false
    private var showTalks = 100                      // 화면에 보여 줄 최근 대화 수 (더 보기로 늘림)

    private fun lastTs() = hist.lastOrNull()?.take(15) ?: "0"

    /** 카메라에서 받은 줄 중 처음 보는 것만 더하고 파일에도 덧붙임 */
    private fun mergeHist(arr: org.json.JSONArray) {
        val last = lastTs()
        val sameSecond = hist.takeLastWhile { it.take(15) == last }.toHashSet()
        val add = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val l = arr.optString(i)
            if (l.length < 16 || l[8] != '-') continue
            val ts = l.take(15)
            if (ts < last || (ts == last && l in sameSecond)) continue
            add.add(l)
        }
        if (add.isEmpty()) return
        hist.addAll(add)
        runCatching { histFile.appendText(add.joinToString("\n", postfix = "\n")) }
    }

    private fun load(query: String) {
        if (!histLoaded) {
            runCatching { if (histFile.exists()) hist.addAll(histFile.readLines().filter { it.length > 16 }) }
            histLoaded = true
        }
        val q = "since=" + lastTs() + if (query.isEmpty()) "" else "&$query"
        Thread {
            val j = runCatching {
                okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(prefs.assistUrl(q)).build()).execute()
                    .use { org.json.JSONObject(it.body!!.string()) }
            }.getOrNull()
            ui.post {
                if (isFinishing) return@post
                if (j == null) {
                    status.text = "카메라에 연결할 수 없어요"
                    if (query.isNotEmpty()) Toast.makeText(this, "바꾸지 못했어요", Toast.LENGTH_SHORT).show()
                    if (hist.isNotEmpty()) showHist(null)     // 폰에 모아 둔 기록은 그대로 보여 줌
                    return@post
                }
                j.optJSONArray("hist")?.let { mergeHist(it) }
                show(j)
            }
        }.start()
    }

    /** 한 번 부른 것 (호출어 → 질문 → 대답). day = "20261219" */
    private class Talk(val day: String, val time: String) {
        var heard = ""; var answer = ""; var error = ""; var end = ""; var test = false; var follow = false
    }

    private fun show(j: org.json.JSONObject) {
        val running = j.optBoolean("running")
        val test = j.optBoolean("test")
        val wake = j.optString("wake")
        status.text = (if (running) "● 켜짐" else "○ 꺼짐 (비서 프로그램이 안 돌아요)") +
            " · 호출어 " + when (wake) { "home_cam_ko" -> "홈캠 (한국어)"; "home_cam_kids" -> "홈캠 (아이 목소리 포함)"; "home_cam" -> "홈캠 (영어 발음)"; "hey_jarvis" -> "헤이 자비스"; else -> wake }
        status.setTextColor(if (running) Ui.LABEL else Ui.RED)
        val rec = j.optBoolean("rec")
        val recS = j.optInt("rec_s")
        ignoreSwitch = true; swTest.isChecked = test; swRec.isChecked = rec; ignoreSwitch = false
        val saved = if (recS >= 60) "${recS / 60}분 ${recS % 60}초" else "${recS}초"
        recInfo.text = when {
            rec -> "● 녹음 중 · 지금까지 $saved · '홈캠'을 여러 번 말해 주세요 (알아들으면 띠링)"
            recS > 0 -> "모아 둔 녹음 $saved · 켜면 이어서 녹음해요 (최대 10분씩)"
            else -> "켜면 홈캠 마이크로 녹음해요 (최대 10분). '홈캠'을 여러 번 말해 주세요"
        }
        recInfo.setTextColor(if (rec) Ui.RED else SUB)

        // 테스트 띠링은 저장 기록에 없으니 카메라의 최근 기록에서만 셈
        val lines = j.optJSONArray("lines") ?: org.json.JSONArray()
        var tests = 0
        for (i in 0 until lines.length()) if (lines.optString(i).drop(9).startsWith("wake word (test)")) tests++
        showHist(tests)
    }

    /** 저장된 전체 기록으로 대화·타이머 목록을 그림. tests = 최근 테스트 띠링 수 (null: 모름) */
    private fun showHist(tests: Int?) {
        val list = ArrayList<Talk>()
        val tm = ArrayList<Tm>()
        var cur: Talk? = null
        var lastHeard = ""
        val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US)
        /** 끝남/취소 기록에 맞는 도는 타이머 (같은 이름 먼저, 없으면 가장 오래된 것) */
        fun match(name: String) = tm.firstOrNull { it.state == "" && it.raw == name } ?: tm.firstOrNull { it.state == "" }
        for (l in hist) {
            if (l.length < 17) continue
            val day = l.substring(0, 8)
            val t = l.substring(9, 11) + ":" + l.substring(11, 13) + ":" + l.substring(13, 15)
            val m = l.substring(16)
            when {
                m.startsWith("wake word: ") -> { cur = Talk(day, t); list.add(cur) }
                // 대답 뒤 이어서 물은 것: 같은 부름 안의 새 질문
                m.startsWith("follow-up: speech") -> if (cur != null) { cur = Talk(day, t).apply { follow = true }; list.add(cur) }
                m.startsWith("heard: ") -> {
                    if (cur != null && cur.heard.isNotEmpty()) { cur = Talk(day, t).apply { follow = true }; list.add(cur) }
                    cur?.heard = m.removePrefix("heard: ")
                    lastHeard = m.removePrefix("heard: ")
                }
                m.startsWith("answer: ") -> cur?.answer = m.removePrefix("answer: ")
                m.startsWith("error: ") -> cur?.error = m.removePrefix("error: ")
                m.startsWith("back to wake word") -> {
                    val why = m.substringAfter("(", "").removeSuffix(")")
                    // 이어서 말하지 않고 끝난 '이어 듣기'는 따로 보여 주지 않음
                    if (cur != null && cur.follow && cur.heard.isEmpty() && cur.error.isEmpty()) list.remove(cur) else cur?.end = why
                    cur = null
                }
                m.startsWith("timer started: ") -> {
                    val s = m.removePrefix("timer started: ")
                    val r = Regex("""^(.*) \((\d+) s\)$""").find(s)
                    val raw = r?.groupValues?.get(1) ?: s
                    val start = runCatching { fmt.parse(l.substring(0, 8) + l.substring(9, 15))!!.time }.getOrDefault(0L)
                    tm.add(Tm(day, t, start, raw, if (raw == "-") "타이머" else raw, r?.groupValues?.get(2)?.toLong() ?: 0, lastHeard))
                }
                m.startsWith("timer finished: ") -> match(m.removePrefix("timer finished: "))?.apply { state = "done"; endTime = t }
                m.startsWith("timer cancelled: ") -> match(m.removePrefix("timer cancelled: ").ifEmpty { "-" })?.apply { state = "cancel"; endTime = t }
            }
        }
        val asked = list.count { it.heard.isNotEmpty() }
        val noQ = list.count { !it.follow && it.heard.isEmpty() && it.error.isEmpty() && it.end.isNotEmpty() }
        val first = hist.firstOrNull()?.take(8)
        stats.text = "저장된 대화: 질문 ${asked}번 · 질문 없이 끝남 ${noQ}번" +
            (if (first != null) " · ${dayText(first)}부터" else "") +
            (if (tests != null && tests > 0) " · 최근 테스트 띠링 ${tests}번" else "") +
            "\n질문 없이 끝난 건 잘못 알아들었을 수 있어요"

        timers.removeAllViews()
        running.clear()
        val now = System.currentTimeMillis()
        val hm = java.text.SimpleDateFormat("a h:mm", java.util.Locale.KOREA)
        /** 알아보기 쉬운 이름: "5분 타이머", "10분 타이머", "5시 알림 (2시간 9분)" */
        fun title(k: Tm): String {
            val len = lenText(k.sec)
            return when {
                k.name == "타이머" -> "$len 타이머"
                k.name.contains(len) -> k.name
                else -> "${k.name} ($len)"
            }
        }
        // 지금 도는 것: 크게, 남은 시간이 줄어듦
        val live = tm.filter { it.state == "" && it.endMs > now - 60_000 }.sortedBy { it.endMs }
        if (live.isEmpty()) timers.addView(text("지금 도는 타이머 없음 · \"홈캠, 5분 타이머\"처럼 말해 보세요", 13f, SUB).apply { setPadding(0, dp(4), 0, dp(4)) })
        for (k in live) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text("⏳ " + title(k), 16f, Ui.LABEL, true))
            col.addView(text("${hm.format(java.util.Date(k.endMs))}에 울려요", 12f, SUB).apply { setPadding(0, dp(2), 0, 0) })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val cd = text(remainText(k.endMs - now), 26f, Ui.ORANGE, true)
            row.addView(cd)
            running += cd to k.endMs
            timers.addView(row)
        }
        // 지난 것: 최근 5개, 한 줄씩 "오후 9:23  🔔 5분 타이머 울림"
        val past = tm.filter { it !in live }.asReversed().take(5)
        if (past.isNotEmpty()) {
            timers.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = dp(6); bottomMargin = dp(6) })
            timers.addView(text("지난 타이머", 12f, SUB, true).apply { setPadding(0, 0, 0, dp(2)) })
            val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
            for (k in past) {
                val at = (if (k.day != today) dayText(k.day) + " " else "") + hm.format(java.util.Date(if (k.state == "cancel") k.startMs else k.endMs))   // 취소는 맞춘 시각
                val s = when {
                    k.sec == 0L -> "⚠ ${k.name} — 못 맞췄어요 (바로 울림)"
                    k.state == "cancel" -> "✕ ${title(k)} 취소"
                    else -> "🔔 ${title(k)} 울림"
                }
                timers.addView(text("$at   $s", 13f, Ui.LABEL2).apply { setPadding(0, dp(3), 0, dp(3)) })
            }
        }

        talks.removeAllViews()
        if (list.isEmpty()) talks.addView(text("아직 없어요", 13f, SUB))
        var lastDay = ""
        list.asReversed().take(showTalks).forEach { k ->
            if (k.day != lastDay) {
                lastDay = k.day
                talks.addView(text(dayText(k.day, true), 13f, SUB, true).apply { setPadding(0, dp(12), 0, dp(4)) })
            } else talks.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            box.addView(text(k.time + when {
                k.follow -> "  · 이어서 물음"
                k.heard.isEmpty() && k.error.isEmpty() && k.end.isNotEmpty() -> "  · 질문 없음 (잘못 알아들었을 수 있음)"
                k.end.isEmpty() && k.heard.isEmpty() && k.error.isEmpty() -> "  · 듣는 중…"
                else -> ""
            }, 12f, SUB))
            if (k.heard.isNotEmpty()) box.addView(text("🗣 " + k.heard, 15f).apply { setPadding(0, dp(3), 0, 0) })
            if (k.answer.isNotEmpty()) box.addView(text("🤖 " + k.answer, 14f, ACCENT).apply { setPadding(0, dp(3), 0, 0) })
            if (k.error.isNotEmpty()) box.addView(text("⚠ " + errText(k.error), 13f, 0xFFC93400.toInt()).apply { setPadding(0, dp(3), 0, 0) })
            talks.addView(box)
        }
        if (list.size > showTalks) {
            talks.addView(text("이전 기록 더 보기 (${list.size - showTalks}개 더)", 14f, ACCENT, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(10))
                setOnClickListener { showTalks += 100; showHist(tests) }
            })
        }
    }

    /** "20261219" -> "12월 19일" (long: "12월 19일 (토)", 오늘/어제) */
    private fun dayText(d: String, long: Boolean = false): String {
        val c = runCatching {
            java.util.Calendar.getInstance().apply { clear(); set(d.substring(0, 4).toInt(), d.substring(4, 6).toInt() - 1, d.substring(6, 8).toInt()) }
        }.getOrNull() ?: return d
        val md = "${c.get(java.util.Calendar.MONTH) + 1}월 ${c.get(java.util.Calendar.DAY_OF_MONTH)}일"
        if (!long) return md
        val wd = "일월화수목금토"[c.get(java.util.Calendar.DAY_OF_WEEK) - 1]
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        val yest = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date(System.currentTimeMillis() - 86_400_000L))
        return when (d) { today -> "오늘 · "; yest -> "어제 · "; else -> "" } + "$md ($wd)"
    }

    /** 120 -> "2분" */
    private fun lenText(sec: Long) = when {
        sec >= 3600 -> "${sec / 3600}시간" + if (sec % 3600 >= 60) " ${sec % 3600 / 60}분" else ""
        sec >= 60 -> "${sec / 60}분" + if (sec % 60 > 0) " ${sec % 60}초" else ""
        else -> "${sec}초"
    }

    private fun errText(e: String) = when {
        e.startsWith("stt-stream-failed") -> "말을 알아듣지 못했어요"
        e.startsWith("stt-no-text-recognized") -> "아무 말도 안 들렸어요"
        e.startsWith("intent-failed") -> "대답을 만들지 못했어요"
        e.startsWith("tts-failed") -> "대답을 소리로 바꾸지 못했어요"
        else -> e
    }

    companion object {
        private const val BG = Ui.BG
        private const val PANEL = Ui.PANEL
        private const val LINE = Ui.LINE
        private const val ACCENT = Ui.ACCENT
        private const val SUB = Ui.SUB
    }
}
