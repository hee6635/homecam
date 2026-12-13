package com.homecam.viewer

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
 * 녹화 영상: CCTV 앱처럼 위에는 영상, 아래에는 날짜 → 하루 타임라인 → 남은 용량 → 영상 목록(삭제).
 * 카메라 SD카드 영상과 홈어시스턴트(HA 미디어 → homecam) 영상을 한 타임라인에 같이 보여줌.
 */
class PlaybackActivity : Activity() {

    /** 영상 하나. start = 그날 0시부터 초 (시각을 모르면 -1), dur = 길이(초) */
    private class Clip(
        val day: String, val file: String, val size: Long, val haId: String?,
        val start: Int, var dur: Int, var durKnown: Boolean, val busy: Boolean,
    ) {
        val key = "$day/$file/" + (if (haId != null) "ha" else "sd")
        val ha get() = haId != null
        val end get() = start + dur
    }

    private lateinit var prefs: Prefs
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

    // 화면
    private lateinit var root: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var videoBox: FrameLayout
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var videoTime: TextView
    private lateinit var videoMsg: TextView
    private lateinit var fsBar: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var btnPlay: ImageButton
    private lateinit var btnSpeed: TextView
    private lateinit var btnFull: ImageButton
    private lateinit var dayStrip: LinearLayout
    private lateinit var dayScroll: HorizontalScrollView
    private lateinit var timeBox: LinearLayout
    private lateinit var bigTime: TextView
    private lateinit var timeline: TimelineView
    private lateinit var storage: LinearLayout
    private lateinit var listHead: TextView
    private lateinit var listBox: LinearLayout

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var rate = 1f
    private var full = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        prefs = Prefs(this)
        buildViews()
        applyOrientation(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        loadList()
    }

    override fun onStop() {
        stopPlayer()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (full) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            applyOrientation(false)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ───────────────────────── 화면 만들기 ─────────────────────────

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Int) = v * resources.displayMetrics.density

    private fun round(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpf(r)
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun iconBtn(res: Int, sizeDp: Int, bg: Int = 0, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(sizeDp / 5), dp(sizeDp / 5), dp(sizeDp / 5), dp(sizeDp / 5))
        if (bg != 0) background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(bg) }
        else {
            val tv = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            setBackgroundResource(tv.resourceId)
        }
        setOnClickListener { onClick() }
    }

    private fun textBtn(s: String, onClick: () -> Unit) = TextView(this).apply {
        text = s
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = round(PANEL2, 20)
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { onClick() }
    }

    private fun buildViews() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }

        // 위쪽 줄: ← 녹화 영상            ⟳
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(6))
        }
        topBar.addView(iconBtn(R.drawable.ic_back, 44) { finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        topBar.addView(text("녹화 영상", 19f, bold = true).apply { setPadding(dp(4), 0, 0, 0) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(textBtn("새로고침") { loadList() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        root.addView(topBar)

        // 영상
        videoBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoLayout = VLCVideoLayout(this)
        videoBox.addView(videoLayout)
        videoBox.addView(View(this).apply {
            setOnClickListener {
                if (full) fsBar.visibility = if (fsBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                else togglePause()
            }
        })
        videoTime = text("", 13f).apply {
            background = round(0x99000000.toInt(), 6)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
        }
        videoBox.addView(videoTime, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START).apply { setMargins(dp(10), dp(10), 0, 0) })
        videoMsg = text("녹화 목록을 받는 중…", 14f, 0xFFB8C2D0.toInt()).apply { gravity = Gravity.CENTER }
        videoBox.addView(videoMsg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // 전체 화면일 때 아래쪽에 겹쳐 보이는 칸 (타임라인 + 버튼을 이리로 옮김)
        fsBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bottom_fade)
            setPadding(dp(16), dp(24), dp(16), dp(8))
            visibility = View.GONE
        }
        videoBox.addView(fsBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(videoBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))

        // 재생 버튼 줄: 배속   -10초  ▶  +10초   전체화면
        controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        btnSpeed = textBtn("1x") { cycleSpeed() }
        controls.addView(btnSpeed, LinearLayout.LayoutParams(dp(56), dp(34)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        controls.addView(textBtn("−10초") { skip(-10_000) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        btnPlay = iconBtn(R.drawable.ic_play, 52, ACCENT) { togglePause() }
        controls.addView(btnPlay, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginStart = dp(14); marginEnd = dp(14) })
        controls.addView(textBtn("+10초") { skip(10_000) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        btnFull = iconBtn(R.drawable.ic_fullscreen, 40) { toggleFull() }
        controls.addView(btnFull, LinearLayout.LayoutParams(dp(56), dp(40)))

        // 시각 + 타임라인
        timeBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val timeRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(12), 0) }
        bigTime = text("--:--:--", 20f, bold = true).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
        timeRow.addView(bigTime, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(textBtn("−") { timeline.zoom(0.5f) }, LinearLayout.LayoutParams(dp(40), dp(30)))
        timeRow.addView(textBtn("+") { timeline.zoom(2f) }, LinearLayout.LayoutParams(dp(40), dp(30)).apply { marginStart = dp(6) })
        timeBox.addView(timeRow)
        timeline = TimelineView(this).apply {
            onMove = { t -> bigTime.text = clock(t.toInt()) }
            onSeek = { t -> seekTo(t) }
        }
        timeBox.addView(timeline, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76)))
        val legend = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(2), dp(16), 0) }
        legend.addView(dot(SD_COLOR)); legend.addView(text(" SD카드", 12f, SUB).apply { setPadding(0, 0, dp(14), 0) })
        legend.addView(dot(HA_COLOR)); legend.addView(text(" 홈어시스턴트", 12f, SUB))
        legend.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        legend.addView(text("끌어서 이동 · 두 손가락으로 확대", 12f, SUB))
        timeBox.addView(legend)

        // 아래 스크롤 부분
        scroll = ScrollView(this).apply { isFillViewport = true }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        body.addView(controls)

        dayScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        dayStrip = LinearLayout(this).apply { setPadding(dp(12), dp(10), dp(12), dp(2)) }
        dayScroll.addView(dayStrip)
        body.addView(dayScroll)
        body.addView(timeBox)

        storage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(PANEL, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(storage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), dp(14), dp(12), 0)
        })

        val headRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(18), dp(12), dp(6)) }
        listHead = text("", 16f, bold = true)
        headRow.addView(listHead, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headRow.addView(textBtn("이 날 모두 지우기") { confirmDeleteDay() }.apply { setTextColor(0xFFFF8A80.toInt()) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))
        body.addView(headRow)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), 0) }
        body.addView(listBox)

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun dot(color: Int) = View(this).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        layoutParams = LinearLayout.LayoutParams(dp(9), dp(9))
    }

    private fun moveTo(v: View, parent: ViewGroup, index: Int = -1) {
        (v.parent as? ViewGroup)?.removeView(v)
        parent.addView(v, index)
    }

    // ───────────────────────── 세로 / 전체 화면 ─────────────────────────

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
        btnFull.setImageResource(if (land) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        if (land) {
            topBar.visibility = View.GONE
            scroll.visibility = View.GONE
            videoBox.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            moveTo(timeBox, fsBar)
            moveTo(controls, fsBar)
            fsBar.visibility = View.VISIBLE
            hideSystemBars()
        } else {
            topBar.visibility = View.VISIBLE
            scroll.visibility = View.VISIBLE
            val w = resources.displayMetrics.widthPixels
            videoBox.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, w * 9 / 16)
            fsBar.visibility = View.GONE
            moveTo(controls, body, 0)
            moveTo(timeBox, body, body.indexOfChild(dayScroll) + 1)
            showSystemBars()
        }
    }

    // ───────────────────────── 목록 받기 ─────────────────────────

    private var haNote = ""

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
                        makeClip(f.getString("d"), f.getString("f"), f.optLong("s"), null, f.optBoolean("busy"))
                    }
                }
            }.getOrNull()
            // 홈어시스턴트 (토큰이 있을 때만)
            var note = ""
            var haDisk: Pair<Double, Double>? = null
            val ha: List<Clip> = if (prefs.haToken.isEmpty()) emptyList() else runCatching {
                val items = HaMedia.list(prefs)
                haDisk = HaMedia.disk(prefs)
                items.map { haClip(it) }
            }.getOrElse { e ->
                note = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요" else "홈어시스턴트 녹화 목록을 못 받았어요"
                emptyList()
            }
            ui.post {
                if (isFinishing) return@post
                haNote = note
                if (note.isNotEmpty()) toast(note)
                showStorage(cam != null, sdTotal, sdFree, haDisk)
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

    private fun makeClip(day: String, file: String, size: Long, haId: String?, busy: Boolean): Clip {
        val key = "$day/$file/" + (if (haId != null) "ha" else "sd")
        val known = durs.getInt(key, 0)
        return Clip(day, file, size, haId, secOf(file), if (known > 0) known else 300, known > 0, busy)
    }

    /** HA 파일 이름 "20261213_130520.mp4" → 날짜 20261213, "13-05-20.mp4" */
    private fun haClip(it: HaMedia.Item): Clip {
        val m = Regex("""(\d{8})_(\d{2})(\d{2})(\d{2})""").find(it.title)
        return if (m != null) {
            val (d, hh, mm, ss) = m.destructured
            makeClip(d, "$hh-$mm-$ss.mp4", 0, it.id, false)
        } else Clip("기타", it.title, 0, it.id, -1, 0, false, false)
    }

    private fun setClips(all: List<Clip>) {
        val sorted = all.sortedWith(compareBy({ it.day }, { it.start }, { it.ha }))
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val nowSec = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 3600 + it.get(Calendar.MINUTE) * 60 + it.get(Calendar.SECOND) }
        // 길이를 모르는 것: 같은 곳(SD/HA)의 다음 영상까지, 최대 5분. 지금 녹화 중인 건 지금까지
        val lastHa = sorted.lastOrNull { it.ha && it.start >= 0 }
        for ((i, c) in sorted.withIndex()) {
            if (c.start < 0 || c.durKnown) continue
            val next = sorted.subList(i + 1, sorted.size).firstOrNull { it.day == c.day && it.ha == c.ha && it.start >= 0 }
            var d = 300
            if (next != null && next.start > c.start) d = minOf(d, next.start - c.start)
            val live = c.busy || (c === lastHa && prefs.haRecEndsAt > System.currentTimeMillis())
            if (live && c.day == today && nowSec > c.start) d = nowSec - c.start
            c.dur = d.coerceAtLeast(5)
        }
        clips = sorted
        days = sorted.map { it.day }.distinct()
        val keep = cur?.key
        cur = keep?.let { k -> sorted.firstOrNull { it.key == k } }
        if (clips.isEmpty()) {
            videoMsg.text = "녹화된 영상이 없어요\n실시간 화면의 ⏺ 녹화로 녹화하세요"
            videoMsg.visibility = View.VISIBLE
            day = ""
            showDays(); showDay()
            loadedOnce = true
            return
        }
        if (day !in days) day = days.filter { it != "기타" }.lastOrNull() ?: days.last()
        showDays()
        showDay()
        if (!loadedOnce) {
            loadedOnce = true
            // 처음 열면 가장 최근 영상부터
            clips.lastOrNull { it.day == day && it.start >= 0 }?.let { playClip(it, 0) }
                ?: run { videoMsg.text = "영상을 고르세요"; videoMsg.visibility = View.VISIBLE }
        }
    }

    // ───────────────────────── 날짜 / 타임라인 / 목록 ─────────────────────────

    private fun showDays() {
        dayStrip.removeAllViews()
        for (d in days) {
            val sel = d == day
            dayStrip.addView(TextView(this).apply {
                text = dayChip(d)
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(if (sel) Color.WHITE else 0xFFB8C2D0.toInt())
                if (sel) typeface = Typeface.DEFAULT_BOLD
                background = if (sel) round(ACCENT, 18) else round(PANEL, 18)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { selectDay(d) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })
        }
        dayScroll.post { dayScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun selectDay(d: String) {
        if (d == day) return
        day = d
        showDays()
        showDay()
        val first = clips.lastOrNull { it.day == d && it.start >= 0 }
        if (first != null) timeline.jumpTo(first.start.toDouble()).also { bigTime.text = clock(first.start) }
    }

    private fun showDay() {
        val list = clips.filter { it.day == day }
        timeline.segs = list.filter { it.start >= 0 }.map { TimelineView.Seg(it.start, it.end, it.ha) }
        val c = cur
        if (c != null && c.day == day) timeline.setTime(c.start + (player?.time ?: 0) / 1000.0)
        listHead.text = if (day.isEmpty()) "영상 없음" else "${dayLabel(day)} · ${list.size}개"
        listBox.removeAllViews()
        for (clip in list.reversed()) listBox.addView(clipRow(clip))
    }

    private fun clipRow(c: Clip): View {
        val playing = cur?.key == c.key
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(if (playing) 0xFF1E2C44.toInt() else PANEL, 12, if (playing) ACCENT else 0)
            setPadding(dp(14), dp(10), dp(4), dp(10))
            setOnClickListener { playClip(c, 0) }
        }
        row.addView(View(this).apply {
            background = round(if (c.ha) HA_COLOR else SD_COLOR, 2)
        }, LinearLayout.LayoutParams(dp(4), dp(34)).apply { marginEnd = dp(12) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(if (c.start >= 0) clock(c.start) else c.file, 16f, bold = true))
        val sub = ArrayList<String>()
        sub += if (c.ha) "홈어시스턴트" else "SD카드"
        if (c.start >= 0) sub += durLabel(c)
        if (c.size > 0) sub += String.format(Locale.KOREA, "%.0f MB", c.size / 1048576.0)
        if (c.busy) sub += "녹화 중"
        if (playing) sub += "재생 중"
        col.addView(text(sub.joinToString(" · "), 12f, SUB))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!c.busy) row.addView(iconBtn(R.drawable.ic_delete, 44) { confirmDelete(c) }.apply {
            imageTintList = ColorStateList.valueOf(0xFF8A97A8.toInt())
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val wrap = FrameLayout(this)
        wrap.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        return wrap
    }

    private fun showStorage(camOk: Boolean, sdTotal: Long, sdFree: Long, ha: Pair<Double, Double>?) {
        storage.removeAllViews()
        storage.addView(text("저장 공간", 14f, bold = true))
        fun bar(label: String, freeGb: Double?, totalGb: Double?, color: Int, none: String) {
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(4)) }
            line.addView(dot(color))
            line.addView(text("  $label", 13f, 0xFFD0D7E1.toInt()), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (freeGb == null || totalGb == null || totalGb <= 0) {
                line.addView(text(none, 13f, SUB))
                storage.addView(line)
                return
            }
            line.addView(text(String.format(Locale.KOREA, "%.1f GB 남음 / %.1f GB", freeGb, totalGb), 13f, Color.WHITE))
            storage.addView(line)
            val used = ((totalGb - freeGb) / totalGb * 1000).toInt().coerceIn(0, 1000)
            storage.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = used
                progressTintList = ColorStateList.valueOf(if (used > 900) 0xFFFF6B5E.toInt() else color)
                progressBackgroundTintList = ColorStateList.valueOf(0xFF2A3646.toInt())
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)))
        }
        when {
            !camOk -> bar("카메라 SD카드", null, null, SD_COLOR, "카메라 연결 안 됨")
            sdTotal == 0L -> bar("카메라 SD카드", null, null, SD_COLOR, "SD카드 없음")
            sdTotal < 0 -> bar("카메라 SD카드", null, null, SD_COLOR, "알 수 없음")
            else -> bar("카메라 SD카드", sdFree / 1024.0, sdTotal / 1024.0, SD_COLOR, "")
        }
        when {
            prefs.haToken.isEmpty() -> bar("홈어시스턴트", null, null, HA_COLOR, "설정에서 연결")
            ha == null -> bar("홈어시스턴트", null, null, HA_COLOR, "알 수 없음")
            else -> bar("홈어시스턴트", ha.first, ha.second, HA_COLOR, "")
        }
        if (camOk && sdTotal > 0) storage.addView(text("SD카드가 차면 가장 오래된 영상부터 자동으로 지워져요", 11f, SUB).apply {
            setPadding(0, dp(8), 0, 0)
        })
    }

    // ───────────────────────── 지우기 ─────────────────────────

    private fun confirmDelete(c: Clip) {
        val where = if (c.ha) "홈어시스턴트" else "카메라 SD카드"
        AlertDialog.Builder(this)
            .setTitle("영상 지우기")
            .setMessage("${dayLabel(c.day)} ${if (c.start >= 0) clock(c.start) else c.file} 영상을 $where 에서 지울까요?\n지우면 되돌릴 수 없어요.")
            .setNegativeButton("취소", null)
            .setPositiveButton("지우기") { _, _ -> delete(listOf(c)) }
            .show()
    }

    private fun confirmDeleteDay() {
        val list = clips.filter { it.day == day && !it.busy }
        if (list.isEmpty()) { toast("지울 영상이 없어요"); return }
        AlertDialog.Builder(this)
            .setTitle("${dayLabel(day)} 영상 모두 지우기")
            .setMessage("이 날 영상 ${list.size}개를 모두 지울까요? (지금 녹화 중인 영상은 빼고)\n지우면 되돌릴 수 없어요.")
            .setNegativeButton("취소", null)
            .setPositiveButton("모두 지우기") { _, _ -> delete(list) }
            .show()
    }

    private fun delete(list: List<Clip>) {
        if (list.any { it.key == cur?.key }) {
            stopPlayer()
            cur = null
            btnPlay.setImageResource(R.drawable.ic_play)
            videoTime.visibility = View.GONE
            videoMsg.text = "영상을 고르세요"
            videoMsg.visibility = View.VISIBLE
        }
        toast("지우는 중…")
        Thread {
            var ok = 0
            var fail = ""
            // SD카드: 하루 전체면 한 번에
            val sd = list.filter { !it.ha }
            val sdDays = sd.groupBy { it.day }
            for ((d, items) in sdDays) {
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
            for (c in list.filter { it.ha }) runCatching {
                HaMedia.remove(prefs, c.haId!!)
                ok++
            }.onFailure { e ->
                fail = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요"
                    else "홈어시스턴트에서 못 지웠어요 (관리자 토큰이 필요해요)"
            }
            for (c in list) durs.edit().remove(c.key).apply()
            ui.post {
                if (isFinishing) return@post
                toast(if (fail.isEmpty()) "${ok}개 지웠어요" else if (ok > 0) "${ok}개 지웠어요 · $fail" else fail)
                loadList()
            }
        }.start()
    }

    // ───────────────────────── 재생 ─────────────────────────

    /** 타임라인에서 고른 시각으로: 그 시각 영상이 없으면 다음 영상부터 */
    private fun seekTo(t: Double) {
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
            timeline.jumpTo(next.start.toDouble())
            playClip(next, 0)
        } else {
            toast("이 뒤로는 녹화가 없어요")
            cur?.let { c -> if (c.day == day) timeline.jumpTo(c.start + (player?.time ?: 0) / 1000.0) }
        }
    }

    private fun playClip(c: Clip, offsetMs: Long) {
        stopPlayer()
        cur = c
        if (c.day != day) { day = c.day; showDays() }
        showDay()
        if (c.start >= 0) {
            timeline.jumpTo(c.start + offsetMs / 1000.0)
            bigTime.text = clock(c.start + (offsetMs / 1000).toInt())
        }
        videoMsg.text = "불러오는 중…"
        videoMsg.visibility = View.VISIBLE
        videoTime.text = "${dayChip(c.day)}  ${if (c.start >= 0) clock(c.start + (offsetMs / 1000).toInt()) else c.file}"
        videoTime.visibility = View.VISIBLE
        if (c.ha) {
            Thread {
                val u = runCatching { HaMedia.playUrl(prefs, c.haId!!) }.getOrNull()
                ui.post {
                    if (isFinishing || cur !== c) return@post
                    if (u == null) { videoMsg.text = "홈어시스턴트에서 이 영상을 못 가져왔어요"; return@post }
                    startMedia(u, offsetMs)
                }
            }.start()
        } else startMedia(prefs.recFileUrl(c.day, c.file), offsetMs)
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
                    if (rate != 1f) player?.rate = rate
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
                    if (c.day == day) {
                        timeline.segs = clips.filter { it.day == day && it.start >= 0 }.map { TimelineView.Seg(it.start, it.end, it.ha) }
                    }
                }
            }
            if (c.start >= 0 && mp.time >= 0) {
                val t = c.start + mp.time / 1000.0
                if (!timeline.busy) {
                    if (c.day == day) timeline.setTime(t)
                    bigTime.text = clock(t.toInt())
                }
                videoTime.text = "${dayChip(c.day)}  ${clock(t.toInt())}"
            }
            ui.postDelayed(this, 500)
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

    private fun cycleSpeed() {
        rate = when (rate) { 1f -> 2f; 2f -> 4f; 4f -> 8f; else -> 1f }
        btnSpeed.text = if (rate == 1f) "1x" else "${rate.toInt()}x"
        btnSpeed.background = round(if (rate == 1f) PANEL2 else ACCENT, 20)
        player?.rate = rate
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

    private fun dayLabel(day: String): String = if (day == "기타") "기타" else runCatching {
        val d = SimpleDateFormat("yyyyMMdd", Locale.US).parse(day)!!
        SimpleDateFormat("M월 d일 (E)", Locale.KOREA).format(d)
    }.getOrDefault(day)

    /** 날짜 칸: 오늘 / 어제 / 12.11 (목) */
    private fun dayChip(day: String): String {
        if (day == "기타") return "기타"
        val f = SimpleDateFormat("yyyyMMdd", Locale.US)
        val cal = Calendar.getInstance()
        val today = f.format(cal.time)
        cal.add(Calendar.DAY_OF_MONTH, -1)
        val yday = f.format(cal.time)
        return when (day) {
            today -> "오늘"
            yday -> "어제"
            else -> runCatching { SimpleDateFormat("M.d (E)", Locale.KOREA).format(f.parse(day)!!) }.getOrDefault(day)
        }
    }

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
        private const val BG = 0xFF0E1621.toInt()
        private const val PANEL = 0xFF161F2C.toInt()
        private const val PANEL2 = 0xFF223044.toInt()
        private const val ACCENT = 0xFF4D7CFF.toInt()
        private const val SD_COLOR = 0xFF4D7CFF.toInt()
        private const val HA_COLOR = 0xFF2EB872.toInt()
        private const val SUB = 0xFF8A97A8.toInt()
    }
}
