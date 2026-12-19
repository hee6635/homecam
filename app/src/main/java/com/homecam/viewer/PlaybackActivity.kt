package com.homecam.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 녹화 재생: 위에 영상, 아래에 날짜 → 재생 버튼 → 시각과 움직임 이동 → 타임라인(녹화 칸 + 움직임 막대)
 * → 종류 칩 → 영상 카드(썸네일). 카메라 SD카드 영상과 홈어시스턴트(HA 미디어 → homecam) 영상을 함께 보여줌.
 * HA 움직임 녹화 파일은 이름 끝이 _m (카메라 움직임 감지 → HA 자동화가 녹화).
 */
class PlaybackActivity : Activity() {

    /** 영상 하나. start = 그날 0시부터 초 (시각을 모르면 -1), dur = 길이(초) */
    private class Clip(
        val day: String, val file: String, val size: Long, val haId: String?,
        val start: Int, var dur: Int, var durKnown: Boolean, val busy: Boolean, val autoRec: Boolean,
        val tl: Boolean = false,      // 베란다 타임랩스 (HA /media/timelapse/YYYYMMDD.mp4, 하루치 압축) — 타임라인에는 안 그림
    ) {
        val key = "$day/$file/" + (if (haId != null) "ha" else "sd")
        val ha get() = haId != null
        val end get() = start + dur
        var motion = autoRec          // 움직임 녹화이거나 움직임 기록과 겹침
        val manual get() = ha && !autoRec && !tl
    }

    private lateinit var prefs: Prefs
    private lateinit var thumbs: Thumbs
    private val ui = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val durs by lazy { getSharedPreferences("recdur", MODE_PRIVATE) }

    private var clips: List<Clip> = emptyList()          // 날짜·시각 순
    private var days: List<String> = emptyList()
    private var day = ""                                  // 지금 고른 날
    private var cur: Clip? = null                         // 재생 중인 영상
    private var loadedOnce = false
    private var haUrls: Map<String, String> = emptyMap()
    private val motionDays = HashMap<String, ByteArray?>()
    private val eventDays = HashMap<String, List<Motion.Event>>()
    private var filter = "all"
    private val tlTimes = HashMap<String, IntArray>()     // 날짜 → 타임랩스 장면별 실제 시각 (0시부터 초), 30장 = 1초

    /** 타임랩스 재생 위치(ms) ↔ 실제 시각 */
    private fun tlAt(ts: IntArray, ms: Long) = ts[(ms * 30 / 1000).toInt().coerceIn(0, ts.size - 1)]
    private fun tlMs(ts: IntArray, t: Double): Long {
        var i = ts.indexOfFirst { it >= t }
        if (i < 0) i = ts.size - 1
        return i * 1000L / 30
    }
    /** 타임랩스가 있는 구간 (1분 넘게 비면 끊음) — 타임라인 막대 */
    private fun tlSegs(ts: IntArray): List<TimelineView.Seg> {
        val out = ArrayList<TimelineView.Seg>()
        var a = ts[0]; var b = ts[0]
        for (t in ts) { if (t - b > 60) { out += TimelineView.Seg(a, b + 10, true); a = t }; b = t }
        out += TimelineView.Seg(a, b + 10, true)
        return out
    }
    private var selecting = false
    private val selected = HashSet<String>()
    private var storageText = ""

    // 화면
    private lateinit var frame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var btnSelect: TextView
    private lateinit var videoBox: FrameLayout
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var badge: TextView
    private lateinit var motionTag: TextView
    private lateinit var vpill: LinearLayout
    private lateinit var btnSound: TextView
    private lateinit var videoMsg: TextView
    private lateinit var fsBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var dateText: TextView
    private lateinit var controls: LinearLayout
    private lateinit var btnPlay: ImageView
    private lateinit var btnSpeed: TextView
    private lateinit var btnAb: TextView
    private lateinit var timeBox: LinearLayout
    private lateinit var bigTime: TextView
    private lateinit var timeline: TimelineView
    private lateinit var chips: LinearLayout
    private lateinit var secTitle: TextView
    private lateinit var secInfo: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var nav: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var selCount: TextView
    private lateinit var preview: PopupWindow
    private lateinit var previewImg: ImageView
    private lateinit var previewText: TextView

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var rate = 1f
    private var full = false
    private var soundOn = true
    private var abState = 0
    private var abA = 0L
    private var abB = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        prefs = Prefs(this)
        thumbs = Thumbs(this)
        buildViews()
        applyOrientation(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        loadList()
    }

    override fun onStop() {
        stopPlayer()
        if (::preview.isInitialized) preview.dismiss()
        super.onStop()
    }

    override fun onDestroy() {
        thumbs.close()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            full -> { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; applyOrientation(false) }
            selecting -> setSelecting(false)
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    // ───────────────────────── 화면 만들기 ─────────────────────────

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int = Ui.LABEL, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** 테두리 있는 알약 버튼 */
    private fun pill(s: String, bold: Boolean = false, onClick: () -> Unit) = text(s, 13f, Ui.LABEL, bold).apply {
        gravity = Gravity.CENTER
        background = round(Ui.PANEL2, 16)
        setPadding(dp(11), 0, dp(11), 0)
        setOnClickListener { onClick() }
    }

    private fun setPillOn(v: TextView, on: Boolean) {
        v.background = if (on) round(ACCENT, 16) else round(Ui.PANEL2, 16)
        v.setTextColor(if (on) Color.WHITE else Ui.LABEL)
    }

    private fun icon(res: Int, size: Int, tint: Int = Color.WHITE, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val p = dp(size / 4)
        setPadding(p, p, p, p)
        val tv = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        setBackgroundResource(tv.resourceId)
        setOnClickListener { onClick() }
    }

    private fun wrap() = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun match() = ViewGroup.LayoutParams.MATCH_PARENT

    private fun buildViews() {
        frame = FrameLayout(this).apply { setBackgroundColor(BG) }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        frame.addView(root)

        // ── 위쪽 줄: ‹ 우리집 거실 / 녹화 재생            선택  ⚙
        topBar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(6), dp(8), dp(6)) }
        topBar.addView(icon(R.drawable.ic_back, 44, ACCENT) { finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(2), 0, 0, 0) }
        tc.addView(text(prefs.camName, 17f, bold = true))
        tc.addView(text("녹화 재생", 12f, SUB))
        topBar.addView(tc, LinearLayout.LayoutParams(0, wrap(), 1f))
        btnSelect = pill("선택") { setSelecting(!selecting) }
        topBar.addView(btnSelect, LinearLayout.LayoutParams(wrap(), dp(32)))
        topBar.addView(icon(R.drawable.ic_settings, 44, ACCENT) {
            startActivity(Intent(this, MotionActivity::class.java))
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(4) })
        root.addView(topBar)

        // ── 영상
        videoBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoLayout = VLCVideoLayout(this)
        videoBox.addView(videoLayout)
        videoBox.addView(View(this).apply {
            setOnClickListener {
                if (full) fsBar.visibility = if (fsBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                else vpill.visibility = if (vpill.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        })
        badge = text("●  녹화 재생 · FHD", 11f, Color.WHITE).apply {
            background = round(0x99000000.toInt(), 6, 0x30FFFFFF)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            val s = android.text.SpannableString(text)
            s.setSpan(android.text.style.ForegroundColorSpan(0xFFFF453A.toInt()), 0, 1, 0)
            text = s
        }
        videoBox.addView(badge, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(10), dp(10), 0) })
        motionTag = text("움직임", 11f, 0xFF1A1206.toInt(), true).apply {
            background = round(0xE6FF9F0A.toInt(), 5)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            visibility = View.GONE
        }
        videoBox.addView(motionTag, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.TOP or Gravity.START).apply { setMargins(dp(10), dp(34), 0, 0) })
        videoMsg = text("녹화 목록을 받는 중…", 14f, 0xFFB8C2D0.toInt()).apply { gravity = Gravity.CENTER }
        videoBox.addView(videoMsg, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.CENTER))
        // 영상 위 알약: 소리 · 스냅샷 · 전체화면
        vpill = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(0xB80A1018.toInt(), 20, 0x24FFFFFF)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        fun vItem(res: Int, label: String, onClick: () -> Unit) = text("  $label", 12f, 0xFFE5E5EA.toInt()).apply {
            setCompoundDrawablesRelative(getDrawable(res)?.apply { setBounds(0, 0, dp(16), dp(16)) }, null, null, null)
            compoundDrawableTintList = ColorStateList.valueOf(0xFFE5E5EA.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onClick() }
        }
        btnSound = vItem(R.drawable.ic_volume_up, "소리") { toggleSound() }
        vpill.addView(btnSound)
        vpill.addView(vItem(R.drawable.ic_photo, "스냅샷") { snapshot() })
        vpill.addView(vItem(R.drawable.ic_fullscreen, "전체화면") { toggleFull() })
        videoBox.addView(vpill, FrameLayout.LayoutParams(wrap(), dp(34), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(10) })
        // 전체 화면일 때 아래쪽에 겹쳐 보이는 칸 (재생 버튼 + 타임라인을 이리로 옮김)
        fsBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bottom_fade)
            setPadding(dp(16), dp(24), dp(16), dp(6))
            visibility = View.GONE
        }
        videoBox.addView(fsBar, FrameLayout.LayoutParams(match(), wrap(), Gravity.BOTTOM))
        root.addView(videoBox, LinearLayout.LayoutParams(match(), dp(220)))

        // ── 날짜 + 재생 버튼
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(14), dp(12), dp(14), 0)
        }
        val date = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(Ui.PANEL, 18)
            setPadding(dp(4), 0, dp(4), 0)
        }
        date.addView(text("‹", 20f, SUB).apply { gravity = Gravity.CENTER; setOnClickListener { stepDay(-1) } }, LinearLayout.LayoutParams(dp(40), match()))
        dateText = text("", 14f, bold = true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { showCalendar() }
        }
        date.addView(dateText, LinearLayout.LayoutParams(0, match(), 1f))
        date.addView(text("›", 20f, SUB).apply { gravity = Gravity.CENTER; setOnClickListener { stepDay(1) } }, LinearLayout.LayoutParams(dp(40), match()))
        panel.addView(date, LinearLayout.LayoutParams(dp(270), dp(38)).apply { gravity = Gravity.CENTER_HORIZONTAL })

        controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, dp(12)) }
        btnSpeed = pill("1.0x") { speedMenu(btnSpeed) }
        controls.addView(btnSpeed, LinearLayout.LayoutParams(wrap(), dp(32)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        controls.addView(pill("◀ 10초", true) { skip(-10_000) }, LinearLayout.LayoutParams(wrap(), dp(34)))
        btnPlay = ImageView(this).apply {
            setImageResource(R.drawable.ic_play)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT) }
            setPadding(dp(13), dp(13), dp(13), dp(13))
            elevation = dp(6).toFloat()
            setOnClickListener { togglePause() }
        }
        controls.addView(btnPlay, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(10); marginEnd = dp(10) })
        controls.addView(pill("10초 ▶", true) { skip(10_000) }, LinearLayout.LayoutParams(wrap(), dp(34)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        btnAb = pill("구간 반복") { cycleAb() }
        controls.addView(btnAb, LinearLayout.LayoutParams(wrap(), dp(32)))
        panel.addView(controls)

        // ── 시각 + 움직임 이동 + 타임라인
        timeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL) }
        timeBox.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(match(), 1))
        val trow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(2)) }
        bigTime = text("--:--:--", 21f, bold = true)
        trow.addView(bigTime, LinearLayout.LayoutParams(0, wrap(), 1f))
        trow.addView(pill("◀ 이전 움직임", true) { jumpMotion(-1) }, LinearLayout.LayoutParams(wrap(), dp(32)))
        trow.addView(pill("다음 ▶", true) { jumpMotion(1) }, LinearLayout.LayoutParams(wrap(), dp(32)).apply { marginStart = dp(6) })
        timeBox.addView(trow)
        timeline = TimelineView(this).apply {
            onMove = { t -> bigTime.text = clock(t.toInt()); bigTime.setTextColor(ACCENT); showPreview(t) }
            onRelease = { hidePreview(); bigTime.setTextColor(if (full) Color.WHITE else Ui.LABEL) }
            onSeek = { t -> seekTo(t) }
        }
        timeBox.addView(timeline, LinearLayout.LayoutParams(match(), dp(74)).apply { topMargin = dp(4) })
        val legend = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(2)) }
        fun leg(c: Int, s: String) {
            legend.addView(View(this).apply { background = round(c, 2) }, LinearLayout.LayoutParams(dp(9), dp(9)))
            legend.addView(text(" $s", 11f, SUB).apply { setPadding(0, 0, dp(12), 0) })
        }
        leg(ORANGE, "움직임"); leg(HA_COLOR, "홈어시스턴트 녹화"); leg(SD_COLOR, "SD카드")
        timeBox.addView(legend)
        timeBox.addView(text("끌어서 이동 · 두 손가락으로 시간대 확대/축소", 11f, SUB).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(10)) })

        // ── 아래 스크롤 부분
        scroll = ScrollView(this).apply { isFillViewport = true }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(panel)   // 날짜·재생 버튼은 영상 바로 아래 고정 (스크롤해도 안 잘림)
        body.addView(timeBox)
        chips = LinearLayout(this).apply { setPadding(dp(14), dp(14), dp(14), dp(4)) }
        body.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })
        val sec = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(8)) }
        secTitle = text("", 15f, bold = true)
        sec.addView(secTitle, LinearLayout.LayoutParams(0, wrap(), 1f))
        secInfo = text("", 11f, SUB)
        sec.addView(secInfo)
        body.addView(sec)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(14), dp(100)) }
        body.addView(listBox)
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(match(), 0, 1f))
        setContentView(frame)
        Ui.fitBars(frame)
        Ui.install(this)

        // ── 떠 있는 아래 탭: 실시간 · 녹화영상 · 설정
        nav = LinearLayout(this).apply {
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
            col.addView(ImageView(this).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(c) }, LinearLayout.LayoutParams(dp(20), dp(20)))
            col.addView(text(label, 10f, c, on).apply { gravity = Gravity.CENTER; maxLines = 1 }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
            nav.addView(col, LinearLayout.LayoutParams(0, match(), 1f))
        }
        navItem(R.drawable.ic_videocam, "실시간", false) { finish() }
        navItem(R.drawable.ic_folder, "녹화영상", true) { scroll.smoothScrollTo(0, 0) }
        navItem(R.drawable.ic_assistant, "AI 비서", false) {
            startActivity(Intent(this, AssistActivity::class.java))
            finish()
        }
        navItem(R.drawable.ic_settings, "설정", false) {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open", "settings"))
            finish()
        }
        frame.addView(nav, FrameLayout.LayoutParams(dp(300), dp(56), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })

        // ── 고르기 모드 아래 줄
        selBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(Ui.NAV_BG, 28, LINE)
            elevation = dp(10).toFloat()
            setPadding(dp(8), 0, dp(8), 0)
            visibility = View.GONE
        }
        selBar.addView(pill("전체 선택") { selectAllVisible() }, LinearLayout.LayoutParams(wrap(), dp(36)))
        selCount = text("", 13f, Ui.LABEL).apply { gravity = Gravity.CENTER }
        selBar.addView(selCount, LinearLayout.LayoutParams(0, wrap(), 1f))
        selBar.addView(text("지우기", 14f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = round(Ui.RED, 18)
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { confirmDelete(clips.filter { it.key in selected }) }
        }, LinearLayout.LayoutParams(wrap(), dp(36)))
        frame.addView(selBar, FrameLayout.LayoutParams(match(), dp(56), Gravity.BOTTOM).apply { setMargins(dp(14), 0, dp(14), dp(16)) })

        // ── 타임라인을 끌 때 뜨는 미리보기
        val pv = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(0xFF0B121B.toInt(), 10, CYAN)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        previewImg = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.BLACK) }
        pv.addView(previewImg, LinearLayout.LayoutParams(dp(176), dp(99)))
        previewText = text("", 11f, Color.WHITE, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(3), 0, dp(3)) }
        pv.addView(previewText, LinearLayout.LayoutParams(dp(176), wrap()))
        preview = PopupWindow(pv, wrap(), wrap(), false).apply { isTouchable = false; elevation = dp(8).toFloat() }
    }

    // ───────────────────────── 세로 / 전체 화면 ─────────────────────────

    private fun moveTo(v: View, parent: ViewGroup, index: Int = -1) {
        (v.parent as? ViewGroup)?.removeView(v)
        parent.addView(v, index)
    }

    private fun toggleFull() {
        if (full) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            applyOrientation(false)
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            applyOrientation(true)
        }
    }

    private fun applyOrientation(land: Boolean) {
        full = land
        hidePreview()
        if (land) {
            topBar.visibility = View.GONE
            scroll.visibility = View.GONE
            nav.visibility = View.GONE
            selBar.visibility = View.GONE
            videoBox.layoutParams = LinearLayout.LayoutParams(match(), 0, 1f)
            moveTo(controls, fsBar)
            moveTo(timeBox, fsBar)
            timeBox.setBackgroundColor(0); bigTime.setTextColor(Color.WHITE)
            fsBar.visibility = View.VISIBLE
            hideSystemBars()
        } else {
            topBar.visibility = View.VISIBLE
            scroll.visibility = View.VISIBLE
            nav.visibility = if (selecting) View.GONE else View.VISIBLE
            selBar.visibility = if (selecting) View.VISIBLE else View.GONE
            val w = resources.displayMetrics.widthPixels
            videoBox.layoutParams = LinearLayout.LayoutParams(match(), w * 9 / 16)
            fsBar.visibility = View.GONE
            moveTo(controls, panel)
            moveTo(timeBox, body, 0)
            timeBox.setBackgroundColor(PANEL); bigTime.setTextColor(Ui.LABEL)
            showSystemBars()
        }
    }

    // ───────────────────────── 목록 받기 ─────────────────────────

    private fun loadList() {
        if (!loadedOnce) videoMsg.text = "녹화 목록을 받는 중…"
        Thread {
            // 카메라 SD카드
            var sdTotal = -1L
            var sdFree = -1L
            val cam: List<Clip>? = runCatching {
                http.newCall(Request.Builder().url(prefs.recUrl("list")).build()).execute().use { r ->
                    val o = JSONObject(r.body!!.string())
                    sdTotal = o.optLong("total_mb", -1)
                    sdFree = o.optLong("free_mb", -1)
                    val arr = o.getJSONArray("files")
                    (0 until arr.length()).map {
                        val f = arr.getJSONObject(it)
                        makeClip(f.getString("d"), f.getString("f"), f.optLong("s"), null, f.optBoolean("busy"), false)
                    }
                }
            }.getOrNull()
            // 홈어시스턴트 (토큰이 있을 때만): 목록 · 재생 주소 · 디스크, 오래된 것 정리
            var note = ""
            var bundle: HaMedia.Bundle? = null
            if (prefs.haToken.isNotEmpty()) {
                val keep = prefs.keepDays
                val cut = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(System.currentTimeMillis() - keep * 86400_000L))
                bundle = runCatching {
                    HaMedia.load(prefs, keep) { item ->
                        val d = Regex("""(\d{8})_\d{6}""").find(item.title)?.groupValues?.get(1)
                        d != null && d < cut
                    }
                }.getOrElse { e ->
                    note = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요" else "홈어시스턴트 녹화 목록을 못 받았어요"
                    null
                }
            }
            // 베란다 타임랩스 (HA 애드온이 만든 하루치 영상)
            val tl = if (prefs.haToken.isEmpty() || bundle == null) emptyList()
                else runCatching { HaMedia.timelapse(prefs) }.getOrDefault(emptyList())
            val ha = (bundle?.items?.map { haClip(it) } ?: emptyList()) +
                tl.map { (it, _) -> Clip(it.title.take(8), "타임랩스", 0, it.id, -1, 0, false, false, false, tl = true) }
            ui.post {
                if (isFinishing) return@post
                if (note.isNotEmpty()) toast(note)
                haUrls = (bundle?.urls ?: emptyMap()) + tl.associate { (it, u) -> it.id to u }
                storageText = listOfNotNull(
                    bundle?.disk?.let { String.format(Locale.KOREA, "홈어시스턴트 %.1f GB 남음", it.first) },
                    when {
                        cam == null -> null
                        sdTotal > 0 -> String.format(Locale.KOREA, "SD카드 %.1f GB 남음", sdFree / 1024.0)
                        else -> null
                    },
                ).joinToString(" · ")
                if (cam == null && ha.isEmpty()) {
                    videoMsg.text = "카메라에 연결하지 못했어요 (${prefs.host})"
                    videoMsg.visibility = View.VISIBLE
                    return@post
                }
                setClips((cam ?: emptyList()) + ha)
            }
        }.start()
    }

    /** "HH-MM-SS.mp4" → 그날 초 */
    private fun secOf(file: String): Int {
        val p = file.removeSuffix(".mp4").split("-").mapNotNull { it.toIntOrNull() }
        return if (p.size == 3) p[0] * 3600 + p[1] * 60 + p[2] else -1
    }

    private fun makeClip(day: String, file: String, size: Long, haId: String?, busy: Boolean, auto: Boolean): Clip {
        val key = "$day/$file/" + (if (haId != null) "ha" else "sd")
        val known = durs.getInt(key, 0)
        return Clip(day, file, size, haId, secOf(file), if (known > 0) known else if (auto) 60 else 300, known > 0, busy, auto)
    }

    /** HA 파일 이름 "20261213_130520.mp4" (움직임 녹화는 "_m" 이 붙음) → 날짜 20261213, "13-05-20.mp4" */
    private fun haClip(it: HaMedia.Item): Clip {
        val m = Regex("""(\d{8})_(\d{2})(\d{2})(\d{2})""").find(it.title)
        val auto = it.title.contains("_m")
        return if (m != null) {
            val (d, hh, mm, ss) = m.destructured
            makeClip(d, "$hh-$mm-$ss.mp4", 0, it.id, false, auto)
        } else Clip("기타", it.title, 0, it.id, -1, 0, false, false, auto)
    }

    private fun urlOf(c: Clip): String? = if (c.ha) haUrls[c.haId] else prefs.recFileUrl(c.day, c.file)

    private fun setClips(all: List<Clip>) {
        val sorted = all.sortedWith(compareBy({ it.day }, { it.start }, { it.ha }))
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val nowSec = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 3600 + it.get(Calendar.MINUTE) * 60 + it.get(Calendar.SECOND) }
        // 길이를 모르는 것: 같은 종류의 다음 영상까지(최대 기본 길이). 지금 녹화 중인 건 지금까지
        val lastManual = sorted.lastOrNull { it.manual && it.start >= 0 }
        for ((i, c) in sorted.withIndex()) {
            if (c.start < 0 || c.durKnown) continue
            val next = sorted.subList(i + 1, sorted.size).firstOrNull { it.day == c.day && it.ha == c.ha && it.autoRec == c.autoRec && it.start >= 0 }
            var d = c.dur
            if (next != null && next.start > c.start) d = minOf(d, next.start - c.start)
            val live = c.busy || (c === lastManual && prefs.haRecEndsAt > System.currentTimeMillis())
            if (live && c.day == today && nowSec > c.start) d = nowSec - c.start
            c.dur = d.coerceAtLeast(5)
        }
        clips = sorted
        days = sorted.map { it.day }.distinct()
        val keep = cur?.key
        cur = keep?.let { k -> sorted.firstOrNull { it.key == k } }
        selected.retainAll(sorted.map { it.key }.toSet())
        if (clips.isEmpty()) {
            videoMsg.text = "녹화된 영상이 없어요\n실시간 화면의 ⏺ 녹화나 설정의 움직임 녹화를 켜 보세요"
            videoMsg.visibility = View.VISIBLE
            day = ""
            showDay()
            loadedOnce = true
            return
        }
        if (day !in days) day = days.filter { it != "기타" }.lastOrNull() ?: days.last()
        showDay()
        loadMotion(day)
        if (!loadedOnce) {
            loadedOnce = true
            clips.lastOrNull { it.day == day && it.start >= 0 }?.let { playClip(it, 0) }
                ?: run { videoMsg.text = "영상을 고르세요"; videoMsg.visibility = View.VISIBLE }
        }
    }

    /** 그날 카메라 움직임 기록 (막대 + 이벤트) */
    private fun loadMotion(d: String) {
        if (d.isEmpty() || d == "기타") return
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        if (motionDays.containsKey(d) && d != today) { applyMotion(d); return }
        Thread {
            val bins = Motion.day(prefs, d)
            val ev = Motion.events(prefs, d)
            ui.post {
                motionDays[d] = bins
                eventDays[d] = ev
                applyMotion(d)
            }
        }.start()
    }

    private fun applyMotion(d: String) {
        val ev = eventDays[d] ?: emptyList()
        val f = SimpleDateFormat("yyyyMMdd", Locale.US)
        val dayStart = runCatching { f.parse(d)!!.time / 1000 }.getOrDefault(0L)
        for (c in clips) if (c.day == d && c.start >= 0 && !c.autoRec) {
            c.motion = ev.any { e -> e.start - dayStart < c.end && e.end - dayStart > c.start }
        }
        if (d == day) {
            timeline.motion = motionDays[d]
            showDay()
        }
    }

    // ───────────────────────── 날짜 / 타임라인 / 목록 ─────────────────────────

    private fun stepDay(dir: Int) {
        val real = days.filter { it != "기타" }
        if (real.isEmpty()) return
        val i = real.indexOf(day)
        val n = if (i < 0) real.size - 1 else i + dir
        if (n < 0) { toast("이전 녹화가 없어요"); return }
        if (n >= real.size) { toast("가장 최근 날이에요"); return }
        selectDay(real[n])
    }

    private fun selectDay(d: String) {
        if (d == day) return
        day = d
        timeline.motion = motionDays[d]
        showDay()
        loadMotion(d)
        val last = clips.lastOrNull { it.day == d && it.start >= 0 }
        if (last != null) { timeline.jumpTo(last.start.toDouble()); bigTime.text = clock(last.start) }
    }

    private fun showDay() {
        dateText.text = if (day.isEmpty()) "녹화 없음" else "📅  ${dayLong(day)}  ▾"
        dateText.isSingleLine = true
        val list = clips.filter { it.day == day }
        val c = cur
        val ts = if (c != null && c.tl && c.day == day) tlTimes[day] else null
        // 타임랩스를 보는 중이면 타임라인은 타임랩스가 담긴 구간을 보여 줌
        timeline.segs = if (ts != null) tlSegs(ts) else list.filter { it.start >= 0 }.map { TimelineView.Seg(it.start, it.end, it.ha) }
        if (c != null && c.day == day && !timeline.busy) {
            if (ts != null) timeline.setTime(tlAt(ts, player?.time ?: 0).toDouble())
            else if (!c.tl) timeline.setTime(c.start + (player?.time ?: 0) / 1000.0)
        }

        // 종류 칩
        chips.removeAllViews()
        val counts = listOf("all" to "전체 ${list.size}", "motion" to "움직임 ${list.count { it.motion }}",
            "manual" to "수동 ${list.count { it.manual }}", "tl" to "타임랩스 ${list.count { it.tl }}")
        for ((k, label) in counts) {
            val p = pill(label, true) { filter = k; showDay() }
            setPillOn(p, filter == k)
            chips.addView(p, LinearLayout.LayoutParams(wrap(), dp(32)).apply { marginEnd = dp(6) })
        }
        val shown = list.filter { when (filter) { "motion" -> it.motion; "manual" -> it.manual; "tl" -> it.tl; else -> true } }
            .sortedBy { if (it.tl) 1 else 0 }      // 거꾸로 그리니 타임랩스가 맨 위
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        secTitle.text = if (day == today) "오늘의 녹화" else if (day.isEmpty()) "녹화" else "${dayShort(day)} 녹화"
        secInfo.text = storageText
        listBox.removeAllViews()
        if (shown.isEmpty()) listBox.addView(LinearLayout(this).apply {
            // 빈 화면: 제미나이로 그린 그림 + 안내
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = round(PANEL, 14); setPadding(dp(16), dp(10), dp(16), dp(20))
            addView(ImageView(this@PlaybackActivity).apply { setImageResource(R.drawable.art_empty); scaleType = ImageView.ScaleType.FIT_CENTER },
                LinearLayout.LayoutParams(dp(150), dp(150)))
            addView(text(if (list.isEmpty()) "이 날은 녹화가 없어요" else "이 종류의 영상이 없어요", 15f, Ui.LABEL, true).apply { gravity = Gravity.CENTER })
            addView(text("움직임이 생기거나 ⏺를 누르면 여기에 쌓여요", 12f, SUB).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) })
        })
        for (clip in shown.reversed()) listBox.addView(card(clip))
        updateSelCount()
    }

    private fun card(c: Clip): View {
        val playing = cur?.key == c.key
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(if (playing) 0xFFE8F1FF.toInt() else Ui.PANEL, 14, if (playing) ACCENT else 0)
            setPadding(dp(8), dp(8), dp(4), dp(8))
            setOnClickListener {
                if (selecting) { toggleSel(c); showDay() } else playClip(c, 0)
            }
            setOnLongClickListener { if (!selecting) setSelecting(true); toggleSel(c); showDay(); true }
        }
        if (selecting) {
            val on = c.key in selected
            row.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (on) setColor(ACCENT) else setStroke(dp(2), 0xFFC7C7CC.toInt())
                }
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8); marginStart = dp(2) })
        }
        // 썸네일
        val th = FrameLayout(this).apply { background = round(Color.BLACK, 8); clipToOutline = true }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        th.addView(iv, FrameLayout.LayoutParams(match(), match()))
        val tagText = when { c.tl -> "타임랩스"; c.motion -> "움직임"; c.manual -> "수동"; else -> "SD" }
        th.addView(text(tagText, 9f, if (c.motion && !c.tl) 0xFF1A1206.toInt() else Color.WHITE, true).apply {
            background = round(if (c.tl) 0xE68B5CF6.toInt() else if (c.motion) 0xEBFF9F0A.toInt() else if (c.ha) 0xE630D158.toInt() else 0xE60A84FF.toInt(), 4)
            setPadding(dp(4), 0, dp(4), 0)
        }, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(3), 0, 0, dp(3)) })
        if (c.start >= 0) th.addView(text(String.format(Locale.US, "%d:%02d", c.dur / 60, c.dur % 60), 9f, Color.WHITE).apply {
            background = round(0xB3000000.toInt(), 4)
            setPadding(dp(4), 0, dp(4), 0)
        }, FrameLayout.LayoutParams(wrap(), wrap(), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(3), dp(3)) })
        row.addView(th, LinearLayout.LayoutParams(dp(92), dp(52)))
        if (!c.busy) thumbs.load(c.key, { urlOf(c) }, minOf(1000L, c.dur * 500L), iv)

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
        col.addView(text(if (c.tl) "베란다 타임랩스" else if (c.start >= 0) clock(c.start) else c.file, 15f, bold = true))
        val sub = ArrayList<String>()
        sub += when {
            c.tl -> "하루 압축 · 10초마다 한 장 · 지난 정시까지"
            c.autoRec -> "움직임 녹화"; c.manual -> "수동 녹화"; c.motion -> "SD카드 · 움직임"; else -> "SD카드"
        }
        if (c.start >= 0) sub += durLabel(c)
        if (c.size > 0) sub += String.format(Locale.KOREA, "%.0f MB", c.size / 1048576.0)
        if (c.busy) sub += "녹화 중"
        if (playing) sub += "재생 중"
        col.addView(text(sub.joinToString(" · "), 11f, SUB).apply { setPadding(0, dp(3), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, wrap(), 1f))
        if (playing) row.addView(View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(HA_COLOR) }
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
        if (!selecting) row.addView(text("⋮", 20f, SUB).apply {
            gravity = Gravity.CENTER
            setOnClickListener { v -> clipMenu(v, c) }
        }, LinearLayout.LayoutParams(dp(36), dp(44)))
        val wrapV = FrameLayout(this)
        wrapV.addView(row, FrameLayout.LayoutParams(match(), wrap()).apply { bottomMargin = dp(8) })
        return wrapV
    }

    private fun clipMenu(v: View, c: Clip) {
        val m = PopupMenu(this, v)
        m.menu.add(0, 1, 0, "재생")
        m.menu.add(0, 2, 1, "폰에 저장")
        if (!c.busy && !c.tl) m.menu.add(0, 3, 2, "지우기")   // 타임랩스는 애드온이 매시간 다시 만들고 7일 뒤 지움
        m.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> playClip(c, 0)
                2 -> saveToPhone(c)
                3 -> confirmDelete(listOf(c))
            }
            true
        }
        m.show()
    }

    // ───────────────────────── 달력 ─────────────────────────

    private fun showCalendar() {
        if (days.isEmpty()) return
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        val cal = Calendar.getInstance().apply { time = runCatching { fmt.parse(day)!! }.getOrDefault(Date()); set(Calendar.DAY_OF_MONTH, 1) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(8)); setBackgroundColor(Ui.PANEL) }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = text("", 16f, bold = true).apply { gravity = Gravity.CENTER }
        val grid = GridLayout(this).apply { columnCount = 7 }
        var dlg: AlertDialog? = null
        fun render() {
            title.text = SimpleDateFormat("yyyy년 M월", Locale.KOREA).format(cal.time)
            grid.removeAllViews()
            val cw = (resources.displayMetrics.widthPixels - dp(100)) / 7
            for (w in listOf("일", "월", "화", "수", "목", "금", "토"))
                grid.addView(text(w, 11f, SUB).apply { gravity = Gravity.CENTER }, GridLayout.LayoutParams().apply { width = cw; height = dp(24) })
            val c2 = cal.clone() as Calendar
            val blanks = c2.get(Calendar.DAY_OF_WEEK) - 1
            repeat(blanks) { grid.addView(View(this), GridLayout.LayoutParams().apply { width = cw; height = dp(44) }) }
            val n = c2.getActualMaximum(Calendar.DAY_OF_MONTH)
            for (dn in 1..n) {
                c2.set(Calendar.DAY_OF_MONTH, dn)
                val key = fmt.format(c2.time)
                val has = key in days
                val mot = has && clips.any { it.day == key && it.motion }
                val sel = key == day
                val cell = FrameLayout(this)
                cell.addView(text("$dn", 14f, if (sel) Color.WHITE else if (has) Ui.LABEL else 0xFFC7C7CC.toInt(), sel).apply {
                    gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(7), 0, 0)
                    if (sel) background = round(ACCENT, 10)
                }, FrameLayout.LayoutParams(match(), match()).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
                if (has) cell.addView(View(this).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (sel) Color.WHITE else if (mot) ORANGE else HA_COLOR) }
                }, FrameLayout.LayoutParams(dp(5), dp(5), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(7) })
                if (has) cell.setOnClickListener { dlg?.dismiss(); selectDay(key) }
                grid.addView(cell, GridLayout.LayoutParams().apply { width = cw; height = dp(44) })
            }
        }
        head.addView(text("‹", 22f, SUB).apply { gravity = Gravity.CENTER; setOnClickListener { cal.add(Calendar.MONTH, -1); render() } }, LinearLayout.LayoutParams(dp(44), dp(40)))
        head.addView(title, LinearLayout.LayoutParams(0, wrap(), 1f))
        head.addView(text("›", 22f, SUB).apply { gravity = Gravity.CENTER; setOnClickListener { cal.add(Calendar.MONTH, 1); render() } }, LinearLayout.LayoutParams(dp(44), dp(40)))
        box.addView(head)
        box.addView(grid)
        val leg = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(4)) }
        leg.addView(text("●", 11f, ORANGE)); leg.addView(text(" 움직임 있었던 날    ", 11f, SUB))
        leg.addView(text("●", 11f, HA_COLOR)); leg.addView(text(" 녹화만 있는 날", 11f, SUB))
        box.addView(leg)
        render()
        dlg = AlertDialog.Builder(this).setView(box).create()
        dlg.window?.setBackgroundDrawable(round(Ui.PANEL, 20))
        dlg.show()
    }

    // ───────────────────────── 고르기 / 지우기 / 저장 ─────────────────────────

    private fun setSelecting(on: Boolean) {
        selecting = on
        if (!on) selected.clear()
        btnSelect.text = if (on) "취소" else "선택"
        if (!full) {
            nav.visibility = if (on) View.GONE else View.VISIBLE
            selBar.visibility = if (on) View.VISIBLE else View.GONE
        }
        showDay()
    }

    private fun toggleSel(c: Clip) {
        if (c.busy) { toast("녹화 중인 영상은 못 골라요"); return }
        if (c.tl) { toast("타임랩스는 7일 지나면 저절로 지워져요"); return }
        if (!selected.remove(c.key)) selected.add(c.key)
    }

    private fun selectAllVisible() {
        val vis = clips.filter { it.day == day && !it.busy && !it.tl && when (filter) { "motion" -> it.motion; "manual" -> it.manual; else -> true } }
        if (vis.all { it.key in selected }) vis.forEach { selected.remove(it.key) } else vis.forEach { selected.add(it.key) }
        showDay()
    }

    private fun updateSelCount() {
        if (::selCount.isInitialized) selCount.text = "${selected.size}개 선택"
    }

    private fun confirmDelete(list: List<Clip>) {
        if (list.isEmpty()) { toast("지울 영상을 골라 주세요"); return }
        val msg = if (list.size == 1) {
            val c = list[0]
            "${dayShort(c.day)} ${if (c.start >= 0) clock(c.start) else c.file} 영상을 ${if (c.ha) "홈어시스턴트" else "카메라 SD카드"}에서 지울까요?"
        } else "고른 영상 ${list.size}개를 지울까요?"
        AlertDialog.Builder(this)
            .setTitle("영상 지우기")
            .setMessage("$msg\n지우면 되돌릴 수 없어요.")
            .setNegativeButton("취소", null)
            .setPositiveButton("지우기") { _, _ -> delete(list) }
            .show()
    }

    private fun delete(list: List<Clip>) {
        if (list.any { it.key == cur?.key }) {
            stopPlayer()
            cur = null
            btnPlay.setImageResource(R.drawable.ic_play)
            motionTag.visibility = View.GONE
            videoMsg.text = "영상을 고르세요"
            videoMsg.visibility = View.VISIBLE
        }
        toast("지우는 중…")
        Thread {
            var ok = 0
            var fail = ""
            for ((d, items) in list.filter { !it.ha }.groupBy { it.day }) {
                val all = clips.count { it.day == d && !it.ha && !it.busy } == items.size && items.size > 1
                val queries = if (all) listOf("delday=$d") else items.map { "dd=${it.day}&df=${it.file}" }
                for (q in queries) runCatching {
                    http.newCall(Request.Builder().url(prefs.recUrl(q)).build()).execute().use { r ->
                        val o = JSONObject(r.body!!.string())
                        if (o.optBoolean("ok")) ok += if (all) items.size else 1
                        else if (o.optString("error") == "recording") fail = "녹화 중인 영상은 못 지워요"
                    }
                }.onFailure { fail = "카메라에 연결하지 못했어요" }
            }
            val ha = list.filter { it.ha }
            if (ha.isNotEmpty()) runCatching { HaMedia.remove(prefs, ha.map { it.haId!! }); ok += ha.size }.onFailure { e ->
                fail = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요" else "홈어시스턴트에서 못 지웠어요 (관리자 토큰이 필요해요)"
            }
            for (c in list) durs.edit().remove(c.key).apply()
            ui.post {
                if (isFinishing) return@post
                toast(if (fail.isEmpty()) "${ok}개 지웠어요" else if (ok > 0) "${ok}개 지웠어요 · $fail" else fail)
                if (selecting) setSelecting(false)
                loadList()
            }
        }.start()
    }

    private fun saveToPhone(c: Clip) {
        val url = urlOf(c) ?: run { toast("영상 주소를 못 받았어요"); return }
        toast("폰에 저장하는 중…")
        Thread {
            val ok = runCatching {
                val name = "HomeCam_${c.day}_${c.file.removeSuffix(".mp4").replace("-", "")}.mp4"
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HomeCam")
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
                val dl = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
                dl.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
                    contentResolver.openOutputStream(uri)!!.use { out -> r.body!!.byteStream().copyTo(out) }
                }
            }.isSuccess
            ui.post { toast(if (ok) "동영상(Movies/HomeCam)에 저장했어요" else "저장하지 못했어요") }
        }.start()
    }

    // ───────────────────────── 재생 ─────────────────────────

    /** 타임라인에서 고른 시각으로: 그 시각 영상이 없으면 다음 영상부터 */
    private fun seekTo(t: Double) {
        // 타임랩스를 보는 중: 그 시각 장면으로 (베란다를 안 보던 구간이면 다음 장면)
        val tc = cur
        val ts = if (tc != null && tc.tl && tc.day == day) tlTimes[day] else null
        val mp0 = player
        if (ts != null && mp0 != null) {
            if (t > ts.last() + 10) toast("이 뒤로는 타임랩스가 없어요")
            else if (ts.none { kotlin.math.abs(it - t) <= 60 }) toast("베란다를 안 보던 때라 ${clock(ts.first { it >= t })}부터 볼게요")
            mp0.time = tlMs(ts, t).coerceAtMost(maxOf(0, mp0.length - 200))
            if (!mp0.isPlaying) mp0.play()
            return
        }
        val list = clips.filter { it.day == day && it.start >= 0 }
        val at = list.filter { it.start <= t && t < it.end }.maxByOrNull { it.start }
        if (at != null) {
            val off = ((t - at.start) * 1000).toLong()
            val mp = player
            if (at.key == cur?.key && mp != null && mp.length > 0) {
                mp.time = off.coerceAtMost(mp.length - 500)
                if (!mp.isPlaying) mp.play()
            } else playClip(at, off)
            return
        }
        val next = list.firstOrNull { it.start > t }
        if (next != null) {
            toast("녹화 없는 구간이라 ${clock(next.start)} 영상부터 볼게요")
            playClip(next, 0)
        } else {
            toast("이 뒤로는 녹화가 없어요")
            cur?.let { c -> if (c.day == day) timeline.jumpTo(c.start + (player?.time ?: 0) / 1000.0) }
        }
    }

    /** 이전/다음 움직임: 움직임 기록의 시작 시각과 움직임 영상의 시작 */
    private fun jumpMotion(dir: Int) {
        val f = SimpleDateFormat("yyyyMMdd", Locale.US)
        val dayStart = runCatching { f.parse(day)!!.time / 1000 }.getOrDefault(0L)
        val marks = (eventDays[day].orEmpty().map { (it.start - dayStart).toInt() } +
            clips.filter { it.day == day && it.motion && it.start >= 0 }.map { it.start })
            .filter { m -> clips.any { it.day == day && it.start >= 0 && m < it.end && m + 60 > it.start } }
            .distinct().sorted()
        val t = timeline.time
        val target = if (dir > 0) marks.firstOrNull { it > t + 2 } else marks.lastOrNull { it < t - 2 }
        if (target == null) { toast(if (dir > 0) "다음 움직임이 없어요" else "이전 움직임이 없어요"); return }
        timeline.jumpTo(target.toDouble())
        seekTo(target.toDouble())
    }

    private fun playClip(c: Clip, offsetMs: Long) {
        stopPlayer()
        cur = c
        abState = 0; showAb()
        // 타임랩스: 장면별 실제 시각을 받아 두면 타임라인·시각이 같이 움직임
        if (c.tl) Thread {      // 오늘 것은 매시간 늘어나니 열 때마다 새로 받음
            val ts = HaMedia.timelapseTimes(prefs, c.haId!!)
            ui.post { if (ts != null && !isFinishing) { tlTimes[c.day] = ts; if (cur === c) showDay() } }
        }.start()
        if (c.day != day) { day = c.day; timeline.motion = motionDays[day]; loadMotion(day) }
        showDay()
        if (c.start >= 0) {
            timeline.jumpTo(c.start + offsetMs / 1000.0)
            bigTime.text = clock(c.start + (offsetMs / 1000).toInt())
        }
        motionTag.visibility = if (c.motion) View.VISIBLE else View.GONE
        videoMsg.text = "불러오는 중…"
        videoMsg.visibility = View.VISIBLE
        val known = urlOf(c)
        if (known != null) { startMedia(known, offsetMs); return }
        // HA 주소를 아직 못 받았으면 지금 받음
        Thread {
            val u = runCatching { HaMedia.playUrl(prefs, c.haId!!) }.getOrNull()
            ui.post {
                if (isFinishing || cur !== c) return@post
                if (u == null) { videoMsg.text = "홈어시스턴트에서 이 영상을 못 가져왔어요"; return@post }
                haUrls = haUrls + (c.haId!! to u)
                startMedia(u, offsetMs)
            }
        }.start()
    }

    private fun startMedia(url: String, offsetMs: Long) {
        val vlc = LibVLC(this, arrayListOf("--aout=opensles"))
        val mp = MediaPlayer(vlc)
        mp.attachViews(videoLayout, null, false, false)
        mp.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.EndReached -> ui.post { playNext() }
                MediaPlayer.Event.EncounteredError -> ui.post { videoMsg.text = "이 영상을 열지 못했어요"; videoMsg.visibility = View.VISIBLE }
                MediaPlayer.Event.Playing -> ui.post {
                    btnPlay.setImageResource(R.drawable.ic_pause)
                    videoMsg.visibility = View.GONE
                    player?.let { p -> if (rate != 1f) p.rate = rate; p.volume = if (soundOn) 100 else 0 }
                }
                MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> ui.post { btnPlay.setImageResource(R.drawable.ic_play) }
            }
        }
        val media = Media(vlc, Uri.parse(url))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=1500")
        if (offsetMs > 1000) media.addOption(":start-time=" + String.format(Locale.US, "%.1f", offsetMs / 1000.0))
        mp.media = media
        media.release()
        libVlc = vlc
        player = mp
        mp.play()
        ui.removeCallbacks(progressTick)
        ui.post(progressTick)
        if (full) {
            ui.removeCallbacks(hideFsBar)
            ui.postDelayed(hideFsBar, 5000)
        }
    }

    private fun playNext() {
        val c = cur ?: return
        if (c.tl) { btnPlay.setImageResource(R.drawable.ic_play); return }   // 타임랩스는 하루치 한 편
        val i = clips.indexOfFirst { it.key == c.key }
        val next = clips.drop(i + 1).firstOrNull { it.start >= 0 }
        if (next != null) playClip(next, 0)
        else {
            toast("가장 최근 영상까지 봤어요")
            btnPlay.setImageResource(R.drawable.ic_play)
        }
    }

    private val hideFsBar = Runnable { if (full) fsBar.visibility = View.GONE }

    private val progressTick = object : Runnable {
        override fun run() {
            val mp = player ?: return
            val c = cur ?: return
            val len = mp.length
            // 실제 길이를 알게 되면 타임라인을 고치고 기억해 둠
            if (len > 0 && !c.busy) {
                val sec = ((len + 500) / 1000).toInt()
                if (!c.durKnown || c.dur != sec) {
                    c.dur = sec
                    c.durKnown = true
                    durs.edit().putInt(c.key, sec).apply()
                    if (c.day == day) timeline.segs = clips.filter { it.day == day && it.start >= 0 }.map { TimelineView.Seg(it.start, it.end, it.ha) }
                }
            }
            // 구간 반복
            if (abState == 2 && mp.time >= abB) mp.time = abA
            if (c.tl) {
                val ts = tlTimes[c.day]
                if (ts != null && mp.time >= 0 && !timeline.busy) {
                    val t = tlAt(ts, mp.time)
                    if (c.day == day) timeline.setTime(t.toDouble())
                    bigTime.text = clock(t)
                }
            } else if (c.start >= 0 && mp.time >= 0 && !timeline.busy) {
                val t = c.start + mp.time / 1000.0
                if (c.day == day) timeline.setTime(t)
                bigTime.text = clock(t.toInt())
            }
            ui.postDelayed(this, 400)
        }
    }

    private fun togglePause() {
        val mp = player
        if (mp == null) {
            val c = cur ?: clips.lastOrNull { it.day == day && it.start >= 0 } ?: return
            playClip(c, 0)
            return
        }
        if (mp.isPlaying) mp.pause() else mp.play()
    }

    private fun skip(ms: Long) {
        val mp = player ?: return
        if (mp.length > 0) mp.time = (mp.time + ms).coerceIn(0, mp.length - 500)
    }

    /** 재생 속도 고르기. 타임랩스는 실제 시간이 얼마나 빨리 흐르는지도 같이 보여 줌 (기본 1x = 10초가 1/30초 → 300배) */
    private fun speedMenu(v: View) {
        val speeds = floatArrayOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f, 8f, 16f)
        val tl = cur?.tl == true
        val m = PopupMenu(this, v)
        for ((i, s) in speeds.withIndex()) {
            val x = if (s % 1f == 0f) "${s.toInt()}x" else "${s}x"
            val label = if (tl) {
                val realPerSec = 300 * s      // 영상 1초에 지나가는 실제 초
                x + " · 1초에 " + if (realPerSec >= 3600) String.format(Locale.KOREA, "%.1f시간", realPerSec / 3600) else "${(realPerSec / 60).toInt()}분"
            } else x
            m.menu.add(0, i, i, (if (s == rate) "✓ " else "    ") + label)
        }
        m.setOnMenuItemClickListener { setSpeed(speeds[it.itemId]); true }
        m.show()
    }

    private fun setSpeed(r: Float) {
        rate = r
        btnSpeed.text = if (r % 1f == 0f) String.format(Locale.US, "%.1fx", r) else "${r}x"
        setPillOn(btnSpeed, rate != 1f)
        player?.rate = rate
    }

    private fun cycleAb() {
        val mp = player ?: run { toast("영상을 재생할 때 쓸 수 있어요"); return }
        when (abState) {
            0 -> { abA = mp.time.coerceAtLeast(0); abState = 1; toast("반복 시작점을 정했어요 · 끝날 곳에서 한 번 더 누르세요") }
            1 -> {
                if (mp.time < abA + 1000) { toast("시작점보다 뒤에서 눌러 주세요"); return }
                abB = mp.time; abState = 2; mp.time = abA
            }
            else -> abState = 0
        }
        showAb()
    }

    private fun showAb() {
        btnAb.text = when (abState) { 1 -> "A ✓ · B?"; 2 -> "A–B 반복"; else -> "구간 반복" }
        setPillOn(btnAb, abState != 0)
    }

    private fun toggleSound() {
        soundOn = !soundOn
        player?.volume = if (soundOn) 100 else 0
        btnSound.text = if (soundOn) "  소리" else "  음소거"
        val dr = getDrawable(if (soundOn) R.drawable.ic_volume_up else R.drawable.ic_volume_off)?.apply { setBounds(0, 0, dp(16), dp(16)) }
        btnSound.setCompoundDrawablesRelative(dr, null, null, null)
    }

    private fun snapshot() {
        fun find(v: View): TextureView? {
            if (v is TextureView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        val bmp = find(videoLayout)?.bitmap
        if (player == null || bmp == null) { toast("영상이 나올 때 찍을 수 있어요"); return }
        Thread {
            val ok = runCatching {
                val name = "HomeCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HomeCam")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            }.isSuccess
            ui.post { toast(if (ok) "사진첩(Pictures/HomeCam)에 저장했어요" else "저장 실패") }
        }.start()
    }

    // ───────────────────────── 끌 때 미리보기 ─────────────────────────

    private var previewAt = -1.0
    private val previewRun = Runnable {
        val t = previewAt
        val c = clips.filter { it.day == day && it.start >= 0 && it.start <= t && t < it.end }.maxByOrNull { it.start }
        val u = c?.let { urlOf(it) }
        if (c == null || u == null) {
            previewImg.setImageDrawable(null)
            previewText.text = "${clock(t.toInt())} · 녹화 없음"
            return@Runnable
        }
        val kind = if (c.motion) "움직임" else if (c.manual) "수동 녹화" else "SD카드"
        thumbs.preview(c.key, u, ((t - c.start) * 1000).toLong()) { b ->
            if (previewAt == t) {
                if (b != null) previewImg.setImageBitmap(b)
                previewText.text = "${clock(t.toInt())} · $kind"
            }
        }
    }

    private fun showPreview(t: Double) {
        previewAt = t
        previewText.text = clock(t.toInt())
        if (!preview.isShowing) ui.post {
            // 그리는 도중(밀어서 넘길 때)에 부를 수 있어서 한 박자 뒤에 띄움
            if (preview.isShowing || !timeline.isAttachedToWindow || !timeline.busy) return@post
            val loc = IntArray(2)
            timeline.getLocationInWindow(loc)
            val pw = dp(180)
            preview.showAtLocation(timeline, Gravity.NO_GRAVITY, loc[0] + timeline.width / 2 - pw / 2, loc[1] - dp(140))
        }
        ui.removeCallbacks(previewRun)
        ui.postDelayed(previewRun, 220)
    }

    private fun hidePreview() {
        ui.removeCallbacks(previewRun)
        if (::preview.isInitialized && preview.isShowing) preview.dismiss()
    }

    private fun stopPlayer() {
        ui.removeCallbacks(progressTick)
        ui.removeCallbacks(hideFsBar)
        player?.let {
            it.setEventListener(null)
            it.stop()
            it.detachViews()
            it.release()
        }
        libVlc?.release()
        player = null
        libVlc = null
    }

    // ───────────────────────── 글자 ─────────────────────────

    private fun clock(sec: Int): String {
        val s = sec.coerceIn(0, 86399)
        val h = s / 3600
        val ampm = if (h < 12) "오전" else "오후"
        val h12 = if (h % 12 == 0) 12 else h % 12
        return String.format(Locale.KOREA, "%s %d:%02d:%02d", ampm, h12, s / 60 % 60, s % 60)
    }

    private fun durLabel(c: Clip): String {
        val m = c.dur / 60
        val s = c.dur % 60
        val t = if (m == 0) "${s}초" else if (s == 0) "${m}분" else "${m}분 ${s}초"
        return if (c.durKnown) t else "약 $t"
    }

    private fun dayShort(day: String): String = if (day == "기타") "기타" else runCatching {
        SimpleDateFormat("M월 d일 (E)", Locale.KOREA).format(SimpleDateFormat("yyyyMMdd", Locale.US).parse(day)!!)
    }.getOrDefault(day)

    /** 날짜 칸: 올해면 "12월 13일 (일)", 아니면 "2025. 12. 13 (토)" (한 줄에 들어가게) */
    private fun dayLong(day: String): String = if (day == "기타") "기타" else runCatching {
        val d = SimpleDateFormat("yyyyMMdd", Locale.US).parse(day)!!
        val thisYear = day.take(4) == SimpleDateFormat("yyyy", Locale.US).format(Date())
        SimpleDateFormat(if (thisYear) "M월 d일 (E)" else "yyyy. M. d (E)", Locale.KOREA).format(d)
    }.getOrDefault(day)

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
        }
    }

    @Suppress("DEPRECATION")
    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val BG = Ui.BG
        private const val PANEL = Ui.PANEL
        private const val LINE = Ui.LINE
        private const val LINE2 = 0xFFD1D1D6.toInt()
        private const val ACCENT = Ui.ACCENT
        private const val SD_COLOR = Ui.ACCENT
        private const val HA_COLOR = Ui.GREEN
        private const val ORANGE = Ui.ORANGE
        private const val CYAN = Ui.ACCENT
        private const val SUB = Ui.SUB
    }
}
