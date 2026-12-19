package com.homecam.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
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

/** 설정 → 움직임 녹화: 카메라(motion.cgi) + 홈어시스턴트 자동화 */
class MotionActivity : Activity() {

    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var swOn: Switch
    private lateinit var swNotify: Switch
    private lateinit var swAway: Switch
    private lateinit var notifyInfo: TextView
    private lateinit var liveInfo: TextView
    private lateinit var graph: LiveGraph
    private lateinit var warn: LinearLayout
    private lateinit var warnText: TextView
    private var post = 30
    private var thr = 100
    private var keep = 0
    private val segs = HashMap<String, (Int) -> Unit>()
    private var camState: org.json.JSONObject? = null
    private var idleState: org.json.JSONObject? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        keep = prefs.keepDays
        build()
        load()
    }

    override fun onResume() {
        super.onResume()
        ui.post(liveTick)
    }

    override fun onPause() {
        ui.removeCallbacks(liveTick)
        super.onPause()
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
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
    }

    private fun label(parent: LinearLayout, s: String) =
        parent.addView(text(s, 12f, SUB, true).apply { setPadding(dp(4), dp(6), 0, dp(6)) })

    /** 한 줄: 왼쪽 제목/설명, 오른쪽 뷰 */
    private fun row(g: LinearLayout, title: String, sub: String?, right: View?): TextView? {
        if (g.childCount > 0) g.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(title, 15f))
        var subView: TextView? = null
        if (sub != null) { subView = text(sub, 12f, SUB).apply { setPadding(0, dp(3), 0, 0) }; col.addView(subView) }
        r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (right != null) r.addView(right)
        g.addView(r)
        return subView
    }

    private fun switch(on: Boolean) = Switch(this).apply {
        isChecked = on
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, 0xFF3A3A3C.toInt()))
    }

    /** 여러 개 중 하나 고르기 (값 목록) */
    private fun seg(key: String, options: List<Pair<String, Int>>, cur: Int, onPick: (Int) -> Unit): View {
        val box = LinearLayout(this).apply { background = round(0xFF0F1722.toInt(), 10); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val views = options.map { (name, v) ->
            text(name, 13f, 0xFFAEAEB2.toInt()).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { segs[key]?.invoke(v); onPick(v) }
                box.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(2) })
            }
        }
        val show = { v: Int ->
            views.forEachIndexed { i, tv ->
                val sel = options[i].second == v
                tv.background = if (sel) round(ACCENT, 8) else null
                tv.setTextColor(if (sel) Color.WHITE else 0xFFAEAEB2.toInt())
                tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        segs[key] = show
        show(cur)
        return box
    }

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
        tc.addView(text("움직임 녹화", 18f, bold = true))
        tc.addView(text("움직이면 홈어시스턴트에 자동으로 녹화", 12f, SUB))
        top.addView(tc)
        root.addView(top)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(24)) }

        // 잠자기 경고
        warn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(0xFF3A2A12.toInt(), 14, 0xFF7A5A20.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }
        warnText = text("", 13f, 0xFFFFD9A0.toInt())
        warn.addView(warnText)
        warn.addView(text("잠자기 끄기 (녹화는 계속, 위치 이동만)", 14f, Color.WHITE, true).apply {
            background = round(0xFF7A5A20.toInt(), 16)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { turnOffIdleStop() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        body.addView(warn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        val g1 = group(body)
        swOn = switch(false)
        row(g1, "움직임 녹화", "카메라가 움직임을 감지하면 녹화 시작", swOn)
        row(g1, "저장 위치", null, text("홈어시스턴트", 13f, Color.WHITE, true).apply {
            background = round(ACCENT, 8); setPadding(dp(10), dp(6), dp(10), dp(6))
        })
        row(g1, "움직임이 멈춘 뒤 더 녹화", "1분 단위로 이어서 녹화해요",
            seg("post", listOf("10초" to 10, "30초" to 30, "1분" to 60), post) { post = it })

        label(body, "감도")
        val g2 = group(body)
        row(g2, "민감도", null, seg("thr", Motion.SENS, thr) { thr = it; graph.thr = it })
        graph = LiveGraph(this)
        g2.addView(graph, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply {
            setMargins(dp(14), dp(4), dp(14), 0)
        })
        liveInfo = text("최근 10분 동안 카메라가 잰 움직임이에요. 손을 흔들어 보면서 민감도를 맞추면 돼요.", 12f, SUB).apply {
            setPadding(dp(14), dp(6), dp(14), dp(12))
        }
        g2.addView(liveInfo)

        label(body, "알림 · 시간")
        val g3 = group(body)
        swNotify = switch(prefs.motionNotify.isNotEmpty())
        notifyInfo = row(g3, "폰으로 알림", "홈어시스턴트 앱 알림 · 같은 움직임은 5분에 한 번", swNotify)!!
        swNotify.setOnCheckedChangeListener { _, on -> if (on) pickNotify() }
        swAway = switch(prefs.motionAwayOnly)
        row(g3, "집에 아무도 없을 때만", "HA 재실 정보(집에 있는 사람 수) 사용", swAway)
        row(g3, "오래된 영상 자동 삭제", "녹화영상 화면을 열 때 정리",
            seg("keep", listOf("끔" to 0, "7일" to 7, "14일" to 14, "30일" to 30), keep) { keep = it })
        if (prefs.motionNotify.isNotEmpty()) notifyInfo.text = "${prefs.motionNotify.removePrefix("notify.")} · 같은 움직임은 5분에 한 번"

        body.addView(text("움직임은 AI가 아니라 영상 데이터가 늘어나는 걸로 재요. 카메라가 돌아가는 동안은 재지 않아요.", 12f, SUB).apply {
            setPadding(dp(4), dp(4), dp(4), dp(12))
        })
        body.addView(text("저장", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = round(ACCENT, 24)
            setOnClickListener { save() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))

        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        Ui.install(this)
    }

    private fun load() {
        Thread {
            val st = Motion.status(prefs)
            val idle = runCatching {
                okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(prefs.camUrl()).build()).execute()
                    .use { org.json.JSONObject(it.body!!.string()) }
            }.getOrNull()
            ui.post {
                if (isFinishing) return@post
                if (st == null) { toast("카메라에 연결하지 못했어요 (카메라 프로그램이 옛 버전일 수도 있어요)"); return@post }
                camState = st
                idleState = idle
                swOn.isChecked = st.optInt("on") == 1
                post = st.optInt("post", 30); segs["post"]?.invoke(post)
                thr = st.optInt("thr", 100); segs["thr"]?.invoke(thr); graph.thr = thr
                showWarn()
            }
        }.start()
    }

    private fun showWarn() {
        val st = idleState ?: return
        val stop = if (st.has("idle_stop")) st.optInt("idle_stop") == 1 else st.optString("idle") == "sleep"
        warn.visibility = if (stop) View.VISIBLE else View.GONE
        warnText.text = "지금은 아무도 ${(st.optInt("delay", 180) + 59) / 60}분 동안 안 보면 카메라가 잠자기(녹화 멈춤)로 가요. 그동안은 움직임을 못 봐요."
    }

    private fun turnOffIdleStop() {
        val st = idleState ?: return
        val pos = st.optString("idle_pos").ifBlank { "none" }
        Thread {
            val ok = runCatching {
                okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder()
                    .url(prefs.camUrl("ipos=$pos&istop=0&delay=${st.optInt("delay", 180)}")).build()).execute()
                    .use { org.json.JSONObject(it.body!!.string()) }
            }.getOrNull()
            ui.post {
                if (ok == null) toast("카메라에 못 보냈어요") else {
                    idleState = ok; showWarn(); toast("잠자기를 껐어요 (위치 이동은 그대로)")
                }
            }
        }.start()
    }

    private fun pickNotify() {
        if (prefs.haToken.isEmpty()) { toast("설정에서 홈어시스턴트 토큰을 먼저 넣어 주세요"); swNotify.isChecked = false; return }
        notifyInfo.text = "홈어시스턴트에서 폰 목록을 받는 중…"
        Thread {
            val list = runCatching { HaMedia.notifyServices(prefs) }
            ui.post {
                val l = list.getOrNull()
                when {
                    l == null -> { toast("홈어시스턴트에 연결하지 못했어요"); swNotify.isChecked = false; notifyInfo.text = "홈어시스턴트 앱 알림" }
                    l.isEmpty() -> { toast("홈어시스턴트 앱이 깔린 폰이 없어요"); swNotify.isChecked = false; notifyInfo.text = "폰에 홈어시스턴트 앱이 필요해요" }
                    l.size == 1 -> setNotify(l[0])
                    else -> AlertDialog.Builder(this).setTitle("알림 받을 폰")
                        .setItems(l.map { it.removePrefix("notify.mobile_app_") }.toTypedArray()) { _, i -> setNotify(l[i]) }
                        .setOnCancelListener { swNotify.isChecked = prefs.motionNotify.isNotEmpty() }
                        .show()
                }
            }
        }.start()
    }

    private var pickedNotify: String? = null
    private fun setNotify(s: String) {
        pickedNotify = s
        notifyInfo.text = "${s.removePrefix("notify.")} · 같은 움직임은 5분에 한 번"
    }

    private fun save() {
        val on = swOn.isChecked
        val notify = if (swNotify.isChecked) (pickedNotify ?: prefs.motionNotify) else ""
        if (on && prefs.haToken.isEmpty()) { toast("설정에서 홈어시스턴트 토큰을 먼저 넣어 주세요"); return }
        // 카메라가 부를 HA 주소: 집 안 주소(숫자 IP)여야 함
        val uri = runCatching { java.net.URI(prefs.haUrl) }.getOrNull()
        val hh = uri?.let { "${it.host}:${if (it.port > 0) it.port else 80}" } ?: ""
        if (on && !Regex("""\d+\.\d+\.\d+\.\d+:\d+""").matches(hh)) {
            toast("설정의 홈어시스턴트 주소를 숫자 IP로 넣어 주세요 (예: http://192.168.50.243)"); return
        }
        toast("저장하는 중…")
        Thread {
            var err = ""
            prefs.motionNotify = notify
            prefs.motionAwayOnly = swAway.isChecked
            prefs.keepDays = keep
            if (on) runCatching { HaMedia.writeAutomation(prefs) }.onFailure { e ->
                err = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요"
                    else "홈어시스턴트에 자동화를 못 만들었어요 (관리자 토큰이 필요해요)"
            }
            if (err.isEmpty()) {
                val q = "set=1&on=${if (on) 1 else 0}&thr=$thr&post=$post&notify=${if (notify.isNotEmpty()) 1 else 0}&gap=300" +
                    if (on) "&hh=$hh&hid=${prefs.motionHookId}" else ""
                if (Motion.status(prefs, q) == null) err = "카메라에 설정을 못 보냈어요"
            }
            ui.post {
                if (err.isNotEmpty()) toast(err) else {
                    toast(if (on) "저장했어요 · 움직이면 홈어시스턴트에 녹화돼요" else "저장했어요 · 움직임 녹화 꺼짐")
                    finish()
                }
            }
        }.start()
    }

    private val liveTick = object : Runnable {
        override fun run() {
            Thread {
                val d = Motion.live(prefs)
                ui.post {
                    if (d != null && d.isNotEmpty()) {
                        graph.data = d
                        val now = d.last().toInt() and 0xFF
                        liveInfo.text = "지금 움직임 $now · 이 선(${graph.thr})을 넘으면 움직임으로 봐요. 손을 흔들어 보면서 민감도를 맞추면 돼요."
                    }
                }
            }.start()
            ui.postDelayed(this, 2000)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** 최근 10분 움직임 막대 + 문턱선 */
    class LiveGraph(ctx: Context) : View(ctx) {
        var data: ByteArray = ByteArray(0)
            set(v) { field = v; invalidate() }
        var thr = 100
            set(v) { field = v; invalidate() }
        private val d = ctx.resources.displayMetrics.density
        private val pLow = Paint().apply { color = 0xFF2A3A50.toInt() }
        private val pHi = Paint().apply { color = 0xFFFF9F0A.toInt() }
        private val pThr = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF64D2FF.toInt(); strokeWidth = d; style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(4 * d, 3 * d), 0f)
        }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val max = 255f
            val n = data.size
            if (n > 0) {
                val bw = w / n
                for (i in 0 until n) {
                    val v = data[i].toInt() and 0xFF
                    val top = h - (v / max) * h
                    c.drawRect(i * bw, top.coerceAtMost(h - d), (i + 1) * bw, h, if (v >= thr) pHi else pLow)
                }
            }
            val y = h - thr / max * h
            c.drawLine(0f, y, w, y, pThr)
        }
    }

    companion object {
        private const val BG = 0xFF000000.toInt()
        private const val PANEL = 0xFF1C1C1E.toInt()
        private const val LINE = 0xFF38383A.toInt()
        private const val ACCENT = 0xFF0A84FF.toInt()
        private const val SUB = 0xFF8E8E93.toInt()
    }
}
