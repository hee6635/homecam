package com.homecam.viewer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import okhttp3.Response
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var status: TextView
    private lateinit var statusLine: TextView
    private lateinit var btnStream: TextView
    private lateinit var btnSound: TextView
    private lateinit var btnRec: TextView
    private lateinit var actRec: TextView
    private lateinit var btnFull: ImageButton
    private lateinit var zoomFrame: ZoomVideoFrame
    private lateinit var zoomChip: TextView
    private val dp get() = resources.displayMetrics.density
    /** 카메라 rec.cgi 마지막 상태 (null = 아직 모름) */
    private var recStatus: JSONObject? = null
    private lateinit var clock: TextView
    private val clockFmt = SimpleDateFormat("HH:mm:ss.SS", Locale.US)

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null

    private val ui = Handler(Looper.getMainLooper())

    /** 화면에 보이는 동안만 true. 꺼진 뒤에는 재연결하지 않음 */
    private var active = false
    private var playing = false

    private val http = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    /** 앞 조종 명령이 끝나기 전엔 다음 명령을 보내지 않음 (손 뗀 뒤 더 도는 것 방지) */
    private val ptzInFlight = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 앱이 죽으면 이유를 남겨두고, 다음에 열 때 카메라로 보냄 (밖에서 보기 문제 찾기용)
        val crashOut = java.io.File(filesDir, "app-crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crashOut.appendText("${java.util.Date()} ${t.name}\n${android.util.Log.getStackTraceString(e)}\n") }
            prev?.uncaughtException(t, e)
        }
        setContentView(R.layout.activity_main)

        prefs = Prefs(this)
        applyScreenKeep()
        Thread { Remote.reportCrash(applicationContext, prefs) }.start()
        videoLayout = findViewById(R.id.videoLayout)
        status = findViewById(R.id.status)
        statusLine = findViewById(R.id.statusLine)
        btnStream = findViewById(R.id.btnStream)
        btnSound = findViewById(R.id.btnSound)
        btnRec = findViewById(R.id.btnRec)
        actRec = findViewById(R.id.actRec)
        btnFull = findViewById(R.id.btnFull)
        zoomFrame = findViewById(R.id.zoomFrame)
        zoomChip = findViewById(R.id.zoomChip)
        clock = findViewById(R.id.clock)
        setTitles()

        // 아이콘 크기 맞추기 (벡터 기본 24dp)
        sizeIcons(btnRec, 15)
        sizeIcons(findViewById(R.id.title), 21)
        listOf(R.id.actTalk, R.id.actShot, R.id.actRec, R.id.actSay, R.id.actLight, R.id.actPreset)
            .forEach { sizeIcons(findViewById(it), 20) }
        floatNav()
        Ui.install(this)

        // 방향 조종: 큰 조이스틱, 전체화면 작은 조이스틱, 영상 끌기
        findViewById<JoystickView>(R.id.joystick).onDirection = ::ptzHold
        findViewById<JoystickView>(R.id.miniJoystick).onDirection = ::ptzHold
        zoomFrame.onDragDir = ::ptzHold
        zoomFrame.onZoomChanged = { s ->
            zoomChip.visibility = if (s > 1f) View.VISIBLE else View.GONE
            zoomChip.text = String.format(Locale.US, "%.1f× ✕", s)
        }
        zoomChip.setOnClickListener { zoomFrame.resetZoom() }
        findViewById<View>(R.id.homeChip).setOnClickListener {
            showHomeChip(false)
            toast("기본 위치로 돌아가는 중…")
            camCall("home") { if (it == null) { toast("카메라에 못 보냈어요"); showHomeChip(true) } }
        }

        btnStream.setOnClickListener { showStreamMenu() }
        btnSound.setOnClickListener {
            prefs.soundOn = !prefs.soundOn
            updateSoundLabel()
            toast(if (prefs.soundOn) "소리 켬" else "소리 끔")
            restartPlayback()   // 소리 끔 = 오디오 자체를 받지 않음 (지연 영향 없음)
        }
        updateSoundLabel()
        findViewById<View>(R.id.title).setOnLongClickListener { toggleClock(); true }
        // 영상 크기가 정해진 뒤 조이스틱 자리 맞추기
        findViewById<View>(R.id.root).addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot) ui.post { fitControls() }
        }
        findViewById<View>(R.id.controls).addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot) ui.post { fitControls() }
        }
        btnRec.setOnClickListener { toggleRecording() }
        actRec.setOnClickListener { toggleRecording() }
        btnFull.setOnClickListener { toggleFullscreen() }
        // 세로: 영상 아래 줄
        findViewById<View>(R.id.barStream).setOnClickListener { btnStream.performClick() }
        findViewById<View>(R.id.barSound).setOnClickListener { btnSound.performClick() }
        findViewById<View>(R.id.barFull).setOnClickListener { toggleFullscreen() }
        findViewById<View>(R.id.landBack).setOnClickListener { toggleFullscreen() }
        // 가로 전체화면 왼쪽 판: 접었다 폈다
        findViewById<ImageButton>(R.id.landFold).setOnClickListener { b ->
            val items = findViewById<View>(R.id.landItems)
            val open = items.visibility != View.VISIBLE
            items.visibility = if (open) View.VISIBLE else View.GONE
            b.rotation = if (open) 0f else 180f
        }
        // 가로 전체화면: 왼쪽 기능 버튼 = 아래 기능 버튼과 같은 일
        mapOf(R.id.landTalk to R.id.actTalk, R.id.landShot to R.id.actShot, R.id.landRec to R.id.actRec,
            R.id.landLight to R.id.actLight, R.id.landPreset to R.id.actPreset).forEach { (land, act) ->
            findViewById<View>(land).setOnClickListener { findViewById<View>(act).performClick() }
        }
        findViewById<View>(R.id.actShot).setOnClickListener { takeScreenshot(share = false) }
        findViewById<View>(R.id.btnShare).setOnClickListener { takeScreenshot(share = true) }
        findViewById<View>(R.id.navSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.navPlayback).setOnClickListener {
            startActivity(android.content.Intent(this, PlaybackActivity::class.java))
        }
        findViewById<View>(R.id.navAssist).setOnClickListener {
            startActivity(android.content.Intent(this, AssistActivity::class.java))
        }

        // 아직 준비 중인 기능
        findViewById<View>(R.id.actSay).setOnClickListener { showSay() }
        findViewById<View>(R.id.actLight).setOnClickListener { toggleLed() }
        updateLedButton(null)
        setupTalk()
        findViewById<View>(R.id.actPreset).setOnClickListener { showPresetMenu() }

        // 시스템 바 영역만큼 여백 (세로일 때만; 전체화면에서는 바를 숨김)
        val root = findViewById<View>(R.id.root)
        root.setOnApplyWindowInsetsListener { v, ins ->
            @Suppress("DEPRECATION")
            if (isLandscape()) v.setPadding(0, 0, 0, 0)
            else v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop,
                ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            ins
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = 0xFF000000.toInt()
        @Suppress("DEPRECATION")
        window.navigationBarColor = 0xFF000000.toInt()

        updateStreamLabel()
        updateRecLabel()
        updateStatusLine()
        applyOrientation()

        updater = Updater(this)
        updater.check { rel -> askUpdate(rel) }
    }

    // ───────────────────────── 앱 업데이트 ─────────────────────────

    private lateinit var updater: Updater

    private fun askUpdate(rel: Updater.Release) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("새 버전이 있어요")
            .setMessage("지금: ${BuildConfig.VERSION_NAME}\n새 버전: build-${rel.build}\n\n업데이트할까요?")
            .setPositiveButton("업데이트") { _, _ -> startUpdate(rel) }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun startUpdate(rel: Updater.Release) {
        if (!updater.ensureInstallAllowed()) {
            toast("'이 출처 허용'을 켠 뒤 앱을 다시 열어 주세요")
            return
        }
        showStatus("업데이트 받는 중… 0%")
        updater.downloadAndInstall(
            rel,
            onProgress = { pct -> showStatus(if (pct < 100) "업데이트 받는 중… $pct%" else "설치 준비 중…") },
            onError = { msg ->
                showStatus(null)
                toast("업데이트 실패: $msg")
            },
        )
    }

    override fun onStart() {
        super.onStart()
        applySystemBars()
        active = true
        if (clock.visibility == View.VISIBLE) ui.post(clockTick)
        connect()
        ui.post(recPoll)
    }

    /** 절전 모드면 폰 설정대로 화면이 꺼지게 둠, 아니면 보는 동안 계속 켜 둠 */
    private fun applyScreenKeep() {
        if (prefs.powerSave) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStop() {
        Talk.stop()
        active = false
        ui.removeCallbacks(clockTick)
        ui.removeCallbacks(recPoll)
        ptzHold(null)
        stopPlayback()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars()
    }

    // ───────────────────────── 세로 / 전체화면(가로) ─────────────────────────

    private fun isLandscape() =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation()
    }

    /** 전체화면 버튼: 가로로 돌려서 영상만 크게, 다시 누르면 세로. 폰을 돌려도 저절로 돌지 않음 */
    private fun toggleFullscreen() {
        requestedOrientation = if (isLandscape()) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isLandscape()) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun applyOrientation() {
        val land = isLandscape()
        val gone = if (land) View.GONE else View.VISIBLE
        listOf(R.id.header, R.id.controls, R.id.navBar).forEach { findViewById<View>(it).visibility = gone }
        fitControls()
        findViewById<View>(R.id.miniJoystick).visibility = if (land) View.VISIBLE else View.GONE
        findViewById<View>(R.id.landActions).visibility = if (land) View.VISIBLE else View.GONE
        findViewById<View>(R.id.overlayRow).visibility = if (land) View.VISIBLE else View.GONE
        findViewById<View>(R.id.videoBar).visibility = if (land) View.GONE else View.VISIBLE
        findViewById<View>(R.id.headerLine).visibility = gone
        findViewById<View>(R.id.videoBox).let { b ->
            val blp = b.layoutParams as LinearLayout.LayoutParams
            blp.height = if (land) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            blp.weight = if (land) 1f else 0f
            b.layoutParams = blp
        }
        val card = findViewById<View>(R.id.videoCard)
        val lp = card.layoutParams as LinearLayout.LayoutParams
        val m = if (land) 0 else (6 * dp).toInt()        // 세로: 양옆 여백을 줄여 영상을 크게
        lp.setMargins(m, if (land) 0 else (8 * dp).toInt(), m, 0)
        lp.height = if (land) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
        lp.weight = if (land) 1f else 0f
        card.layoutParams = lp
        // 둥근 모서리 (세로일 때만)
        card.clipToOutline = !land
        card.setBackgroundResource(if (land) android.R.color.black else R.drawable.bg_video_card)
        zoomFrame.keepAspect = !land
        btnFull.setImageResource(if (land) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        applySystemBars()
        findViewById<View>(R.id.root).requestApplyInsets()
    }

    /**
     * 조이스틱은 크기 고정. 영상 아래 공간이 모자라면 조종 영역을 위로 올려
     * 조이스틱이 영상 아래쪽에 걸치게 함 (이때 "카메라 방향 제어" 글자는 숨김)
     */
    private fun fitControls() {
        // 조이스틱이 남는 자리에 맞춰 크기를 바꾸므로 따로 옮길 것 없음
        val c = findViewById<LinearLayout>(R.id.controls)
        val lp = c.layoutParams as LinearLayout.LayoutParams
        if (lp.topMargin != 0) { lp.topMargin = 0; c.layoutParams = lp }
    }
    private fun setTitles() {
        findViewById<TextView>(R.id.title).text = prefs.camName
        findViewById<TextView>(R.id.landTitle).text = prefs.camName
    }

    private fun applySystemBars() {
        if (isLandscape()) hideSystemBars() else showSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    /** 아래 탭을 다른 화면들과 같은 떠 있는 둥근 판으로 (반투명, 지금 화면만 흰색) */
    private fun floatNav() {
        val nav = findViewById<LinearLayout>(R.id.navBar)
        nav.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(Ui.NAV_BG); cornerRadius = 28 * dp; setStroke(dp.toInt().coerceAtLeast(1), Ui.LINE)
        }
        nav.elevation = 10 * dp
        (nav.layoutParams as LinearLayout.LayoutParams).apply {
            width = (300 * dp).toInt(); height = (56 * dp).toInt()
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setMargins(0, (4 * dp).toInt(), 0, (16 * dp).toInt())
            nav.layoutParams = this
        }
        for (id in listOf(R.id.navLive, R.id.navPlayback, R.id.navAssist, R.id.navSettings)) {
            val tv = findViewById<TextView>(id)
            val on = id == R.id.navLive
            val c = if (on) android.graphics.Color.WHITE else 0xFF8E8E93.toInt()
            tv.setTextColor(c)
            tv.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(c)
            tv.textSize = 10f
            tv.typeface = if (on) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            tv.setPadding(0, (8 * dp).toInt(), 0, (6 * dp).toInt())
            tv.compoundDrawablePadding = (2 * dp).toInt()
            tv.background = null
            sizeIcons(tv, 20)
        }
    }

    /** 벡터 아이콘을 글자 옆에 맞는 크기로 */
    private fun sizeIcons(tv: TextView, sizeDp: Int) {
        val px = (sizeDp * dp).toInt()
        val d = tv.compoundDrawablesRelative
        d.forEach { it?.setBounds(0, 0, px, px) }
        tv.setCompoundDrawablesRelative(d[0], d[1], d[2], d[3])
    }

    private fun comingSoon(id: Int, name: String, why: String) {
        val tv = findViewById<TextView>(id)
        val s = android.text.SpannableString("$name\n준비 중")
        val start = name.length + 1
        s.setSpan(android.text.style.RelativeSizeSpan(0.78f), start, s.length, 0)
        s.setSpan(android.text.style.ForegroundColorSpan(0xFF8E8E93.toInt()), start, s.length, 0)
        tv.text = s
        tv.alpha = 0.6f
        tv.setOnClickListener { toast("$name: 준비 중 · $why") }
    }

    /** 상태 줄: 연결 상태 + 녹화 중 */
    private fun updateStatusLine() {
        val recording = recStatus?.optBoolean("recording") == true
        val conn = when {
            playing && Remote.via -> "실시간 스트리밍 · 밖에서 (Tailscale)"
            playing -> "실시간 스트리밍 · 연결 양호"
            reconnecting -> "다시 연결하는 중…"
            else -> "연결 중… ${prefs.host}"
        }
        val text = (if (playing) "● " else "○ ") + conn + if (recording) "  ·  ⏺ 녹화 중" else ""
        val s = android.text.SpannableString(text)
        s.setSpan(android.text.style.ForegroundColorSpan(if (playing) 0xFFFF453A.toInt() else 0xFF8E8E93.toInt()), 0, 1, 0)
        if (recording) {
            val i = text.indexOf('⏺')
            s.setSpan(android.text.style.ForegroundColorSpan(0xFFFF6B60.toInt()), i, text.length, 0)
        }
        statusLine.text = s
    }

    private var reconnecting = false

    // ───────────────────────── 영상 ─────────────────────────

    /** 집 와이파이면 카메라로 바로, 아니면 앱 안 Tailscale 길로 (Remote.kt), 그다음 재생 */
    private var routing = false

    private fun connect() {
        if (routing || player != null) return
        routing = true
        showStatus("연결 중… ${prefs.host}")
        Thread {
            val r = Remote.route(applicationContext, prefs)
            ui.post {
                routing = false
                if (!active) return@post
                when (r) {
                    Remote.Route.DIRECT, Remote.Route.REMOTE -> {
                        startPlayback()
                        checkCamState()
                    }
                    Remote.Route.NEED_LOGIN -> retryLater(
                        "카메라에 닿지 않아요 (집 와이파이가 아님?)\n밖에서 보려면: 설정 → 밖에서 보기 → Tailscale 로그인")
                    Remote.Route.OFFLINE -> retryLater(
                        if (prefs.remoteOn) "카메라에 연결할 수 없어요 (밖에서 보기: 집 쪽 Tailscale 길이 꺼져 있을 수 있어요)"
                        else "카메라에 연결할 수 없어요. 다시 시도하는 중…")
                }
            }
        }.start()
    }

    private fun retryLater(msg: String) {
        showStatus(msg)
        ui.removeCallbacks(reconnect)
        ui.postDelayed(reconnect, 5_000)
    }

    private fun startPlayback() {
        if (player != null) return
        val opts = arrayListOf(
            "--drop-late-frames",
            "--skip-frames",
        )
        // 소리 켬: 지연이 짧은 OpenSL ES 출력 사용 / 소리 끔: 오디오를 아예 받지 않음
        opts += if (prefs.soundOn) "--aout=opensles" else "--no-audio"
        if (!prefs.useUdp || Remote.via) opts += "--rtsp-tcp"   // TCP = 안정적, UDP = 지연 짧음 (밖에서는 TCP 만)
        val vlc = LibVLC(this, opts)
        val mp = MediaPlayer(vlc)
        // 마지막 true = TextureView 사용 → 스크린샷 가능
        mp.attachViews(videoLayout, null, false, true)
        mp.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) {
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        playing = true
                        reconnecting = false
                        ui.removeCallbacks(watchdog)
                        showStatus(null)
                        ui.post { updateStatusLine() }
                    }
                    MediaPlayer.Event.EncounteredError,
                    MediaPlayer.Event.EndReached -> {
                        playing = false
                        reconnecting = true
                        ui.post { updateStatusLine() }
                        scheduleReconnect("연결이 끊겼어요. 다시 연결하는 중…")
                    }
                }
            }
        })

        val media = Media(vlc, Uri.parse(prefs.rtspUrl()))
        media.setHWDecoderEnabled(true, false)   // 하드웨어 디코딩 = H.265 부드럽게
        media.addOption(":network-caching=${prefs.cachingMs}")
        media.addOption(":clock-jitter=0")
        media.addOption(":clock-synchro=0")
        mp.media = media
        media.release()

        libVlc = vlc
        player = mp
        playing = false
        showStatus(if (Remote.via) "밖에서 연결 중… (Tailscale)" else "연결 중… ${prefs.host}")
        updateStatusLine()
        mp.play()

        // 10초 안에 영상이 안 나오면 다시 시도
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 10_000)
    }

    private fun stopPlayback() {
        ui.removeCallbacks(reconnect)
        ui.removeCallbacks(watchdog)
        player?.let {
            it.setEventListener(null)
            it.stop()
            it.detachViews()
            it.release()
        }
        libVlc?.release()
        player = null
        libVlc = null
        playing = false
    }

    private fun restartPlayback() {
        stopPlayback()
        if (active) connect()
    }

    private val reconnect = Runnable { if (active) restartPlayback() }

    private val watchdog = Runnable {
        if (active && !playing) scheduleReconnect("카메라 응답이 없어요. 다시 연결하는 중…")
    }

    private fun scheduleReconnect(msg: String) {
        if (!active) return
        showStatus(msg)
        ui.removeCallbacks(reconnect)
        ui.postDelayed(reconnect, 2_000)
    }

    // ───────────────────────── 카메라 위치 / 절전 / LED (cam.cgi) ─────────────────────────

    private val camHttp = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)   // 이동이 끝날 때까지 기다렸다 답함
        .build()

    private fun camCall(query: String, then: (JSONObject?) -> Unit) {
        camHttp.newCall(Request.Builder().url(prefs.camUrl(query)).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { ui.post { then(null) } }
            override fun onResponse(call: Call, response: Response) {
                val st = response.use { r -> runCatching { JSONObject(r.body!!.string()) }.getOrNull() }
                ui.post { then(st) }
            }
        })
    }

    // ───────── 양방향 대화: 누르고 있는 동안 내 목소리가 카메라 스피커로 ─────────

    private fun setupTalk() {
        val tv = findViewById<TextView>(R.id.actTalk)
        showTalk(false)
        tv.setOnClickListener { v ->
            if (Talk.active) { Talk.stop(); return@setOnClickListener }
            if (Say.busy) { toast("음성 방송이 끝나면 눌러 주세요"); return@setOnClickListener }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return@setOnClickListener
            }
            v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            showTalk(true)
            player?.volume = 0                      // 영상 소리는 늦으니, 대화 중엔 바로 오는 소리만
            Talk.start(applicationContext, prefs.linkHost, prefs.linkTalkPort, prefs.aec3) { err ->
                ui.post {
                    showTalk(false)
                    player?.volume = 100
                    if (err != null) toast("대화 안 됨: $err")
                    val st = Talk.lastStats
                    Thread { Remote.sendText(prefs, "$st${if (err != null) " err=$err" else ""}") }.start()
                }
            }
            ui.post(talkTick)
        }
        // 길게 누르면 메아리 제거 방식 바꾸기 (시험용: 새 방식 AEC3 ↔ 기존 방식)
        tv.setOnLongClickListener {
            if (Talk.active) { toast("대화를 끝내고 바꿔 주세요"); return@setOnLongClickListener true }
            prefs.aec3 = !prefs.aec3
            toast(if (!prefs.aec3) "메아리 제거: 기존 방식"
                  else if (Aec3.ok) "메아리 제거: 새 방식 (AEC3)"
                  else "메아리 제거: 새 방식을 이 폰에서 못 불러와 기존 방식으로 해요")
            true
        }
    }

    // ───────── 음성 방송 (TTS): 글을 쓰면 카메라 스피커가 읽어 줌 ─────────

    /** 열려 있는 음성 방송 창의 상태 줄 (음악 파일을 고르고 돌아왔을 때 씀) */
    private var sayStatus: TextView? = null

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SONG) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        sayStatus?.text = "🎵 준비하는 중…"
        Say.playFile(applicationContext, uri, prefs.sayClipSec, prefs.linkHost, prefs.linkTalkPort) { err ->
            ui.post { sayStatus?.text = if (err == null) "✅ 다 틀었어요" else "❌ $err" }
            Remote.sendText(prefs, "${Say.lastStats}${if (err != null) " err=$err" else ""}")
        }
        ui.postDelayed({ if (Say.busy) sayStatus?.text = "🎵 트는 중… (⏹ 로 멈춤)" }, 1500)
    }

    private fun showSay() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val input = EditText(this).apply {
            hint = "카메라 스피커로 말할 내용"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            box.addView(this)
        }
        val status = TextView(this).apply { setTextColor(0xFF8E8E93.toInt()); setPadding(0, pad / 4, 0, pad / 4); box.addView(this) }
        // 카메라 스피커 음량 (0~10, 6 = 원래 샤오미 값). 카메라에 저장되어 대화·방송 모두에 적용
        val volLabel = TextView(this).apply { setPadding(0, pad / 2, 0, 0); box.addView(this) }
        fun showVol(v: Int) {
            volLabel.text = "카메라 스피커 음량  $v / 10" + when { v == 6 -> " (원래 크기)"; v == 10 -> " (최대, 소리가 찌그러질 수 있음)"; else -> "" }
        }
        val volBar = android.widget.SeekBar(this).apply {
            max = 10; progress = 6; isEnabled = false
            box.addView(this)
        }
        volLabel.text = "카메라 스피커 음량  (불러오는 중…)"
        camCall("") { st ->
            val v = st?.optInt("vol", -1) ?: -1
            if (v in 0..10) { volBar.progress = v; volBar.isEnabled = true; showVol(v) }
            else volLabel.text = "카메라 스피커 음량  (카메라에 연결 안 됨)"
        }
        volBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, user: Boolean) { if (user) showVol(p) }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {
                val p = s?.progress ?: return
                camCall("vol=$p") { st -> if (st == null) toast("음량을 바꾸지 못했어요") }
            }
        })
        // 목소리 고르기 (폰에 있는 한국어 목소리), 속도·높낮이
        box.addView(TextView(this).apply { text = "목소리"; setPadding(0, pad / 2, 0, 0) })
        val voiceSpin = android.widget.Spinner(this).apply { box.addView(this) }
        var voiceNames = listOf("")
        var voicesLoaded = false                     // 불러오기 전 '기본' 선택이 저장된 값을 덮지 않게
        fun setVoices(names: List<String>) {
            // 홈어시스턴트 목소리 (Edge 등) 먼저, 그다음 폰 목소리
            voiceNames = Say.haVoices.map { it.second } + listOf("") + names
            val labels = Say.haVoices.map { it.first } + listOf("폰 기본 목소리") + names.mapIndexed { i, n ->
                val tag = Regex("x-([a-z]+)").find(n)?.groupValues?.get(1)
                "폰 목소리 ${i + 1}" + (tag?.let { " ($it)" } ?: "")
            }
            voiceSpin.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            voiceSpin.setSelection(voiceNames.indexOf(prefs.sayVoice).coerceAtLeast(0))
        }
        setVoices(emptyList())
        Thread { val v = Say.koreanVoices(this); ui.post { setVoices(v); voicesLoaded = true } }.start()
        voiceSpin.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (voicesLoaded && pos in voiceNames.indices) prefs.sayVoice = voiceNames[pos]
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        fun slider(label: String, low: String, high: String, value: Int, save: (Int) -> Unit) {
            val tv = TextView(this).apply { setPadding(0, pad / 2, 0, 0); box.addView(this) }
            fun show(v: Int) { tv.text = "$label  ${when { v < 90 -> low; v > 110 -> high; else -> "보통" }} ($v%)" }
            show(value)
            box.addView(android.widget.SeekBar(this).apply {
                max = 100                                   // 50 ~ 150 %
                progress = value - 50
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, user: Boolean) { show(p + 50); save(p + 50) }
                    override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
                    override fun onStopTrackingTouch(s: android.widget.SeekBar?) {}
                })
            })
        }
        slider("속도", "느리게", "빠르게", prefs.sayRate) { prefs.sayRate = it }
        slider("높낮이", "낮게", "높게", prefs.sayPitch) { prefs.sayPitch = it }

        // 노래: 폰에 있는 음악 파일을 앞에서부터 잠깐
        box.addView(TextView(this).apply { text = "노래 잠깐 틀기"; setPadding(0, pad / 2, 0, 0) })
        val clipGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf(15, 30, 60).forEach { sec ->
            clipGroup.addView(RadioButton(this).apply {
                text = "${sec}초"; id = View.generateViewId(); tag = sec
                isChecked = prefs.sayClipSec == sec
                setOnClickListener { prefs.sayClipSec = sec }
            })
        }
        box.addView(clipGroup)
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(android.widget.Button(this@MainActivity).apply {
                text = "🎵 음악 파일 고르기"; isAllCaps = false
                setOnClickListener {
                    if (Say.busy) { status.text = "지금 나오는 게 끝나면 눌러 주세요"; return@setOnClickListener }
                    if (Talk.active) { status.text = "양방향 대화 중에는 쓸 수 없어요"; return@setOnClickListener }
                    @Suppress("DEPRECATION")
                    startActivityForResult(android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(android.content.Intent.CATEGORY_OPENABLE); type = "audio/*"
                    }, REQ_SONG)
                }
            })
            addView(android.widget.Button(this@MainActivity).apply {
                text = "⏹ 멈추기"; isAllCaps = false
                setOnClickListener { Say.stop(); status.text = "멈췄어요" }
            })
        })
        sayStatus = status

        box.addView(TextView(this).apply { text = "자주 쓰는 말 (누르면 바로 방송)"; setPadding(0, pad / 2, 0, pad / 4) })
        val chips = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; box.addView(this) }

        var say: (String) -> Unit = {}
        fun fillChips() {
            chips.removeAllViews()
            val fixed = listOf("잠시만 기다려 주세요", "택배는 문 앞에 두고 가 주세요", "곧 나갈게요")
            (prefs.sayRecent + fixed).distinct().take(8).forEach { s ->
                chips.addView(TextView(this).apply {
                    text = "🔊  $s"
                    textSize = 15f
                    setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                    setOnClickListener { input.setText(s); say(s) }
                })
            }
        }
        fillChips()

        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("음성 방송")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("말하기", null)          // 눌러도 닫히지 않게 아래에서 따로 처리
            .setNegativeButton("닫기", null)
            .create()
        dlg.setOnDismissListener { sayStatus = null }

        say = fun(text: String) {
            val t = text.trim()
            if (t.isEmpty()) { status.text = "말할 내용을 써 주세요"; return }
            if (Say.busy) { status.text = "아직 말하는 중이에요"; return }
            if (Talk.active) { status.text = "양방향 대화 중에는 쓸 수 없어요"; return }
            status.text = "말하는 중…"
            prefs.sayRecent = listOf(t) + prefs.sayRecent.filter { it != t }
            val style = Say.Style(prefs.sayVoice, prefs.sayRate, prefs.sayPitch)
            Say.speak(applicationContext, t, style, prefs, prefs.linkHost, prefs.linkTalkPort) { err ->
                ui.post {
                    status.text = if (err == null) "✅ 말했어요" else "❌ $err"
                    if (dlg.isShowing) fillChips()
                }
            }
        }
        dlg.setOnShowListener {
            dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener { say(input.text.toString()) }
        }
        dlg.show()
    }

    /** 대화 중: 내가 말하는 동안은 '말하는 중' 으로 */
    private val talkTick = object : Runnable {
        override fun run() {
            if (!Talk.active) return
            showTalk(true, Talk.speaking)
            // 영상이 다시 연결되면 새 플레이어는 소리가 켜져 있음 → 늦게 오는 내 목소리가 다시 들림. 계속 끔
            player?.let { if (it.volume != 0) it.volume = 0 }
            ui.postDelayed(this, 150)
        }
    }

    private fun showTalk(on: Boolean, speaking: Boolean = false) {
        val tv = findViewById<TextView>(R.id.actTalk)
        tv.text = when {
            !on -> "양방향 대화"
            speaking -> "말하는 중…"
            else -> "대화 중 · 끄기"
        }
        tv.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
            when {
                speaking -> 0xFFFF453A.toInt()
                on -> 0xFF30D158.toInt()
                else -> 0xFF8E8E93.toInt()
            })
        tv.alpha = 1f
        findViewById<ImageButton>(R.id.landTalk).imageTintList = android.content.res.ColorStateList.valueOf(
            when { speaking -> 0xFFFF453A.toInt(); on -> 0xFF30D158.toInt(); else -> 0xFFFFFFFF.toInt() })
    }
    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
                toast("이제 양방향 대화를 누르면 카메라와 대화할 수 있어요")
            else toast("마이크를 허용해야 말할 수 있어요")
        }
    }

    // ───────── 카메라 LED 켜기/끄기 (켜면 마지막 색: 주황/파랑) ─────────

    private var ledState: String? = null   // off | orange | blue, 모르면 null

    private fun updateLedButton(led: String?) {
        ledState = led
        val tv = findViewById<TextView>(R.id.actLight)
        val on = led != null && led != "off"
        tv.text = when (led) {
            null -> "LED"
            "off" -> "LED 꺼짐"
            else -> "LED 켜짐"
        }
        tv.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
            when {
                led == "blue" -> 0xFF0A84FF.toInt()
                on -> 0xFFFF9F2E.toInt()
                else -> 0xFF8E8E93.toInt()
            })
        tv.alpha = if (led == null) 0.6f else 1f
    }

    private fun toggleLed() {
        val want = if (ledState == null || ledState == "off") "on" else "off"
        camCall("led=$want") { st ->
            if (st == null) { toast("카메라에 못 보냈어요"); return@camCall }
            updateLedButton(st.optString("led"))
            toast(if (st.optString("led") == "off") "LED를 껐어요" else "LED를 켰어요")
        }
    }

    /** 절전 위치에 서 있으면 영상 아래에 '기본 위치로 이동' 버튼 (조이스틱을 쓰면 사라짐) */
    private fun showHomeChip(show: Boolean) {
        findViewById<View>(R.id.homeChip).visibility = if (show) View.VISIBLE else View.GONE
    }

    /** 앱을 열 때: LED 상태, 절전 위치에 있으면 기본 위치 버튼 (보기 시작하면 녹화는 알아서 다시 시작) */
    private fun checkCamState() {
        camCall("") { st ->
            if (st == null) return@camCall
            updateLedButton(st.optString("led"))
            showHomeChip(st.optBoolean("parked") && ptzDir == null)
            if (st.optBoolean("calibrating")) toast("카메라가 위치를 맞추는 중이에요 (30초쯤)")
        }
    }

    private fun showPresetMenu() {
        PresetSheet(this, ::camCall, ::toast) { p ->
            if (p.id == "home") showHomeChip(false)
            toast("'${p.name}'(으)로 가는 중…")
            camCall("pgo=${p.id}") { st ->
                if (st == null) { toast("카메라에 못 보냈어요"); return@camCall }
                // 예전 카메라 스크립트: 기본/절전만
                if (st.optJSONArray("presets") == null)
                    camCall(if (p.id == "home") "home" else "gosleeppos") { }
                else showHomeChip(st.optBoolean("parked") && p.id != "home")
            }
        }.show()
    }
    // ───────────────────────── 녹화 버튼 ─────────────────────────

    /** 화면이 켜져 있는 동안 5초마다 카메라 녹화 상태를 읽어 버튼에 표시 */
    private val recPoll = object : Runnable {
        override fun run() {
            if (!active) return
            fetchRecStatus()
            ui.postDelayed(this, 5_000)
        }
    }

    private fun fetchRecStatus(query: String = "", then: ((JSONObject?) -> Unit)? = null) {
        http.newCall(Request.Builder().url(prefs.recUrl(query)).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                ui.post { then?.invoke(null) }
            }
            override fun onResponse(call: Call, response: Response) {
                val st = response.use { r -> runCatching { JSONObject(r.body!!.string()) }.getOrNull() }
                ui.post {
                    if (st != null) { recStatus = st; updateRecLabel() }
                    then?.invoke(st)
                }
            }
        })
    }

    private var recBlink: android.animation.ObjectAnimator? = null

    /** 녹화 중이면 빨간 버튼이 천천히 깜빡임 */
    private fun updateRecLabel() {
        val recording = recStatus?.optBoolean("recording") == true
        val mode = recStatus?.optString("mode") ?: ""
        btnRec.setBackgroundResource(if (recording) R.drawable.btn_overlay_on else R.drawable.btn_overlay)
        btnRec.text = if (recording) "녹화 중" else "녹화"
        findViewById<ImageButton>(R.id.landRec).imageTintList = android.content.res.ColorStateList.valueOf(
            if (recording) 0xFFFF453A.toInt() else 0xFFFFFFFF.toInt())
        actRec.text = when {
            mode == "sd" && recording -> "SD 녹화 중"
            mode == "sd" -> "SD 녹화"
            recording -> "녹화 멈추기"
            else -> "수동 녹화"
        }
        actRec.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
            if (recording) 0xFFFF453A.toInt() else 0xFFF2F2F7.toInt())
        updateStatusLine()
        if (recording && recBlink == null) {
            recBlink = android.animation.ObjectAnimator.ofFloat(actRec, "alpha", 1f, 0.45f).apply {
                duration = 800
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        } else if (!recording) {
            recBlink?.cancel()
            recBlink = null
            actRec.alpha = 1f
        }
    }

    // 홈어시스턴트 수동 녹화: 시작 = HA camera.record (정해진 최대 길이),
    // 멈춤 = 카메라가 HA 연결을 끊고 남은 시간 동안 다시 못 붙게 함 (HA에는 멈춤 기능이 없음)
    private val haHttp = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun toggleHaRecording(recordingNow: Boolean) {
        val remainingMs = prefs.haRecEndsAt - System.currentTimeMillis()
        if (recordingNow || remainingMs > 0) {
            AlertDialog.Builder(this)
                .setMessage("홈어시스턴트 녹화를 멈출까요?")
                .setPositiveButton("멈추기") { _, _ ->
                    val sec = (remainingMs / 1000).coerceIn(30, 3700)
                    prefs.haRecEndsAt = 0
                    fetchRecStatus("stop=$sec") {
                        toast(if (it != null) "녹화를 멈췄어요 (몇 초 뒤 불 꺼짐)" else "카메라에 못 보냈어요")
                    }
                }
                .setNegativeButton("취소", null)
                .show()
            return
        }
        if (prefs.haUrl.isEmpty() || prefs.haToken.isEmpty()) {
            toast("설정에서 홈어시스턴트 주소와 토큰을 넣어 주세요")
            showSettings()
            return
        }
        val minutes = prefs.haRecMinutes
        val body = JSONObject()
            .put("entity_id", prefs.haEntity)
            .put("filename", "/media/homecam/{{ now().strftime('%Y%m%d_%H%M%S') }}.mp4")
            .put("duration", minutes * 60)
            .toString()
            .toRequestBody("application/json".toMediaType())
        prefs.haRecEndsAt = System.currentTimeMillis() + minutes * 60_000L
        toast("홈어시스턴트 녹화 시작 (최대 ${minutes}분)")
        // 카메라에 '이만큼 녹화한다'고 알림: HA가 영상을 받아 가기만 할 때(대시보드 실시간 보기)는 녹화 표시를 안 켬
        fetchRecStatus("start=${minutes * 60}")
        // 밖에서는 HA 주소도 앱 안 Tailscale 중계로 (중계를 만드는 데 네트워크를 씀 → 백그라운드)
        Thread {
        val req = Request.Builder()
            .url("${Remote.haBase(prefs)}/api/services/camera/record")
            .header("Authorization", "Bearer ${prefs.haToken}")
            .post(body)
            .build()
        haHttp.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // HA는 녹화가 시작될 때까지 답을 늦게 주기도 함: 시간 초과는 시작된 것으로 보고 카메라 상태로 확인
                if (e is java.net.SocketTimeoutException) {
                    ui.postDelayed({ fetchRecStatus() }, 4_000)
                } else ui.post {
                    prefs.haRecEndsAt = 0
                    toast(if (Remote.via) "밖에서 홈어시스턴트에 닿지 못했어요 (Tailscale 확인)" else "홈어시스턴트에 연결하지 못했어요 (${prefs.haUrl})")
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.use { it.code }
                ui.post {
                    when {
                        code in 200..299 -> ui.postDelayed({ fetchRecStatus() }, 3_000)
                        code == 401 -> { prefs.haRecEndsAt = 0; toast("홈어시스턴트 토큰이 맞지 않아요 (설정 확인)") }
                        else -> { prefs.haRecEndsAt = 0; toast("홈어시스턴트 녹화 실패 ($code)") }
                    }
                }
            }
        })
        }.start()
    }

    private fun toggleRecording() {
        val st = recStatus ?: run { toast("카메라 녹화 상태를 아직 못 읽었어요"); fetchRecStatus(); return }
        when (st.optString("mode")) {
            "sd" -> AlertDialog.Builder(this)
                .setMessage("SD카드 녹화를 끌까요?")
                .setPositiveButton("끄기") { _, _ ->
                    fetchRecStatus("mode=off") { toast(if (it != null) "녹화를 껐어요" else "카메라에 못 보냈어요") }
                }
                .setNegativeButton("취소", null)
                .show()
            "ha" -> toggleHaRecording(st.optBoolean("recording"))
            else -> {
                if (!st.optBoolean("sd")) {
                    toast("카메라에 SD카드가 없어요 (FAT32 카드를 꽂아 주세요)")
                    return
                }
                fetchRecStatus("mode=sd") {
                    toast(if (it != null) "SD카드 녹화 시작 (몇 초 뒤 빨간불)" else "카메라에 못 보냈어요")
                }
            }
        }
    }

    private fun updateSoundLabel() {
        btnSound.setCompoundDrawablesRelative(
            getDrawable(if (prefs.soundOn) R.drawable.ic_volume_up else R.drawable.ic_volume_off), null, null, null)
        sizeIcons(btnSound, 15)
        btnSound.text = ""
        sizeIcons(btnSound, 22)
        findViewById<ImageButton>(R.id.barSound).setImageResource(if (prefs.soundOn) R.drawable.ic_volume_up else R.drawable.ic_volume_off)
    }

    /** 화질 이름: 0 = 빠름(360p 보조 화면), 1~4 = 1080p 카메라 화질 단계 0~3 */
    private val streamNames = listOf("빠름", "보통", "선명", "더 선명", "최고")

    private fun streamChoice() = if (prefs.useMain) 1 + prefs.camVq.coerceIn(0, 3) else 0

    private fun updateStreamLabel() {
        val name = streamNames[streamChoice()]
        btnStream.text = name
        findViewById<TextView>(R.id.barStream).text = name
        if (::statusLine.isInitialized) updateStatusLine()
    }

    /** 화질 고르기. 1080p 단계는 카메라에 저장되고 (모든 폰·녹화에 같이 적용) 영상이 25초쯤 끊김 */
    private fun showStreamMenu() {
        val items = arrayOf(
            "빠름 · 360p\n지연이 가장 적어요. 밖에서 볼 때 좋아요",
            "보통 · 1080p\n카메라 원래 화질",
            "선명 · 1080p\n데이터 약 3배, 지연 거의 없음",
            "더 선명 · 1080p\n데이터 약 6배",
            "최고 · 1080p\n데이터 약 9배, 1초쯤 늦을 수 있어요",
        )
        fun pick(dlgPick: Int, camVq: Int?) {
            AlertDialog.Builder(this)
                .setTitle("화질")
                .setSingleChoiceItems(items, dlgPick) { d, which ->
                    d.dismiss()
                    if (which == 0) {
                        if (prefs.useMain) { prefs.useMain = false; updateStreamLabel(); restartPlayback() }
                        return@setSingleChoiceItems
                    }
                    val lv = which - 1
                    val wasMain = prefs.useMain
                    prefs.useMain = true
                    if (camVq != null && lv != camVq) {
                        camCall("vq=$lv") { st ->
                            if (st == null) { toast("카메라에 못 보냈어요"); return@camCall }
                            prefs.camVq = st.optInt("vq", lv)
                            updateStreamLabel()
                            toast("화질을 바꾸는 중이에요. 25초쯤 뒤 영상이 다시 나와요")
                            // 카메라 영상 프로그램이 다시 켜진 뒤 새로 연결
                            ui.postDelayed({ if (active) restartPlayback() }, 28_000)
                        }
                    } else if (camVq == null && lv != 1) {
                        toast("카메라에 연결 안 돼서 화질 단계는 못 바꿨어요")
                    }
                    updateStreamLabel()
                    if (!wasMain) restartPlayback()
                }
                .setNegativeButton("닫기", null)
                .show()
        }
        camCall("") { st ->
            val vq = st?.takeIf { it.has("vq") }?.optInt("vq")
            if (vq != null) { prefs.camVq = vq; updateStreamLabel() }
            pick(streamChoice(), vq)
        }
    }

    // ───────────────────────── 조종 (PTZ) ─────────────────────────

    /** 지금 누르고 있는 방향. 처음 1번 보내고, 계속 누르고 있으면 반복 */
    private var ptzDir: String? = null
    private val ptzRepeat = object : Runnable {
        override fun run() {
            val d = ptzDir ?: return
            // 누르고 있는 동안은 넉넉히 보내서 카메라가 쉬지 않고 이어 움직이게 (손 떼면 stop 으로 끊음)
            sendPtz(d, maxOf(prefs.steps, HELD_STEPS))
            ui.postDelayed(this, REPEAT_MS)
        }
    }

    /** 새 방향이 오면 카메라는 하던 움직임을 끊고 새 지시만 따름. 손을 떼면 "stop" 으로 바로 멈춤 */
    private fun ptzHold(dir: String?) {
        ui.removeCallbacks(ptzRepeat)
        val was = ptzDir
        ptzDir = dir
        if (dir == null) {
            if (was != null) sendPtzStop()
            return
        }
        showHomeChip(false)      // 손으로 움직이면 '기본 위치로' 버튼은 치움
        ptzInFlight.set(false)   // 방향이 바뀌면 앞 요청을 기다리지 않고 바로 보냄
        sendPtz(dir)
        ui.postDelayed(ptzRepeat, REPEAT_MS)
    }

    private fun sendPtzStop() {
        val req = Request.Builder().url(prefs.ptzUrl("stop", 0)).build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun sendPtz(dir: String, steps: Int = prefs.steps) {
        if (!ptzInFlight.compareAndSet(false, true)) return
        // 8방향: 세로(up/down) + 가로(left/right) 조합, 반전 설정은 각각 적용
        var v = when { dir.startsWith("up") -> "up"; dir.startsWith("down") -> "down"; else -> "" }
        var h = when { dir.endsWith("left") -> "left"; dir.endsWith("right") -> "right"; else -> "" }
        if (prefs.invertTilt) v = when (v) { "up" -> "down"; "down" -> "up"; else -> v }
        if (prefs.invertPan) h = when (h) { "left" -> "right"; "right" -> "left"; else -> h }
        val realDir = v + h
        if (realDir.isEmpty()) { ptzInFlight.set(false); return }
        val req = Request.Builder().url(prefs.ptzUrl(realDir, steps)).build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                ptzInFlight.set(false)
                ui.post { toast("조종 실패: 카메라에 연결할 수 없어요") }
            }

            override fun onResponse(call: Call, response: Response) {
                val ok = response.isSuccessful
                response.close()
                ptzInFlight.set(false)
                if (!ok) ui.post { toast("조종 실패 (HTTP ${response.code})") }
            }
        })
    }

    // ───────────────────────── 스크린샷 ─────────────────────────

    /** 스냅샷: 사진첩에 저장. share = true 면 저장 뒤 공유 창 열기 */
    private fun takeScreenshot(share: Boolean) {
        val tv = findTextureView(videoLayout)
        val bmp = tv?.bitmap
        if (!playing || bmp == null) {
            toast("영상이 나올 때 찍을 수 있어요")
            return
        }
        Thread {
            val uri = saveToGallery(bmp)
            ui.post {
                when {
                    uri == null -> toast("저장 실패")
                    share -> startActivity(android.content.Intent.createChooser(
                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "image/jpeg"
                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, "스냅샷 공유"))
                    else -> toast("사진첩(Pictures/HomeCam)에 저장했어요")
                }
            }
        }.start()
    }

    private fun findTextureView(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findTextureView(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun saveToGallery(bmp: Bitmap): Uri? = try {
        val name = "HomeCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HomeCam")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null && contentResolver.openOutputStream(uri)!!.use {
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, it)
            }) uri else null
    } catch (e: Exception) {
        null
    }

    // ───────────────────────── 설정 ─────────────────────────

    /** 녹화영상 화면의 아래 탭 '설정' → 여기로 돌아와 설정 열기 */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("open") == "settings") ui.post { showSettings() }
    }

    /**
     * 홈어시스턴트 기기 연결: 카메라(hamqtt)가 HA의 MQTT(Mosquitto)에 붙을 로그인을 카메라에 넣는다.
     * 비밀번호는 카메라에만 저장되고 앱에는 남기지 않는다 (hex 로 보내 특수문자도 그대로).
     */
    private fun showHaDevice() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val gray = 0xFF8E8E93.toInt()
        box.addView(TextView(this).apply {
            text = "연결하면 홈어시스턴트에 '홈캠' 기기가 생겨요. 움직임 감지, 움직임 녹화·알림, 민감도, 잠자기, LED, " +
                "위치(프리셋), 방향 버튼을 홈어시스턴트 화면과 자동화에서 쓸 수 있어요.\n\n" +
                "처음 한 번: 홈어시스턴트 → 설정 → 사람 → 사용자 탭 → 사용자 추가에서 '홈캠' 전용 사용자를 만들고 " +
                "(관리자 아님), 그 아이디와 비밀번호를 아래에 넣어 주세요."
            setTextColor(gray)
        })
        val status = TextView(this).apply { text = "카메라에서 불러오는 중…"; setPadding(0, pad / 2, 0, pad / 2) }
        box.addView(status)
        box.addView(TextView(this).apply { text = "아이디 (사용자 이름)" })
        val user = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; box.addView(this) }
        box.addView(TextView(this).apply { text = "비밀번호" })
        val pass = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            box.addView(this)
        }
        var configured = false
        fun hex(s: String) = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        fun unhex(h: String) = runCatching {
            String(h.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
        }.getOrDefault("")
        fun show(st: JSONObject?) {
            if (st == null) { status.text = "카메라에 닿지 못했어요"; return }
            configured = st.optBoolean("configured")
            if (configured && user.text.isEmpty()) user.setText(unhex(st.optString("user")))
            if (configured) pass.hint = "그대로 두면 저장된 비밀번호 사용"
            status.text = when (st.optString("state")) {
                "ok" -> "✅ 연결됨 · 홈어시스턴트 → 설정 → 기기에서 '홈캠'을 찾아보세요"
                "auth" -> "❌ 아이디나 비밀번호가 맞지 않아요"
                "down", "connecting" -> if (configured) "연결 중… (홈어시스턴트 MQTT에 닿지 못하면 계속 이 상태예요)" else "연결 안 됨"
                "stopped" -> "카메라 연결 프로그램이 꺼져 있어요 (1분 안에 다시 켜져요)"
                else -> "연결 안 됨"
            }
        }
        fun call(body: String?) {
            val rb = Request.Builder().url(prefs.mqttUrl())
            if (body != null) rb.post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            camHttp.newCall(rb.build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { ui.post { show(null) } }
                override fun onResponse(call: Call, response: Response) {
                    val st = response.use { r -> runCatching { JSONObject(r.body!!.string()) }.getOrNull() }
                    ui.post { show(st) }
                }
            })
        }
        call(null)
        val dlg = AlertDialog.Builder(this)
            .setTitle("홈어시스턴트 기기 연결")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("연결", null)
            .setNeutralButton("연결 끊기", null)
            .setNegativeButton("닫기", null)
            .show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val haHost = runCatching { android.net.Uri.parse(prefs.haUrl).host }.getOrNull().orEmpty()
            val u = user.text.toString().trim()
            val p = pass.text.toString()
            when {
                !haHost.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) ->
                    toast("설정의 홈어시스턴트 주소를 IP로 넣어 주세요 (예: http://192.168.50.243)")
                u.isEmpty() -> toast("아이디를 넣어 주세요")
                p.isEmpty() && !configured -> toast("비밀번호를 넣어 주세요")
                else -> {
                    status.text = "연결해 보는 중…"
                    call("host=$haHost&user=${hex(u)}&pass=${hex(p)}")
                    pass.setText("")
                }
            }
        }
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            status.text = "끊는 중…"
            user.setText("")
            pass.hint = ""
            call("clear=1")
        }
    }

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun field(label: String, value: String, number: Boolean): EditText {
            box.addView(TextView(this).apply { text = label })
            return EditText(this).apply {
                setText(value)
                inputType = if (number) InputType.TYPE_CLASS_NUMBER
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                box.addView(this)
            }
        }
        val name = field("카메라 이름 (맨 위 제목)", prefs.camName, false).apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val host = field("카메라 IP", prefs.host, false)
        val rtsp = field("RTSP 포트 (영상)", prefs.rtspPort.toString(), true)
        val ptz = field("PTZ 포트 (조종)", prefs.ptzPort.toString(), true)
        val steps = field("한 번에 움직일 양 (1~50)", prefs.steps.toString(), true)
        val caching = field("영상 버퍼 ms (낮을수록 저지연, 끊기면 300~500)", prefs.cachingMs.toString(), true)
        val invPan = CheckBox(this).apply { text = "좌우 반전"; isChecked = prefs.invertPan; box.addView(this) }
        val invTilt = CheckBox(this).apply { text = "상하 반전"; isChecked = prefs.invertTilt; box.addView(this) }
        val udp = CheckBox(this).apply {
            text = "UDP로 받기 (지연↓, 와이파이 약하면 화면 깨짐)"
            isChecked = prefs.useUdp
            box.addView(this)
        }
        val powerSave = CheckBox(this).apply {
            text = "절전 모드 (폰 설정 시간이 지나면 화면이 꺼지고 영상도 멈춤)"
            isChecked = prefs.powerSave
            box.addView(this)
        }

        // 밖에서 보기: 앱 안 Tailscale (폰마다 처음 한 번 로그인)
        box.addView(TextView(this).apply { text = "밖에서 보기 (Tailscale)"; setPadding(0, pad, 0, 0) })
        val tsInfo = TextView(this).apply { setTextColor(0xFF8E8E93.toInt()); box.addView(this) }
        val tsButton = android.widget.Button(this).apply { box.addView(this) }
        fun showTs() {
            val st = Remote.state()
            tsInfo.text = when {
                !Remote.available -> "이 폰에서는 쓸 수 없어요 (64비트 폰만)"
                st == "Running" -> "켜짐 · 밖에서도 자동으로 연결돼요" + if (Remote.via) " (지금 Tailscale로 보는 중)" else ""
                st == "Off" && prefs.remoteOn -> "로그인돼 있어요 · 밖에서 열면 자동으로 연결돼요"
                st == "Off" -> "꺼짐 · 로그인하면 집 밖에서도 볼 수 있어요 (Tailscale 앱 필요 없음)"
                st == "NeedsLogin" -> "로그인이 필요해요"
                st == "Starting" -> "연결 중…"
                else -> st
            }
            tsButton.isEnabled = Remote.available
            tsButton.text = if (prefs.remoteOn && st != "NeedsLogin") "Tailscale 로그아웃" else "Tailscale 로그인"
        }
        showTs()
        tsButton.setOnClickListener {
            if (prefs.remoteOn && Remote.state() != "NeedsLogin") {
                prefs.remoteOn = false
                Thread { Remote.logout(); ui.post { showTs() } }.start()
                return@setOnClickListener
            }
            showKeyLogin { showTs() }
        }
        // 녹화 방식: 카메라 rec.cgi 에서 읽어오고, 저장할 때 바뀌었으면 보냄
        box.addView(TextView(this).apply { text = "녹화"; setPadding(0, pad, 0, 0) })
        val recModes = listOf("off" to "끔", "sd" to "SD카드 (카메라에 24시간 녹화)", "ha" to "홈어시스턴트")
        val recGroup = RadioGroup(this)
        val recButtons = recModes.map { (_, label) ->
            RadioButton(this).apply { text = label; id = View.generateViewId(); isEnabled = false; recGroup.addView(this) }
        }
        box.addView(recGroup)
        val recInfo = TextView(this).apply { text = "카메라에서 불러오는 중…"; box.addView(this) }
        box.addView(TextView(this).apply {
            text = "홈어시스턴트 녹화 (⏺ 누르면 시작, 다시 누르면 멈춤 · 파일은 HA 미디어 → homecam)"
            setPadding(0, pad, 0, 0)
        })
        val haUrl = field("홈어시스턴트 주소 (집 주소, 예: http://192.168.50.243 · 밖에서는 Tailscale로 자동)", prefs.haUrl, false)
        val haToken = field("장기 액세스 토큰 (HA 프로필 → 보안 맨 아래에서 만들기)", prefs.haToken, false).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val haEntity = field("카메라 엔티티", prefs.haEntity, false)
        val haMinutes = field("한 번 녹화 최대 길이 (분, 1~60)", prefs.haRecMinutes.toString(), true)
        box.addView(android.widget.Button(this).apply {
            text = "움직임 녹화 설정  ›"
            isAllCaps = false
            setOnClickListener {
                // 토큰을 방금 넣었을 수 있으니 먼저 저장해 둠
                prefs.haUrl = haUrl.text.toString()
                prefs.haToken = haToken.text.toString()
                startActivity(android.content.Intent(this@MainActivity, MotionActivity::class.java))
            }
        })
        box.addView(android.widget.Button(this).apply {
            text = "홈어시스턴트 기기 연결  ›"
            isAllCaps = false
            setOnClickListener {
                prefs.haUrl = haUrl.text.toString()
                showHaDevice()
            }
        })
        // 화면을 안 볼 때 / LED: 카메라 cam.cgi 에서 읽어오고, 저장할 때 바뀌었으면 보냄
        fun radios(title: String, options: List<Pair<String, String>>): List<RadioButton> {
            box.addView(TextView(this).apply { text = title; setPadding(0, pad, 0, 0) })
            val g = RadioGroup(this)
            val bs = options.map { (_, label) ->
                RadioButton(this).apply { text = label; id = View.generateViewId(); isEnabled = false; g.addView(this) }
            }
            box.addView(g)
            return bs
        }
        // 화면을 안 볼 때: 몇 분 뒤 · 어느 프리셋으로 · 녹화 멈출지 (목록은 카메라에서 불러와 채움)
        box.addView(TextView(this).apply { text = "화면을 안 볼 때 (홈어시스턴트는 '보는 중'으로 안 침)"; setPadding(0, pad, 0, 0) })
        val idleDelay = field("몇 분 동안 아무도 안 보면 (분)", "3", true)
        box.addView(TextView(this).apply { text = "이동할 위치"; setTextColor(0xFF8E8E93.toInt()) })
        val idleGroup = RadioGroup(this)
        box.addView(idleGroup)
        var idleIds = listOf<String>()
        var idleButtons = listOf<RadioButton>()
        val idleStop = CheckBox(this).apply { text = "녹화도 멈추기 (앱을 열면 다시 시작)"; isEnabled = false; box.addView(this) }
        box.addView(TextView(this).apply {
            text = "기본 위치가 아닌 곳에 있을 때 앱을 열면 영상 아래에 '기본 위치로 이동' 버튼이 떠요. 위치는 '프리셋 위치' 버튼에서 만들고 이름을 바꿔요"
            setTextColor(0xFF8E8E93.toInt())
        })
        val ledModes = listOf("off" to "끔", "orange" to "주황", "blue" to "파랑")
        val ledButtons = radios("카메라 LED", ledModes)
        box.addView(android.widget.Button(this).apply {
            text = "카메라 밝기 · 마이크 · 순찰  ›"
            isAllCaps = false
            setOnClickListener { showCamExtras() }
        })
        var camLoaded: JSONObject? = null
        camCall("") { st ->
            if (st == null) return@camCall
            camLoaded = st
            ledButtons.forEach { it.isEnabled = true }
            val ps = Presets.list(st)
            idleIds = listOf("none") + ps.map { it.id }
            idleButtons = (listOf("그대로 두기") + ps.map { it.name }).map { label ->
                RadioButton(this).apply { text = label; id = View.generateViewId(); idleGroup.addView(this) }
            }
            // 예전 카메라 스크립트(idle_pos 없음)는 idle 모드에서 짐작
            val pos = st.optString("idle_pos").ifBlank {
                when (st.optString("idle")) { "home" -> "home"; "park", "sleep" -> "sleep"; else -> "none" }
            }
            idleButtons[idleIds.indexOf(pos).coerceAtLeast(0)].isChecked = true
            idleStop.isEnabled = true
            idleStop.isChecked = if (st.has("idle_stop")) st.optInt("idle_stop") == 1 else st.optString("idle") == "sleep"
            ledButtons[ledModes.indexOfFirst { it.first == st.optString("led") }.coerceAtLeast(0)].isChecked = true
            idleDelay.setText(((st.optInt("delay", 180) + 59) / 60).toString())
        }

        var recLoaded: String? = null
        http.newCall(Request.Builder().url(prefs.recUrl()).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                ui.post { recInfo.text = "카메라 녹화 설정을 못 불러왔어요" }
            }
            override fun onResponse(call: Call, response: Response) {
                val st = response.use { r -> runCatching { JSONObject(r.body!!.string()) }.getOrNull() }
                ui.post {
                    if (st == null) { recInfo.text = "카메라 녹화 설정을 못 불러왔어요"; return@post }
                    val mode = st.optString("mode", "off")
                    recLoaded = mode
                    recButtons.forEach { it.isEnabled = true }
                    recButtons[recModes.indexOfFirst { it.first == mode }.coerceAtLeast(0)].isChecked = true
                    recInfo.text = recStatusText(st)
                }
            }
        })

        val dlg = AlertDialog.Builder(this)
            .setTitle("설정  (${BuildConfig.VERSION_NAME})")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                prefs.camName = name.text.toString().ifBlank { prefs.camName }
                setTitles()
                prefs.host = host.text.toString().ifBlank { prefs.host }
                rtsp.text.toString().toIntOrNull()?.let { prefs.rtspPort = it }
                ptz.text.toString().toIntOrNull()?.let { prefs.ptzPort = it }
                steps.text.toString().toIntOrNull()?.let { prefs.steps = it }
                caching.text.toString().toIntOrNull()?.let { prefs.cachingMs = it }
                prefs.invertPan = invPan.isChecked
                prefs.invertTilt = invTilt.isChecked
                prefs.useUdp = udp.isChecked
                prefs.powerSave = powerSave.isChecked
                applyScreenKeep()
                prefs.haUrl = haUrl.text.toString()
                prefs.haToken = haToken.text.toString()
                prefs.haEntity = haEntity.text.toString().ifBlank { "camera.360_kamera" }
                haMinutes.text.toString().toIntOrNull()?.let { prefs.haRecMinutes = it }
                camLoaded?.let { st ->
                    val q = mutableListOf<String>()
                    val idle = idleButtons.indexOfFirst { it.isChecked }
                    val delay = idleDelay.text.toString().toIntOrNull()?.coerceIn(1, 1440)?.times(60) ?: st.optInt("delay", 180)
                    val stop = if (idleStop.isChecked) 1 else 0
                    if (idle >= 0 && (idleIds[idle] != st.optString("idle_pos") || stop != st.optInt("idle_stop") || delay != st.optInt("delay"))) {
                        q += if (st.has("idle_pos")) "ipos=${idleIds[idle]}&istop=$stop&delay=$delay"
                        else "idle=${when { idleIds[idle] == "none" -> "none"; stop == 1 -> "sleep"; idleIds[idle] == "home" -> "home"; else -> "park" }}&delay=$delay"
                    }
                    val led = ledButtons.indexOfFirst { it.isChecked }
                    if (led >= 0 && ledModes[led].first != st.optString("led")) q += "led=${ledModes[led].first}"
                    if (q.isNotEmpty()) camCall(q.joinToString("&")) {
                        toast(if (it != null) "카메라 설정을 바꿨어요" else "카메라 설정을 못 보냈어요")
                        if (it != null) updateLedButton(it.optString("led"))
                    }
                }
                val picked = recButtons.indexOfFirst { it.isChecked }
                if (recLoaded != null && picked >= 0 && recModes[picked].first != recLoaded) {
                    setRecMode(recModes[picked].first, recModes[picked].second)
                }
                restartPlayback()
            }
            .setNegativeButton("취소", null)
            .show()
        // 로그인하고 돌아오면 상태가 바로 바뀌어 보이게
        val tsTick = object : Runnable {
            override fun run() {
                if (!dlg.isShowing) return
                showTs()
                ui.postDelayed(this, 1_000)
            }
        }
        ui.postDelayed(tsTick, 1_000)
    }

    /**
     * 카메라 쪽 추가 설정: 화질(인코더), 밝기·명암(영상 처리), 마이크 감도, 순찰.
     * 바꾸는 즉시 카메라로 보냄 (cam.cgi ?vq ?img ?mic ?patrol). 화질은 영상 프로그램을 다시 켜서 25초쯤 끊김.
     */
    private fun showCamExtras() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        fun note(t: String) = TextView(this).apply { text = t; setTextColor(0xFF8E8E93.toInt()); box.addView(this) }
        fun title(t: String) = TextView(this).apply { text = t; setPadding(0, pad, 0, 0); box.addView(this) }
        val status = note("카메라에서 불러오는 중…")

        note("화질은 영상 위 화질 버튼(빠름·보통·선명…)에서 골라요")

        // 밝기·명암: -1 = 카메라 기본, 그 외 0~100 (50 = 보통)
        fun levelBar(name: String): Pair<CheckBox, android.widget.SeekBar> {
            val on = CheckBox(this).apply { text = "$name 직접 조절"; isEnabled = false; box.addView(this) }
            val bar = android.widget.SeekBar(this).apply { max = 100; progress = 50; isEnabled = false; box.addView(this) }
            return on to bar
        }
        title("밝기 · 명암 (끄면 카메라가 알아서)")
        val (brOn, brBar) = levelBar("밝기")
        val (ctOn, ctBar) = levelBar("명암")

        // 마이크
        val micLabel = TextView(this).apply { setPadding(0, pad, 0, 0); box.addView(this) }
        fun showMic(v: Int) { micLabel.text = "마이크 감도  $v / 10" + when { v == 5 -> " (원래)"; v >= 9 -> " (잡음도 커져요)"; else -> "" } }
        val micBar = android.widget.SeekBar(this).apply { max = 10; progress = 5; isEnabled = false; box.addView(this) }
        showMic(5)

        // 순찰
        title("순찰 (잠자기 위치를 뺀 프리셋을 차례로 돌기)")
        val patrolSec = EditText(this).apply { setText("30"); inputType = InputType.TYPE_CLASS_NUMBER; hint = "한 곳에 머무는 초"; box.addView(this) }
        note("한 곳에 머무는 시간(초, 5 이상). 조이스틱·프리셋·잠자기를 쓰면 순찰이 멈춰요")
        val patrolBtn = android.widget.Button(this).apply { isAllCaps = false; isEnabled = false; box.addView(this) }

        var loading = true
        fun send(q: String, ok: String? = null, then: ((JSONObject) -> Unit)? = null) {
            camCall(q) { st ->
                if (st == null) { toast("카메라에 못 보냈어요"); return@camCall }
                ok?.let { toast(it) }
                then?.invoke(st)
            }
        }
        fun sendImg() {
            if (loading) return
            val b = if (brOn.isChecked) brBar.progress else -1
            val c = if (ctOn.isChecked) ctBar.progress else -1
            brBar.isEnabled = brOn.isChecked; ctBar.isEnabled = ctOn.isChecked
            send("img=$b,$c")
        }
        fun showPatrol(on: Boolean) {
            patrolBtn.text = if (on) "순찰 멈추기" else "순찰 시작"
            patrolBtn.tag = on
        }
        val seekDone = object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, user: Boolean) { if (user && s === micBar) showMic(p) }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {
                if (s === micBar) send("mic=${micBar.progress}") else sendImg()
            }
        }
        brBar.setOnSeekBarChangeListener(seekDone); ctBar.setOnSeekBarChangeListener(seekDone); micBar.setOnSeekBarChangeListener(seekDone)
        brOn.setOnCheckedChangeListener { _, _ -> sendImg() }
        ctOn.setOnCheckedChangeListener { _, _ -> sendImg() }
        patrolBtn.setOnClickListener {
            if (patrolBtn.tag == true) { send("patrol=stop", "순찰을 멈췄어요") { showPatrol(false) }; return@setOnClickListener }
            val sec = patrolSec.text.toString().toIntOrNull()?.coerceIn(5, 3600) ?: 30
            send("patrol=$sec") { st ->
                val on = st.optInt("patrol") == 1
                showPatrol(on)
                toast(if (on) "순찰을 시작했어요" else "프리셋이 2개 이상 있어야 해요 (잠자기 위치 빼고)")
            }
        }

        camCall("") { st ->
            if (st == null) { status.text = "카메라에 연결 안 됨"; return@camCall }
            if (!st.has("vq")) { status.text = "카메라 프로그램이 예전 버전이에요"; return@camCall }
            status.text = "바꾸는 즉시 카메라에 적용돼요"
            val img = st.optJSONArray("img")
            val b = img?.optInt(0, -1) ?: -1
            val c = img?.optInt(1, -1) ?: -1
            brOn.isEnabled = true; ctOn.isEnabled = true
            brOn.isChecked = b >= 0; ctOn.isChecked = c >= 0
            if (b >= 0) brBar.progress = b
            if (c >= 0) ctBar.progress = c
            brBar.isEnabled = b >= 0; ctBar.isEnabled = c >= 0
            val m = st.optInt("mic", 5).coerceIn(0, 10)
            micBar.progress = m; micBar.isEnabled = true; showMic(m)
            patrolBtn.isEnabled = true; showPatrol(st.optInt("patrol") == 1)
            loading = false
        }

        AlertDialog.Builder(this)
            .setTitle("카메라 밝기 · 마이크 · 순찰")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("닫기", null)
            .show()
    }

    /**
     * 인증 키로 로그인: Tailscale 관리 페이지에서 키를 하나 만들어 붙여넣기만 하면 됨.
     * (브라우저 로그인은 폰의 Tailscale 앱이 주소를 가로채서 앱 밖으로 나가 버림)
     */
    private fun showKeyLogin(done: () -> Unit) {
        val keysPage = "https://login.tailscale.com/admin/settings/keys"
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        box.addView(TextView(this).apply {
            text = "처음 한 번만 하면 돼요.\n\n" +
                "1. 크롬에서 아래 주소를 열어요 (주소 복사 → 크롬 주소창에 붙여넣기)\n" +
                "   $keysPage\n" +
                "2. 'Generate auth key…' → 그대로 'Generate key'\n" +
                "3. 나온 키(tskey-auth-…)를 'Copy' 하고 여기 붙여넣기 → 로그인"
        })
        box.addView(android.widget.Button(this).apply {
            text = "주소 복사"
            setOnClickListener {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Tailscale keys", keysPage))
                toast("주소를 복사했어요. 크롬 주소창에 붙여넣어 주세요")
            }
        })
        val keyField = EditText(this).apply {
            hint = "tskey-auth-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            box.addView(this)
        }
        val info = TextView(this).apply { setTextColor(0xFF8E8E93.toInt()); box.addView(this) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("밖에서 보기 · Tailscale 로그인")
            .setView(box)
            .setPositiveButton("로그인", null)
            .setNegativeButton("닫기", null)
            .show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val key = keyField.text.toString().trim()
            if (!key.startsWith("tskey-")) { info.text = "tskey- 로 시작하는 키를 붙여넣어 주세요"; return@setOnClickListener }
            info.text = "연결하는 중… (최대 40초)"
            it.isEnabled = false
            Thread {
                val res = runCatching { Remote.loginWithKey(applicationContext, key) }
                ui.post {
                    it.isEnabled = true
                    res.onSuccess {
                        prefs.remoteOn = true
                        toast("로그인했어요. 이제 밖에서도 볼 수 있어요")
                        dlg.dismiss()
                        done()
                    }.onFailure { e ->
                        info.text = "로그인 못 했어요: ${e.message}\n\n" + Remote.logs().lines().takeLast(12).joinToString("\n")
                        info.setTextIsSelectable(true)
                        Thread { Remote.sendLogs(prefs, "login failed: ${e.message}") }.start()
                    }
                }
            }.start()
        }
    }


    private fun recStatusText(st: JSONObject): String {
        val sd = if (st.optBoolean("sd")) {
            val free = st.optLong("sd_free_mb") / 1024.0
            val total = st.optLong("sd_total_mb") / 1024.0
            String.format(Locale.US, "SD카드: %.1f / %.1f GB 남음", free, total)
        } else "SD카드: 없음 (FAT32 카드를 꽂으면 자동 인식)"
        val rec = if (st.optBoolean("recording")) "지금 녹화 중 ●" else "녹화 안 하는 중"
        return "$sd\n$rec"
    }

    private fun setRecMode(mode: String, label: String) {
        http.newCall(Request.Builder().url(prefs.recUrl("mode=$mode")).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                ui.post { toast("녹화 설정을 카메라에 못 보냈어요") }
            }
            override fun onResponse(call: Call, response: Response) {
                val ok = response.use { it.isSuccessful }
                ui.post { toast(if (ok) "녹화: $label" else "녹화 설정 실패 (${response.code})") }
            }
        })
    }

    // ───────────────────────── 지연 측정 시계 ─────────────────────────

    private val clockTick = object : Runnable {
        override fun run() {
            clock.text = clockFmt.format(Date())
            ui.postDelayed(this, 30)
        }
    }

    private fun toggleClock() {
        if (clock.visibility == View.VISIBLE) {
            clock.visibility = View.GONE
            ui.removeCallbacks(clockTick)
        } else {
            clock.visibility = View.VISIBLE
            ui.post(clockTick)
            toast("영상 속 카메라 시각과 비교하세요 (폰 화면 캡처하면 정확)")
        }
    }

    // ───────────────────────── 기타 ─────────────────────────

    private fun showStatus(msg: String?) = ui.post {
        status.text = msg ?: ""
        status.visibility = if (msg == null) View.GONE else View.VISIBLE
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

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
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    companion object {
        /** 마이크 권한 요청 번호 */
        private const val REQ_MIC = 71
        private const val REQ_SONG = 72
        /** 꾹 누를 때 첫 반복까지 기다리는 시간 */
        private const val HOLD_DELAY_MS = 400L
        /** 꾹 누르고 있을 때 명령 간격 */
        private const val REPEAT_MS = 300L
        /** 꾹 누르고 있을 때 한 번에 보내는 칸 수 */
        private const val HELD_STEPS = 10
    }
}
