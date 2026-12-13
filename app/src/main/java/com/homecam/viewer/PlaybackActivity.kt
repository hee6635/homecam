package com.homecam.viewer

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 녹화된 영상 목록 + 재생: 카메라 SD카드 + 홈어시스턴트(HA 미디어 → homecam) */
class PlaybackActivity : Activity() {

    /** haId 가 있으면 홈어시스턴트 영상 (file 은 "HH-MM-SS.mp4" 꼴로 맞춰 둠) */
    private data class Rec(val day: String, val file: String, val size: Long, val haId: String? = null) {
        val key get() = "$day/$file"
    }

    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var recs: List<Rec> = emptyList()       // 오래된 것 → 최신
    private var current = -1

    // 화면
    private lateinit var listScreen: LinearLayout
    private lateinit var listInfo: TextView
    private lateinit var listView: ListView
    private lateinit var playScreen: FrameLayout
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var title: TextView
    private lateinit var timeLabel: TextView
    private lateinit var seek: SeekBar
    private lateinit var btnPause: Button
    private lateinit var controls: View

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var userSeeking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        buildViews()
        loadList()
    }

    override fun onStop() {
        stopPlayer()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (playScreen.visibility == View.VISIBLE) {
            stopPlayer()
            playScreen.visibility = View.GONE
            listScreen.visibility = View.VISIBLE
            showSystemBars()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ───────────────────────── 화면 만들기 ─────────────────────────

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pill(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 16f
        isAllCaps = false
        setBackgroundResource(R.drawable.btn_pill)
        stateListAnimator = null
        minWidth = dp(56)
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { onClick() }
    }

    private fun buildViews() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // 목록 화면
        listScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), 0)
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply {
            text = "녹화 영상"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(pill("새로고침") { loadList() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        head.addView(pill("닫기") { finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(8) })
        listScreen.addView(head)
        listInfo = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 14f
            setPadding(0, dp(8), 0, dp(8))
        }
        listScreen.addView(listInfo)
        listView = ListView(this).apply {
            divider = null
            setOnItemClickListener { _, _, pos, _ ->
                val row = rows.getOrNull(pos)
                if (row is Row.Item) play(row.index)
            }
        }
        listScreen.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(listScreen)

        // 재생 화면
        playScreen = FrameLayout(this).apply { visibility = View.GONE }
        videoLayout = VLCVideoLayout(this)
        playScreen.addView(videoLayout)
        val tap = View(this).apply {
            setOnClickListener { controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }
        playScreen.addView(tap)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(14))
        }
        title = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f }
        bar.addView(title)
        val seekRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        seek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) player?.let { mp -> if (mp.length > 0) timeLabel.text = fmtTime(mp.length * p / 1000, mp.length) }
                }
                override fun onStartTrackingTouch(s: SeekBar) { userSeeking = true }
                override fun onStopTrackingTouch(s: SeekBar) {
                    userSeeking = false
                    player?.let { mp -> if (mp.length > 0) mp.time = mp.length * s.progress / 1000 }
                }
            })
        }
        seekRow.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; typeface = Typeface.MONOSPACE }
        seekRow.addView(timeLabel)
        bar.addView(seekRow)
        val btnRow = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val lp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(6); marginEnd = dp(6) } }
        btnRow.addView(pill("⏮ 이전") { if (current > 0) play(current - 1) else toast("가장 오래된 영상이에요") }, lp())
        btnRow.addView(pill("-10초") { skip(-10_000) }, lp())
        btnPause = pill("⏸") { togglePause() }
        btnRow.addView(btnPause, lp())
        btnRow.addView(pill("+10초") { skip(10_000) }, lp())
        btnRow.addView(pill("다음 ⏭") { if (current < recs.size - 1) play(current + 1) else toast("가장 최근 영상이에요") }, lp())
        btnRow.addView(pill("목록") { onBackPressed() }, lp())
        bar.addView(btnRow)
        controls = bar
        playScreen.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(playScreen)

        setContentView(root)
    }

    // ───────────────────────── 목록 ─────────────────────────

    private sealed class Row {
        class Header(val text: String) : Row()
        class Item(val index: Int, val text: String) : Row()
    }

    private var rows: List<Row> = emptyList()

    private var haNote = ""

    private fun loadList() {
        listInfo.text = "녹화 목록을 받는 중…"
        Thread {
            // 카메라 SD카드
            val cam: List<Rec>? = runCatching {
                http.newCall(Request.Builder().url(prefs.recUrl("list")).build()).execute().use { r ->
                    val arr = JSONObject(r.body!!.string()).getJSONArray("files")
                    (0 until arr.length()).map {
                        val o = arr.getJSONObject(it)
                        Rec(o.getString("d"), o.getString("f"), o.optLong("s"))
                    }
                }
            }.getOrNull()
            // 홈어시스턴트 (토큰이 있을 때만)
            var note = ""
            val ha: List<Rec> = if (prefs.haToken.isEmpty()) emptyList() else runCatching {
                HaMedia.list(prefs).map { haRec(it) }
            }.getOrElse { e ->
                note = if (e is SecurityException) "홈어시스턴트 토큰이 맞지 않아요" else "홈어시스턴트 녹화 목록을 못 받았어요"
                emptyList()
            }
            ui.post {
                haNote = note
                if (cam == null && ha.isEmpty()) {
                    listInfo.text = "카메라에 연결하지 못했어요 (${prefs.host})" + if (note.isNotEmpty()) "\n$note" else ""
                } else showList(((cam ?: emptyList()) + ha).sortedBy { it.key })
            }
        }.start()
    }

    /** HA 파일 이름 "20261213_130520.mp4" → 날짜 20261213, "13-05-20.mp4" */
    private fun haRec(it: HaMedia.Item): Rec {
        val m = Regex("""(\d{8})_(\d{2})(\d{2})(\d{2})""").find(it.title)
        return if (m != null) {
            val (d, hh, mm, ss) = m.destructured
            Rec(d, "$hh-$mm-$ss.mp4", 0, it.id)
        } else Rec("기타", it.title, 0, it.id)
    }
    private fun showList(list: List<Rec>?) {
        if (list == null) { listInfo.text = "목록을 읽지 못했어요"; return }
        recs = list
        if (haNote.isNotEmpty()) toast(haNote)
        if (list.isEmpty()) {
            listInfo.text = "녹화된 영상이 없어요.\n실시간 화면의 ⏺ 수동 녹화로 녹화하세요 (SD카드 또는 홈어시스턴트)."
        } else {
            val total = list.sumOf { it.size } / 1024.0 / 1024.0 / 1024.0
            val nHa = list.count { it.haId != null }
            listInfo.text = (if (nHa == list.size) String.format(Locale.KOREA, "홈어시스턴트 영상 %d개", list.size)
                else String.format(Locale.KOREA, "영상 %d개 · %.1f GB", list.size, total) + if (nHa > 0) " (홈어시스턴트 $nHa 개)" else "") +
                " · 누르면 재생"
        }
        val out = ArrayList<Row>()
        var lastDay = ""
        for (i in list.indices.reversed()) {        // 최신이 위
            val r = list[i]
            if (r.day != lastDay) { out += Row.Header(dayLabel(r.day)); lastDay = r.day }
            val mb = r.size / 1024.0 / 1024.0
            out += Row.Item(i, if (r.haId != null) "${timeLabelOf(r.file)}    홈어시스턴트"
                else String.format(Locale.KOREA, "%s    %.0f MB", timeLabelOf(r.file), mb))
        }
        rows = out
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(p: Int) = rows[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun isEnabled(p: Int) = rows[p] is Row.Item
            override fun areAllItemsEnabled() = false
            override fun getViewTypeCount() = 2
            override fun getItemViewType(p: Int) = if (rows[p] is Row.Header) 0 else 1
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val tv = (convert as? TextView) ?: TextView(this@PlaybackActivity)
                when (val row = rows[p]) {
                    is Row.Header -> tv.apply {
                        text = row.text
                        setTextColor(0xFFFFCC66.toInt())
                        textSize = 17f
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(4), dp(18), dp(4), dp(6))
                    }
                    is Row.Item -> tv.apply {
                        text = "▶  " + row.text
                        setTextColor(Color.WHITE)
                        textSize = 17f
                        typeface = Typeface.DEFAULT
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                    }
                }
                return tv
            }
        }
    }

    private fun dayLabel(day: String): String = if (day == "기타") "기타" else runCatching {
        val d = SimpleDateFormat("yyyyMMdd", Locale.US).parse(day)!!
        SimpleDateFormat("M월 d일 (E)", Locale.KOREA).format(d)
    }.getOrDefault(day)

    /** "14-05-09.mp4" → "오후 2:05:09" */
    private fun timeLabelOf(file: String): String {
        val p = file.removeSuffix(".mp4").split("-").mapNotNull { it.toIntOrNull() }
        if (p.size != 3) return file
        val h = p[0]
        val ampm = if (h < 12) "오전" else "오후"
        val h12 = if (h % 12 == 0) 12 else h % 12
        return String.format(Locale.KOREA, "%s %d:%02d:%02d", ampm, h12, p[1], p[2])
    }

    // ───────────────────────── 재생 ─────────────────────────

    private fun play(index: Int) {
        val r = recs.getOrNull(index) ?: return
        current = index
        stopPlayer()
        listScreen.visibility = View.GONE
        playScreen.visibility = View.VISIBLE
        controls.visibility = View.VISIBLE
        hideSystemBars()
        title.text = "${dayLabel(r.day)}  ${timeLabelOf(r.file)}  (${index + 1}/${recs.size})"
        timeLabel.text = ""
        seek.progress = 0
        btnPause.text = "⏸"

        if (r.haId != null) {
            Thread {
                val u = runCatching { HaMedia.playUrl(prefs, r.haId) }.getOrNull()
                ui.post {
                    if (current != index || playScreen.visibility != View.VISIBLE) return@post
                    if (u == null) toast("홈어시스턴트에서 이 영상을 못 가져왔어요") else startMedia(u)
                }
            }.start()
        } else startMedia(prefs.recFileUrl(r.day, r.file))
    }

    private fun startMedia(url: String) {
        val vlc = LibVLC(this, arrayListOf("--aout=opensles"))
        val mp = MediaPlayer(vlc)
        mp.attachViews(videoLayout, null, false, false)
        mp.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.EndReached -> ui.post {
                    if (current < recs.size - 1) play(current + 1) else { toast("마지막 영상까지 봤어요"); btnPause.text = "▶" }
                }
                MediaPlayer.Event.EncounteredError -> ui.post { toast("이 영상을 열지 못했어요") }
                MediaPlayer.Event.Playing -> ui.post { btnPause.text = "⏸" }
                MediaPlayer.Event.Paused -> ui.post { btnPause.text = "▶" }
            }
        }
        val media = Media(vlc, Uri.parse(url))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=1500")
        mp.media = media
        media.release()
        libVlc = vlc
        player = mp
        mp.play()
        ui.removeCallbacks(progressTick)
        ui.post(progressTick)
        ui.removeCallbacks(hideControls)
        ui.postDelayed(hideControls, 4000)
    }

    private val hideControls = Runnable { controls.visibility = View.GONE }

    private val progressTick = object : Runnable {
        override fun run() {
            val mp = player ?: return
            val len = mp.length
            if (!userSeeking && len > 0) {
                seek.progress = (mp.time * 1000 / len).toInt()
                timeLabel.text = fmtTime(mp.time, len)
            }
            ui.postDelayed(this, 500)
        }
    }

    private fun fmtTime(t: Long, len: Long): String {
        fun f(ms: Long) = String.format(Locale.US, "%d:%02d", ms / 60000, ms / 1000 % 60)
        return "  ${f(t.coerceAtLeast(0))} / ${f(len)}"
    }

    private fun togglePause() {
        val mp = player ?: return
        if (mp.isPlaying) mp.pause() else mp.play()
    }

    private fun skip(ms: Long) {
        val mp = player ?: return
        if (mp.length > 0) mp.time = (mp.time + ms).coerceIn(0, mp.length - 500)
    }

    private fun stopPlayer() {
        ui.removeCallbacks(progressTick)
        ui.removeCallbacks(hideControls)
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

    // ───────────────────────── 기타 ─────────────────────────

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

}
