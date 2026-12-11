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
    private lateinit var btnStream: Button
    private lateinit var btnSound: ImageButton
    private lateinit var btnRec: ImageButton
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
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = Prefs(this)
        videoLayout = findViewById(R.id.videoLayout)
        status = findViewById(R.id.status)
        btnStream = findViewById(R.id.btnStream)
        clock = findViewById(R.id.clock)

        bindPtz(findViewById(R.id.btnUp), "up")
        bindPtz(findViewById(R.id.btnDown), "down")
        bindPtz(findViewById(R.id.btnLeft), "left")
        bindPtz(findViewById(R.id.btnRight), "right")

        btnStream.setOnClickListener {
            prefs.useMain = !prefs.useMain
            updateStreamLabel()
            restartPlayback()
        }
        btnSound = findViewById(R.id.btnSound)
        btnSound.setOnClickListener {
            prefs.soundOn = !prefs.soundOn
            updateSoundLabel()
            toast(if (prefs.soundOn) "소리 켬" else "소리 끔")
            restartPlayback()   // 소리 끔 = 오디오 자체를 받지 않음 (지연 영향 없음)
        }
        updateSoundLabel()
        findViewById<View>(R.id.btnClock).setOnClickListener { toggleClock() }
        findViewById<View>(R.id.btnShot).setOnClickListener { takeScreenshot() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        btnRec = findViewById(R.id.btnRec)
        btnRec.setOnClickListener { toggleRecording() }
        findViewById<View>(R.id.btnPlayback).setOnClickListener {
            startActivity(android.content.Intent(this, PlaybackActivity::class.java))
        }

        updateStreamLabel()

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
        hideSystemBars()
        active = true
        if (clock.visibility == View.VISIBLE) ui.post(clockTick)
        startPlayback()
        ui.post(recPoll)
    }

    override fun onStop() {
        active = false
        ui.removeCallbacks(clockTick)
        ui.removeCallbacks(recPoll)
        stopPlayback()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // ───────────────────────── 영상 ─────────────────────────

    private fun startPlayback() {
        if (player != null) return
        val opts = arrayListOf(
            "--drop-late-frames",
            "--skip-frames",
        )
        // 소리 켬: 지연이 짧은 OpenSL ES 출력 사용 / 소리 끔: 오디오를 아예 받지 않음
        opts += if (prefs.soundOn) "--aout=opensles" else "--no-audio"
        if (!prefs.useUdp) opts += "--rtsp-tcp"   // TCP = 안정적, UDP = 지연 짧음
        val vlc = LibVLC(this, opts)
        val mp = MediaPlayer(vlc)
        // 마지막 true = TextureView 사용 → 스크린샷 가능
        mp.attachViews(videoLayout, null, false, true)
        mp.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) {
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        playing = true
                        ui.removeCallbacks(watchdog)
                        showStatus(null)
                    }
                    MediaPlayer.Event.EncounteredError,
                    MediaPlayer.Event.EndReached -> {
                        playing = false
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
        showStatus("연결 중… ${prefs.host}")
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
        if (active) startPlayback()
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
        btnRec.setColorFilter(if (recording) 0xFFFF3B30.toInt() else 0xFFFFFFFF.toInt())
        btnRec.contentDescription = if (recording) "녹화 중" else "녹화"
        if (recording && recBlink == null) {
            recBlink = android.animation.ObjectAnimator.ofFloat(btnRec, "alpha", 1f, 0.35f).apply {
                duration = 800
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        } else if (!recording) {
            recBlink?.cancel()
            recBlink = null
            btnRec.alpha = 1f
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
        val req = Request.Builder()
            .url("${prefs.haUrl}/api/services/camera/record")
            .header("Authorization", "Bearer ${prefs.haToken}")
            .post(body)
            .build()
        prefs.haRecEndsAt = System.currentTimeMillis() + minutes * 60_000L
        toast("홈어시스턴트 녹화 시작 (최대 ${minutes}분)")
        haHttp.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // HA는 녹화가 시작될 때까지 답을 늦게 주기도 함: 시간 초과는 시작된 것으로 보고 카메라 상태로 확인
                if (e is java.net.SocketTimeoutException) {
                    ui.postDelayed({ fetchRecStatus() }, 4_000)
                } else ui.post {
                    prefs.haRecEndsAt = 0
                    toast("홈어시스턴트에 연결하지 못했어요 (${prefs.haUrl})")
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
        btnSound.setImageResource(if (prefs.soundOn) R.drawable.ic_volume_up else R.drawable.ic_volume_off)
    }

    private fun updateStreamLabel() {
        btnStream.text = if (prefs.useMain) "고화질" else "저지연"
    }

    // ───────────────────────── 조종 (PTZ) ─────────────────────────

    /** 짧게 누르면 1번, 꾹 누르고 있으면 계속 이동 */
    @SuppressLint("ClickableViewAccessibility")
    private fun bindPtz(button: View, dir: String) {
        val repeat = object : Runnable {
            override fun run() {
                sendPtz(dir)
                ui.postDelayed(this, REPEAT_MS)
            }
        }
        button.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    sendPtz(dir)
                    ui.postDelayed(repeat, HOLD_DELAY_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    ui.removeCallbacks(repeat)
                    if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                }
            }
            true
        }
    }

    private fun sendPtz(dir: String) {
        if (!ptzInFlight.compareAndSet(false, true)) return
        val realDir = when (dir) {
            "left" -> if (prefs.invertPan) "right" else "left"
            "right" -> if (prefs.invertPan) "left" else "right"
            "up" -> if (prefs.invertTilt) "down" else "up"
            "down" -> if (prefs.invertTilt) "up" else "down"
            else -> return
        }
        val req = Request.Builder().url(prefs.ptzUrl(realDir, prefs.steps)).build()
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

    private fun takeScreenshot() {
        val tv = findTextureView(videoLayout)
        val bmp = tv?.bitmap
        if (!playing || bmp == null) {
            toast("영상이 나올 때 찍을 수 있어요")
            return
        }
        Thread {
            val ok = saveToGallery(bmp)
            ui.post { toast(if (ok) "사진첩(Pictures/HomeCam)에 저장했어요" else "저장 실패") }
        }.start()
    }

    private fun findTextureView(v: View): TextureView? {
        if (v is TextureView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findTextureView(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun saveToGallery(bmp: Bitmap): Boolean = try {
        val name = "HomeCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HomeCam")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        uri != null && contentResolver.openOutputStream(uri)!!.use {
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, it)
        }
    } catch (e: Exception) {
        false
    }

    // ───────────────────────── 설정 ─────────────────────────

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
        val haUrl = field("홈어시스턴트 주소 (예: http://192.168.50.10:8123)", prefs.haUrl, false)
        val haToken = field("장기 액세스 토큰 (HA 프로필 → 보안 맨 아래에서 만들기)", prefs.haToken, false).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val haEntity = field("카메라 엔티티", prefs.haEntity, false)
        val haMinutes = field("한 번 녹화 최대 길이 (분, 1~60)", prefs.haRecMinutes.toString(), true)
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

        AlertDialog.Builder(this)
            .setTitle("설정  (${BuildConfig.VERSION_NAME})")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장") { _, _ ->
                prefs.host = host.text.toString().ifBlank { prefs.host }
                rtsp.text.toString().toIntOrNull()?.let { prefs.rtspPort = it }
                ptz.text.toString().toIntOrNull()?.let { prefs.ptzPort = it }
                steps.text.toString().toIntOrNull()?.let { prefs.steps = it }
                caching.text.toString().toIntOrNull()?.let { prefs.cachingMs = it }
                prefs.invertPan = invPan.isChecked
                prefs.invertTilt = invTilt.isChecked
                prefs.useUdp = udp.isChecked
                prefs.haUrl = haUrl.text.toString()
                prefs.haToken = haToken.text.toString()
                prefs.haEntity = haEntity.text.toString().ifBlank { "camera.360_kamera" }
                haMinutes.text.toString().toIntOrNull()?.let { prefs.haRecMinutes = it }
                val picked = recButtons.indexOfFirst { it.isChecked }
                if (recLoaded != null && picked >= 0 && recModes[picked].first != recLoaded) {
                    setRecMode(recModes[picked].first, recModes[picked].second)
                }
                restartPlayback()
            }
            .setNegativeButton("취소", null)
            .show()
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
        /** 꾹 누를 때 첫 반복까지 기다리는 시간 */
        private const val HOLD_DELAY_MS = 400L
        /** 꾹 누르고 있을 때 명령 간격 */
        private const val REPEAT_MS = 300L
    }
}
