package com.homecam.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.sqrt

/**
 * 양방향 대화 (전화처럼 양쪽이 동시에 말함).
 *
 * - 폰 마이크 → 카메라 talkd (A-law, 16 kHz, 모노, "ALW3"). 카메라 스피커에 맞게 바꾸는 일은
 *   카메라 쪽 (/mnt/data/etc/talk.conf) 이 함.
 * - 카메라 마이크 ← 같은 연결로 바로 돌아옴 (A-law 16 kHz, 카메라 마이크가 8 kHz 면 talkd 가
 *   늘려서 보냄). 영상 스트림을 거치지 않으므로 여유분이 거의 없음 (영상보다 목소리가 먼저 들림).
 * - 메아리 막기: 폰 쪽은 안드로이드 통화용 울림 제거, 카메라 쪽 (내 목소리가 카메라 스피커 →
 *   카메라 마이크로 돌아오는 것) 은 EchoCanceller 가 돌아온 소리에서 내 목소리만 빼냄.
 */
object Talk {
    private const val RATE = 16000
    private const val FRAME = 640                 // 40 ms
    /** 말 끝에 마이크를 바로 닫지 않는 시간 */
    private const val HANG_MS = 300L
    /** 이보다 오래 밀린 카메라 소리는 버림 (지연이 쌓이지 않게) */
    private const val MAX_BACKLOG_MS = 250

    @Volatile private var running = false
    @Volatile private var sock: Socket? = null
    @Volatile private var txThread: Thread? = null
    @Volatile private var sentDropped = 0L
    @Volatile var speaking = false
        private set
    /** 마지막으로 내 목소리를 보낸 때 (돌아오는 내 목소리를 줄이는 데 씀) */
    @Volatile private var lastSpoke = 0L
    /** 내가 말하는 동안과 끝난 뒤 이 시간까지 카메라 소리를 줄임 (카메라 스피커 → 마이크 → 폰까지 걸리는 시간 + 방 울림) */
    private const val DUCK_TAIL_MS = 700L
    /** 그때 카메라 소리 크기 (0.35 = 약 -9 dB). 상대 목소리는 작게라도 들리고, 말을 멈추면 바로 원래대로 */
    private const val DUCK_GAIN = 0.35f       // 메아리가 거의 빠지니(48 dB) 덜 줄여서 상대 목소리를 살림
    /** 폰 스피커가 방금 튼 소리 크기 (폰 마이크로 새는 것 구분용). 폰 재생 지연(최대 100 ms)보다 넉넉히 유지 */
    @Volatile private var playPeak = 0.0
    @Volatile private var playPeakAt = 0L
    @Volatile private var leakFrames = 0L
    private const val PLAY_HOLD_MS = 250L
    /** 폰 마이크가 이 비율보다 작게 들으면 폰 스피커에서 샌 소리로 봄 */
    private const val LEAK = 0.3
    /** 고음 깎기 (2단, 약 2 kHz 위를 줄임; 16 kHz 에서 1-exp(-2π·2000/16000)) */
    private const val LP_A = 0.544f
    /** 튀는 소리 상한: 평소엔 아주 큰 것만, 내가 말하는 동안엔 낮게 */
    private const val LIMIT_HI = 16000f
    private const val LIMIT_LO = 3000f
    /** AEC3 한 번에 다루는 길이 (10 ms) */
    private const val F10 = RATE / 100
    /** AEC3 에 내 목소리를 메아리보다 이만큼 먼저 넣어 줌. 30 ms 로는 AEC3 가 지연을 못 잡음 (aec3 delay 0,
     *  erle 0.2): delay 찾기가 그보다 틀리면 메아리가 먼저 와서 못 뺌. 넉넉히 120 ms (AEC3 는 수백 ms 까지 맞춤) */
    private const val AEC3_LEAD = RATE * 120 / 1000

    val active get() = running

    /** 마지막 대화의 수치 (지연 문제 찾기용, 끝나면 카메라 기록으로 보냄) */
    @Volatile var lastStats = ""
        private set

    private var savedMode = AudioManager.MODE_NORMAL
    @Suppress("DEPRECATION") private var savedSpeaker = false

    /** onEnd(null) = 끝남, onEnd("…") = 문제 (UI 스레드 아님) */
    @SuppressLint("MissingPermission")
    fun start(ctx: Context, host: String, port: Int, useAec3: Boolean, onEnd: (String?) -> Unit) {
        if (running) return
        running = true
        sentDropped = 0
        leakFrames = 0; playPeak = 0.0; playPeakAt = 0L
        val am = ctx.getSystemService(AudioManager::class.java)
        Thread {
            var err: String? = null
            var rec: AudioRecord? = null
            var track: AudioTrack? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var rx: Thread? = null
            try {
                useSpeakerForCall(am, true)
                val minIn = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, FRAME * 2) * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("마이크를 열 수 없어요")
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }

                val minOut = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val tb = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minOut, FRAME * 2 * 2))
                if (Build.VERSION.SDK_INT >= 26) tb.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                track = tb.build()
                track.play()

                val s = Socket().apply {
                    tcpNoDelay = true
                    sendBufferSize = 2048                 // 느린 연결에서 내 목소리가 쌓이지 않게
                    connect(InetSocketAddress(host, port), 3000)
                }
                sock = s
                val input = s.getInputStream()
                val out = s.getOutputStream()
                out.write("ALW3".toByteArray())          // A-law 16 kHz 로 보냄 + 울림 제거용 위치표시를 받음
                val ec = EchoCanceller(RATE)

                // 보내기는 따로: 연결이 느려 밀리면 오래된 소리부터 버림 (지연이 쌓이지 않게)
                val q = java.util.concurrent.ArrayBlockingQueue<ByteArray>(4)
                val tx = Thread {
                    try {
                        while (running) {
                            val f = q.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                            out.write(f)
                            // 실제로 보낸 것만 울림 제거의 기준으로 (카메라가 세는 번호와 맞음)
                            val s = ShortArray(f.size)
                            for (i in f.indices) s[i] = ALAW[f[i].toInt() and 0xff]
                            ec.addRef(s, s.size)
                        }
                    } catch (_: Throwable) { }
                    running = false
                }.apply { start() }
                txThread = tx

                // 카메라 소리 받기 → 바로 틀기
                val t = track
                rx = Thread {
                    val din = java.io.DataInputStream(java.io.BufferedInputStream(input, 4096))
                    val hdr = ByteArray(8)
                    val a = ByteArray(8192)
                    val pcm = ShortArray(8192 + F10)
                    val ah = if (useAec3 && Aec3.ok) runCatching { Aec3.create(RATE) }.getOrDefault(0L) else 0L
                    // 기존 방식이 먼저 대부분을 빼고, AEC3 는 남은 것(스피커 찌그러짐 등)을 마저 줄임
                    ec.bypass = false
                    val capQ = ShortArray(8192 + F10)
                    val capP = LongArray(8192 + F10)
                    var capN = 0
                    val rf = ShortArray(F10)
                    val cf = ShortArray(F10)
                    var aIn = 0.0
                    var aOut = 0.0
                    var written = 0L
                    var dropped = 0L
                    var maxBacklog = 0L
                    var bytesIn = 0L
                    var duck = 1f
                    var duckedSamples = 0L
                    var lp1 = 0f
                    var lp2 = 0f
                    var env = 0f
                    var limited = 0L
                    val t0 = System.currentTimeMillis()
                    try {
                        while (running) {
                            // 덩어리: 'E' 'C', 위치(int32 LE), 길이(uint16 LE), A-law
                            din.readFully(hdr, 0, 2)
                            if (hdr[0] != 'E'.code.toByte() || hdr[1] != 'C'.code.toByte()) continue   // 맞을 때까지 한 칸씩
                            din.readFully(hdr, 2, 6)
                            val idx = ((hdr[2].toInt() and 0xff) or ((hdr[3].toInt() and 0xff) shl 8) or
                                ((hdr[4].toInt() and 0xff) shl 16) or (hdr[5].toInt() shl 24)).toLong()
                            val n = (hdr[6].toInt() and 0xff) or ((hdr[7].toInt() and 0xff) shl 8)
                            if (n <= 0 || n > a.size) continue
                            din.readFully(a, 0, n)
                            bytesIn += n
                            for (i in 0 until n) pcm[i] = ALAW[a[i].toInt() and 0xff]
                            ec.process(if (idx >= 0) idx else -1L, pcm, n)     // 버리는 것도 거쳐야 배움이 이어짐
                            var m = n
                            if (ah != 0L) {
                                // AEC3: 10 ms 씩. 스피커가 실제로 낸 내 목소리(찾은 delay 로 맞춤)를 조금 앞서 넣어 줌
                                for (i in 0 until n) { capQ[capN] = pcm[i]; capP[capN] = if (idx >= 0) idx + i else -1L; capN++ }
                                m = 0
                                var off = 0
                                while (capN - off >= F10) {
                                    var re = 0.0
                                    var before = 0.0
                                    for (k in 0 until F10) {
                                        val p = capP[off + k]
                                        val r = if (p >= 0) ec.refAt(p - ec.delay + AEC3_LEAD) else 0.toShort()
                                        rf[k] = r
                                        // 재는 건 메아리가 실제로 오는 때 기준
                                        val r0 = if (p >= 0) ec.refAt(p - ec.delay).toDouble() else 0.0
                                        re += r0 * r0
                                        cf[k] = capQ[off + k]; before += cf[k] * cf[k].toDouble()
                                    }
                                    Aec3.render(ah, rf)
                                    Aec3.capture(ah, cf)
                                    if (re / F10 > 1e6) {
                                        var after = 0.0
                                        for (k in 0 until F10) after += cf[k] * cf[k].toDouble()
                                        aIn += before; aOut += after
                                    }
                                    System.arraycopy(cf, 0, pcm, m, F10)
                                    m += F10; off += F10
                                }
                                System.arraycopy(capQ, off, capQ, 0, capN - off)
                                System.arraycopy(capP, off, capP, 0, capN - off)
                                capN -= off
                            }
                            val backlog = written - (t.playbackHeadPosition.toLong() and 0xffffffffL)
                            if (backlog > maxBacklog) maxBacklog = backlog
                            // 밀렸으면 (폰이 잠깐 멈췄다든지) 버려서 따라잡음
                            if (backlog > RATE * MAX_BACKLOG_MS / 1000 || din.available() > RATE * MAX_BACKLOG_MS / 1000) { dropped += m; continue }
                            // 울림 제거가 덜 맞을 때 (TV 소리, 방이 바뀜) 남는 내 목소리를 마저 줄임: 내가 말하는 동안과
                            // 끝나고 잠깐은 카메라 소리를 작게, 그 뒤엔 천천히 원래대로 (뚝 끊기지 않게)
                            // 카메라의 작은 스피커로 나온 내 목소리는 찢어져서(고음 쪽이 날카로움) 돌아옴:
                            // 줄이는 동안엔 고음도 깎고, 그래도 크게 튀는 소리는 위를 눌러 둠
                            val target = if (System.currentTimeMillis() - lastSpoke < DUCK_TAIL_MS) DUCK_GAIN else 1f
                            for (i in 0 until m) {
                                duck +=(target - duck) * (if (target < duck) 0.01f else 0.0015f)
                                val x = pcm[i].toFloat()
                                lp1 += (x - lp1) * LP_A
                                lp2 += (lp1 - lp2) * LP_A
                                val w = (1f - duck) / (1f - DUCK_GAIN)            // 0 = 평소, 1 = 내가 말하는 중
                                var y = (x + (lp2 - x) * w) * duck
                                val ay = kotlin.math.abs(y)
                                env = if (ay > env) env + (ay - env) * 0.5f else env * 0.9995f
                                val lim = LIMIT_HI + (LIMIT_LO - LIMIT_HI) * w
                                if (env > lim) { y *= lim / env; limited++ }
                                pcm[i] = y.coerceIn(-32768f, 32767f).toInt().toShort()
                            }
                            if (duck < 0.5f) duckedSamples += m
                            if (m > 0) {
                                var ps = 0.0
                                for (i in 0 until m) ps += pcm[i] * pcm[i].toDouble()
                                val pr = sqrt(ps / m)
                                val nowP = System.currentTimeMillis()
                                if (pr >= playPeak || nowP - playPeakAt >= PLAY_HOLD_MS) { playPeak = pr; playPeakAt = nowP }
                            }
                            if (m > 0) t.write(pcm, 0, m)
                            written += m
                        }
                    } catch (_: Throwable) { }
                    ec.remember()
                    val echoInfo = if (ah != 0L) {
                        val db = if (aOut > 0) 10 * kotlin.math.log10((aIn + 1) / (aOut + 1)) else 0.0
                        val st = String.format(java.util.Locale.US, "AEC3 extra cut %.1f dB (erle %.1f, aec3 delay %d ms); old %s",
                            db, Aec3.erle(ah), Aec3.delayMs(ah), ec.stats())
                        Aec3.destroy(ah)
                        st
                    } else (if (useAec3) "old canceller (AEC3 not loaded); " else "old canceller; ") + ec.stats()
                    val secs = (System.currentTimeMillis() - t0) / 1000.0
                    lastStats = String.format(java.util.Locale.US,
                        "talk %.1f s via %s: camera audio in %.1f s, played %.1f s, dropped %.1f s, max phone backlog %d ms; my voice frames dropped %d; ducked %.1f s, limited %.1f s, phone-speaker leak ignored %.1f s; %s",
                        secs, if (Remote.via) "tailscale" else "home", bytesIn / RATE.toDouble(), written / RATE.toDouble(), dropped / RATE.toDouble(),
                        maxBacklog * 1000 / RATE, sentDropped, duckedSamples / RATE.toDouble(), limited / RATE.toDouble(), leakFrames / RATE.toDouble(), echoInfo)
                    running = false
                }.apply { start() }
                // 내 목소리 보내기 (말할 때만; 조용할 땐 0 을 보내 카메라 스피커 잡음을 막음)
                val buf = ShortArray(FRAME)
                var floor = 300.0
                var hangUntil = 0L
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v }
                    val rms = sqrt(sum / n)
                    floor = if (rms < floor) rms else floor * 0.995 + rms * 0.005   // 주변 소음 수준
                    val now = System.currentTimeMillis()
                    // 폰 스피커로 나오는 상대 목소리가 폰 마이크로 새어 들어온 걸 '내가 말함'으로 착각하지 않게:
                    // 방금 튼 소리가 크면 그만큼 기준을 올림 (착각하면 상대 소리를 줄이고 카메라로 되돌려 보냄)
                    val pl = if (now - playPeakAt < PLAY_HOLD_MS) playPeak else 0.0
                    val base = maxOf(600.0, floor * 3)
                    if (rms > base && rms <= pl * LEAK) leakFrames += n
                    if (rms > maxOf(base, pl * LEAK)) hangUntil = now + HANG_MS
                    speaking = now < hangUntil
                    if (speaking) lastSpoke = now
                    val frame = ByteArray(n)
                    for (i in 0 until n) frame[i] = alaw(if (speaking) buf[i].toInt() else 0)
                    while (!q.offer(frame)) { q.poll(); sentDropped++ }
                }
            } catch (t: Throwable) {
                if (running) err = t.message ?: t.javaClass.simpleName
            } finally {
                running = false
                speaking = false
                runCatching { sock?.close() }
                sock = null
                runCatching { rx?.join(1000) }
                runCatching { txThread?.join(500) }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { track?.stop() }
                runCatching { track?.release() }
                runCatching { useSpeakerForCall(am, false) }
            }
            onEnd(err)
        }.start()
    }

    fun stop() {
        running = false
        runCatching { sock?.close() }
    }

    /** 통화 모드로 바꾸고 (폰 울림 제거가 켜짐) 소리는 귀 스피커가 아니라 큰 스피커로 */
    @Suppress("DEPRECATION")
    private fun useSpeakerForCall(am: AudioManager, on: Boolean) {
        if (on) {
            savedMode = am.mode
            savedSpeaker = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else am.isSpeakerphoneOn = true
        } else {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice() else am.isSpeakerphoneOn = savedSpeaker
            am.mode = savedMode
        }
    }

    /** 16비트 → G.711 A-law */
    private fun alaw(pcm: Int): Byte {
        var v = pcm
        val sign = if (v < 0) 0x00 else 0x80
        if (v < 0) v = -v - 1
        if (v > 32635) v = 32635
        var exp = 7
        var m = 0x4000
        while (exp > 0 && (v and m) == 0) { exp--; m = m shr 1 }
        val mant = if (exp > 0) (v shr (exp + 3)) and 0x0f else (v shr 4) and 0x0f
        return ((sign or (exp shl 4) or mant) xor 0x55).toByte()
    }

    /** G.711 A-law → 16비트 */
    private val ALAW = ShortArray(256) { i ->
        val a = i xor 0x55
        var t = (a and 0x0f) shl 4
        val seg = (a and 0x70) shr 4
        t = when (seg) { 0 -> t + 8; 1 -> t + 0x108; else -> (t + 0x108) shl (seg - 1) }
        (if (a and 0x80 != 0) t else -t).toShort()
    }
}
