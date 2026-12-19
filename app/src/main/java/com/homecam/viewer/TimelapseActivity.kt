package com.homecam.viewer

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * 베란다 타임랩스: HA 애드온 "홈캠 타임랩스"가 만든 하루치 영상(/media/timelapse/YYYYMMDD.mp4)을 고르고 재생.
 * 카메라가 베란다(안보기 위치)를 볼 때 10초마다 한 장 → 한 시간이 12초. 영상 속 시각은 카메라 화면의 시계로 봄.
 */
class TimelapseActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var videoBox: FrameLayout
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var msg: TextView
    private lateinit var title: TextView
    private lateinit var btnPlay: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var seek: SeekBar
    private lateinit var pos: TextView
    private lateinit var list: LinearLayout
    private lateinit var top: View
    private lateinit var below: View

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var days: List<Pair<HaMedia.Item, String>> = emptyList()
    private var cur = -1
    private val speeds = floatArrayOf(0.5f, 1f, 2f, 4f)
    private var speed = 1
    private var dragging = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        prefs = Prefs(this)
        build()
        layoutFor(resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        load()
    }

    override fun onStop() {
        stop()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutFor(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(s: String, onClick: () -> Unit) = text(s, 14f, 0xFFD5DCE6.toInt(), true).apply {
        gravity = Gravity.CENTER
        background = round(PANEL, 18, LINE)
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { onClick() }
    }

    private fun build() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }

        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(6), dp(12), dp(6)) }
        bar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tc.addView(text("베란다 타임랩스", 17f, bold = true))
        title = text("", 12f, SUB)
        tc.addView(title)
        bar.addView(tc, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top = bar
        root.addView(bar)

        videoBox = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoLayout = VLCVideoLayout(this)
        videoBox.addView(videoLayout)
        msg = text("불러오는 중…", 14f, 0xFFB8C2D0.toInt()).apply { gravity = Gravity.CENTER; setPadding(dp(20), 0, dp(20), 0) }
        videoBox.addView(msg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        videoBox.setOnClickListener { togglePause() }
        root.addView(videoBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))

        val low = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ctl = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(4)) }
        btnSpeed = pill("1x") { cycleSpeed() }
        ctl.addView(btnSpeed, LinearLayout.LayoutParams(dp(64), dp(36)))
        ctl.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        ctl.addView(pill("◀ 이전 날") { step(1) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        btnPlay = text("▶", 20f, BG, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            setOnClickListener { togglePause() }
        }
        ctl.addView(btnPlay, LinearLayout.LayoutParams(dp(50), dp(50)).apply { marginStart = dp(8); marginEnd = dp(8) })
        ctl.addView(pill("다음 날 ▶") { step(-1) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        ctl.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        ctl.addView(View(this), LinearLayout.LayoutParams(dp(64), 1))
        low.addView(ctl)

        val sr = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(14), 0) }
        seek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) pos.text = mmss(p.toLong()) }
                override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(sb: SeekBar) { dragging = false; player?.time = sb.progress.toLong() }
            })
        }
        sr.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pos = text("0:00", 12f, SUB)
        sr.addView(pos)
        low.addView(sr)
        low.addView(text("10초에 한 장 · 한 시간이 12초예요. 시각은 화면 속 시계를 보세요.", 11f, 0xFF6F7D90.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(2), dp(14), dp(10))
        })
        low.addView(View(this).apply { setBackgroundColor(LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        val scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(24)) }
        scroll.addView(list)
        low.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        below = low
        root.addView(low, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun layoutFor(land: Boolean) {
        top.visibility = if (land) View.GONE else View.VISIBLE
        below.visibility = if (land) View.GONE else View.VISIBLE
        videoBox.layoutParams = (videoBox.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (land) 0 else (resources.displayMetrics.widthPixels * 9 / 16)
            weight = if (land) 1f else 0f
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (land)
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY else 0
    }

    private fun load() {
        if (prefs.haUrl.isBlank() || prefs.haToken.isBlank()) {
            msg.text = "설정에서 홈어시스턴트 주소와 토큰을 넣어 주세요"
            return
        }
        Thread {
            val r = runCatching { HaMedia.timelapse(prefs) }
            ui.post {
                if (isFinishing) return@post
                r.onFailure { msg.text = "홈어시스턴트에서 목록을 못 받았어요\n${it.message ?: ""}" }
                r.onSuccess { d ->
                    days = d
                    showList()
                    if (d.isEmpty()) {
                        msg.text = "아직 영상이 없어요.\n카메라가 베란다를 보는 동안 10초마다 한 장씩 모아서,\n한 시간이 지나면 첫 영상이 생겨요."
                        title.text = ""
                    } else play(0)
                }
            }
        }.start()
    }

    private fun dayText(file: String): String {
        val d = file.take(8)
        val c = runCatching {
            java.util.Calendar.getInstance().apply { clear(); set(d.substring(0, 4).toInt(), d.substring(4, 6).toInt() - 1, d.substring(6, 8).toInt()) }
        }.getOrNull() ?: return file
        val wd = "일월화수목금토"[c.get(java.util.Calendar.DAY_OF_WEEK) - 1]
        val fmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        val pre = when (d) {
            fmt.format(java.util.Date()) -> "오늘 · "
            fmt.format(java.util.Date(System.currentTimeMillis() - 86_400_000L)) -> "어제 · "
            else -> ""
        }
        return "$pre${c.get(java.util.Calendar.MONTH) + 1}월 ${c.get(java.util.Calendar.DAY_OF_MONTH)}일 ($wd)"
    }

    private fun showList() {
        list.removeAllViews()
        list.addView(text("날짜", 15f, bold = true).apply { setPadding(0, dp(4), 0, dp(8)) })
        if (days.isEmpty()) list.addView(text("아직 없어요", 13f, SUB))
        days.forEachIndexed { i, (it, _) ->
            val on = i == cur
            list.addView(text(dayText(it.title) + if (i == 0 && it.title.startsWith(today())) "  · 지난 정시까지" else "", 15f,
                if (on) Color.WHITE else 0xFFD5DCE6.toInt(), on).apply {
                background = round(if (on) 0xFF22324A.toInt() else PANEL, 12, if (on) ACCENT else LINE)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setOnClickListener { play(i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun today() = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    private fun step(d: Int) {
        val n = cur + d
        if (n < 0 || n >= days.size) {
            msg.text = if (d > 0) "더 이전 영상이 없어요" else "가장 최근 날이에요"
            msg.visibility = View.VISIBLE
            ui.postDelayed({ if (player?.isPlaying == true) msg.visibility = View.GONE }, 1500)
            return
        }
        play(n)
    }

    private fun play(i: Int) {
        stop()
        cur = i
        showList()
        title.text = dayText(days[i].first.title)
        msg.text = "불러오는 중…"
        msg.visibility = View.VISIBLE
        val vlc = LibVLC(this, arrayListOf("--no-audio"))
        val mp = MediaPlayer(vlc)
        mp.attachViews(videoLayout, null, false, false)
        mp.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.Playing -> ui.post {
                    msg.visibility = View.GONE
                    btnPlay.text = "❚❚"
                    player?.rate = speeds[speed]
                }
                MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> ui.post { btnPlay.text = "▶" }
                MediaPlayer.Event.EndReached -> ui.post { btnPlay.text = "▶"; if (cur > 0) play(cur - 1) }
                MediaPlayer.Event.EncounteredError -> ui.post { msg.text = "이 영상을 열지 못했어요"; msg.visibility = View.VISIBLE }
            }
        }
        val media = Media(vlc, Uri.parse(days[i].second))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":network-caching=1500")
        mp.media = media
        media.release()
        libVlc = vlc
        player = mp
        mp.play()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val mp = player ?: return
            val len = mp.length
            if (len > 0 && !dragging) {
                seek.max = len.toInt()
                seek.progress = mp.time.toInt().coerceAtLeast(0)
                pos.text = mmss(mp.time) + " / " + mmss(len)
            }
            ui.postDelayed(this, 300)
        }
    }

    private fun mmss(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "${s / 60}:%02d".format(s % 60) }

    private fun togglePause() {
        val mp = player ?: run { if (days.isNotEmpty()) play(maxOf(cur, 0)); return }
        if (mp.isPlaying) mp.pause() else mp.play()
    }

    private fun cycleSpeed() {
        speed = (speed + 1) % speeds.size
        val s = speeds[speed]
        btnSpeed.text = if (s < 1f) "0.5x" else "${s.toInt()}x"
        player?.rate = s
    }

    private fun stop() {
        ui.removeCallbacks(tick)
        player?.let { it.stop(); it.detachViews(); it.release() }
        player = null
        libVlc?.release()
        libVlc = null
    }

    companion object {
        private const val BG = 0xFF0E1621.toInt()
        private const val PANEL = 0xFF151F2C.toInt()
        private const val LINE = 0xFF1F2B3A.toInt()
        private const val ACCENT = 0xFF4D7CFF.toInt()
        private const val SUB = 0xFF8A97A8.toInt()
    }
}
