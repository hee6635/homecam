package com.homecam.viewer

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 음성 방송 (TTS): 폰의 음성 합성으로 글을 소리로 만들어 카메라 스피커로 틀어 줌.
 *
 * 양방향 대화와 같은 카메라 talkd (포트 8556) 로 보냄. 머리말 "P16K" 다음에 16비트 PCM,
 * 16 kHz, 모노 (카메라 스피커가 16 kHz, camera/ao16.md) 를 실제 시간에 맞춰 조금씩 보냄.
 */
object Say {
    private const val RATE = 16000
    private const val CHUNK = 640               // 40 ms
    private const val LEAD_MS = 160L            // 이만큼은 미리 보내 둠 (끊김 방지)

    @Volatile var busy = false
        private set
    @Volatile private var sock: Socket? = null

    /** 목소리 설정: voice = 폰 음성 이름 ("" = 기본), rate·pitch = 퍼센트 (100 = 보통) */
    data class Style(val voice: String, val rate: Int, val pitch: Int)

    /** 폰에 있는 한국어 목소리 이름들 (UI 스레드 아님에서 부름) */
    fun koreanVoices(ctx: Context): List<String> {
        val ready = CountDownLatch(1)
        var ok = false
        val tts = TextToSpeech(ctx.applicationContext) { st -> ok = st == TextToSpeech.SUCCESS; ready.countDown() }
        return try {
            if (!ready.await(10, TimeUnit.SECONDS) || !ok) emptyList()
            else (tts.voices ?: emptySet())
                .filter { it.locale.language == "ko" && !it.isNetworkConnectionRequired }
                .map { it.name }.sorted()
        } catch (_: Throwable) { emptyList() } finally { runCatching { tts.shutdown() } }
    }

    /** 홈어시스턴트에서 만드는 목소리 (voice 가 "ha:" 로 시작). 이름표, voice 값 */
    val haVoices = listOf(
        "Edge 선히 (여자, 추천)" to "ha:edge:ko-KR-SunHiNeural",
        "Edge 인준 (남자)" to "ha:edge:ko-KR-InJoonNeural",
        "Edge 현수 (남자)" to "ha:edge:ko-KR-HyunsuMultilingualNeural",
        "구글 번역 (홈어시스턴트)" to "ha:google",
    )

    /** onEnd(null) = 다 말함, onEnd("…") = 문제 (UI 스레드 아님) */
    fun speak(ctx: Context, text: String, style: Style, prefs: Prefs, host: String, port: Int, onEnd: (String?) -> Unit) =
        run(host, port, onEnd) {
            if (style.voice.startsWith("ha:")) haSynth(ctx.applicationContext, text, style, prefs)
            else synth(ctx.applicationContext, text, style)
        }

    /** 음악 파일 (폰에 있는 mp3·m4a 등) 을 앞에서부터 maxSec 초만 틀기 */
    fun playFile(ctx: Context, uri: android.net.Uri, maxSec: Int, host: String, port: Int, onEnd: (String?) -> Unit) =
        run(host, port, onEnd) { decode(ctx.applicationContext, uri, maxSec) }

    private fun run(host: String, port: Int, onEnd: (String?) -> Unit, make: () -> ShortArray) {
        if (busy) return
        busy = true
        stopped = false
        Thread {
            var err: String? = null
            try {
                val pcm = make()
                if (!stopped) send(pcm, host, port)
            } catch (t: Throwable) {
                if (!stopped) err = t.message ?: t.javaClass.simpleName
            } finally {
                busy = false
                sock = null
            }
            onEnd(err)
        }.start()
    }

    @Volatile private var stopped = false

    fun stop() { stopped = true; runCatching { sock?.close() } }

    // ── 음악 파일 → 카메라 소리 ──

    private fun decode(ctx: Context, uri: android.net.Uri, maxSec: Int, fadeOut: Boolean = true): ShortArray {
        val ex = android.media.MediaExtractor()
        var codec: android.media.MediaCodec? = null
        try {
            ex.setDataSource(ctx, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("소리가 들어 있는 파일이 아니에요")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            var rate = fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
            val c = android.media.MediaCodec.createDecoderByType(fmt.getString(android.media.MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            var frames = 0L
            val info = android.media.MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            val monoList = ArrayList<FloatArray>()      // 모노로 합친 소리 (원래 빠르기)
            var isFloat = false
            var outBufs = 0
            var rawPeak = 0f
            val mime = fmt.getString(android.media.MediaFormat.KEY_MIME)
            val trackRate = rate; val trackCh = ch
            while (!outDone && !stopped) {
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime > maxSec * 1_000_000L) {
                            c.queueInputBuffer(i, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    readOutFmt(c.outputFormat).let { (r, cc, fl) -> rate = r; ch = cc; isFloat = fl }
                } else if (o >= 0) {
                    outBufs++
                    // 출력 형식은 버퍼마다 다시 확인 (형식 바뀜 알림이 안 오는 폰도 있음)
                    if (outBufs == 1) readOutFmt(c.getOutputFormat(o)).let { (r, cc, fl) -> rate = r; ch = cc; isFloat = fl }
                    val b = c.getOutputBuffer(o)!!.duplicate().order(java.nio.ByteOrder.nativeOrder())
                    b.limit(info.offset + info.size); b.position(info.offset)
                    val f: FloatArray
                    if (isFloat) {
                        val fb = b.asFloatBuffer()
                        val n = fb.remaining() / ch
                        f = FloatArray(n) { k -> var s = 0f; for (j in 0 until ch) s += fb.get(k * ch + j); s * 32767f / ch }
                    } else {
                        val sb = b.asShortBuffer()
                        val n = sb.remaining() / ch
                        f = FloatArray(n) { k -> var s = 0; for (j in 0 until ch) s += sb.get(k * ch + j); s.toFloat() / ch }
                    }
                    for (v in f) { val a = abs(v); if (a > rawPeak) rawPeak = a }
                    monoList.add(f); frames += f.size
                    c.releaseOutputBuffer(o, false)
                    if ((info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    if (frames > (maxSec + 1L) * rate) outDone = true
                }
            }
            lastStats = "song $mime track ${trackRate}Hz/${trackCh}ch out ${rate}Hz/${ch}ch float=$isFloat " +
                "codec=${runCatching { c.name }.getOrDefault("?")} bufs=$outBufs frames=$frames rawPeak=${rawPeak.toInt()}"
            if (stopped) return ShortArray(0)
            if (frames == 0L) throw IllegalStateException("파일을 풀지 못했어요 ($mime)")
            if (rawPeak < 1f) throw IllegalStateException("파일을 풀었는데 소리가 비어 있어요 ($mime)")
            val src = FloatArray(minOf(frames, maxSec.toLong() * rate).toInt())
            var p = 0
            for (f in monoList) {
                if (p >= src.size) break
                if (f.isEmpty()) continue               // 빈 조각 (디코더가 처음에 자주 냄) 은 건너뜀
                val n = minOf(f.size, src.size - p)
                System.arraycopy(f, 0, src, p, n); p += n
            }
            // 진단: 원본 1초마다의 소리 크기 (RMS)
            val secs = StringBuilder(" srcRms=")
            run {
                var k = 0
                while (k < src.size) {
                    val e = minOf(src.size, k + rate); var s = 0.0
                    for (j in k until e) s += src[j].toDouble() * src[j]
                    secs.append(Math.sqrt(s / (e - k)).toInt()).append(',')
                    k = e
                }
            }
            val out = toCam(src, rate)
            // 끝은 1초 동안 서서히 줄여서 뚝 끊기지 않게
            val fade = if (fadeOut) minOf(out.size, RATE) else 0
            for (k in 0 until fade) { val i = out.size - fade + k; out[i] = (out[i] * (fade - k) / fade).toShort() }
            var op = 0; var nz = 0
            for (v in out) { val a = abs(v.toInt()); if (a > op) op = a; if (a > 16) nz++ }
            lastStats += "$secs outN=${out.size} outPeak=$op outLoud=$nz"
            return out
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { ex.release() }
        }
    }

    /** 음악 파일을 마지막으로 풀었을 때의 수치 (문제 찾기용, 카메라 기록으로 보냄) */
    @Volatile var lastStats = ""
        private set

    /** 디코더 출력 형식: 빠르기, 채널 수, float 인지 */
    private fun readOutFmt(f: android.media.MediaFormat): Triple<Int, Int, Boolean> {
        val r = f.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
        val c = maxOf(1, f.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT))
        val fl = android.os.Build.VERSION.SDK_INT >= 24 && f.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) &&
            f.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
        return Triple(r, c, fl)
    }

    /** 원래 빠르기 모노 → 카메라 빠르기 (RATE), 소리 크기를 꽉 차게.
     *  창 씌운 sinc 로 다시 뽑음: 카메라가 못 내는 높은 소리는 걸러서 거칠게 섞이지 않게 */
    private fun toCam(src: FloatArray, rate: Int): ShortArray {
        val n = src.size
        val ratio = rate.toDouble() / RATE              // 원본 몇 칸이 출력 한 칸인지
        val m = (n / ratio).toInt()
        val fc = 0.9 / maxOf(1.0, ratio)                // 자르는 곳 (원본 나이퀴스트 기준)
        val half = (12 * maxOf(1.0, ratio)).toInt()     // 양쪽 탭 수
        // 필터 모양을 미리 표로 (1/256 칸 간격): 탭마다 sin·cos 를 계산하면 긴 곡에서 느림
        val steps = 256
        val span = half + 1
        val table = FloatArray(2 * span * steps + 1) { j ->
            val x = j.toDouble() / steps - span
            val sinc = if (abs(x) < 1e-9) 1.0 else Math.sin(Math.PI * fc * x) / (Math.PI * fc * x)
            (sinc * (0.5 + 0.5 * Math.cos(Math.PI * x / span))).toFloat()
        }
        val dst = FloatArray(m)
        var peak = 1f
        for (i in 0 until m) {
            val t = i * ratio
            val c = t.toInt()
            var s = 0f; var ws = 0f
            for (k in maxOf(0, c - half + 1)..minOf(n - 1, c + half)) {
                val h = table[((k - t + span) * steps + 0.5).toInt().coerceIn(0, table.size - 1)]
                s += src[k] * h; ws += h
            }
            val v = if (ws != 0f) s / ws else 0f
            dst[i] = v
            if (abs(v) > peak) peak = abs(v)
        }
        val g = 29000f / peak
        return ShortArray(m) { (dst[it] * g).toInt().coerceIn(-32768, 32767).toShort() }
    }

    // ── 글 → 홈어시스턴트 음성 (Edge·구글) → 카메라 소리 ──

    private val http by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    /** HA 에 음성 파일을 만들게 하고 (api/tts_get_url) 받아서 푼 뒤 카메라 빠르기로 */
    private fun haSynth(ctx: Context, text: String, style: Style, prefs: Prefs): ShortArray {
        if (prefs.haToken.isEmpty()) throw IllegalStateException("설정에서 홈어시스턴트 토큰을 먼저 넣어 주세요")
        val base = Remote.haBase(prefs)
        fun req(path: String) = okhttp3.Request.Builder().url(base + path).header("Authorization", "Bearer ${prefs.haToken}")
        val parts = style.voice.split(":")              // ha:edge:목소리 / ha:google
        val kind = parts.getOrElse(1) { "" }
        // 어떤 tts 엔티티인지 찾기
        val states = http.newCall(req("/api/states").build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("홈어시스턴트에 연결하지 못했어요 (${r.code})")
            org.json.JSONArray(r.body!!.string())
        }
        var engine = ""
        for (i in 0 until states.length()) {
            val id = states.getJSONObject(i).optString("entity_id")
            if (id.startsWith("tts.") && id.contains(if (kind == "edge") "edge" else "google")) { engine = id; break }
        }
        if (engine.isEmpty()) throw IllegalStateException(
            if (kind == "edge") "홈어시스턴트에 Edge TTS 가 아직 없어요 (HACS 에서 Edge TTS 설치)" else "홈어시스턴트에 구글 번역 음성이 없어요")
        fun ask(withProsody: Boolean): okhttp3.Response {
            val body = org.json.JSONObject().put("engine_id", engine).put("message", text)
            if (kind == "edge") {
                val o = org.json.JSONObject().put("voice", parts.getOrElse(2) { "ko-KR-SunHiNeural" })
                if (withProsody) {
                    val r = style.rate - 100; val p = (style.pitch - 100) / 2
                    o.put("rate", (if (r >= 0) "+" else "") + "$r%").put("pitch", (if (p >= 0) "+" else "") + "${p}Hz")
                }
                body.put("options", o)
            } else body.put("language", "ko")
            return http.newCall(req("/api/tts_get_url")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()).execute()
        }
        var resp = ask(true)
        if (resp.code == 400 && kind == "edge") { resp.close(); resp = ask(false) }   // 속도·높낮이를 모르는 판
        val path = resp.use { r ->
            val s = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("홈어시스턴트가 음성을 못 만들었어요 (${r.code} ${s.take(120)})")
            val j = org.json.JSONObject(s)
            j.optString("path").ifEmpty { runCatching { java.net.URI(j.getString("url")).rawPath }.getOrDefault("") }
        }
        if (path.isEmpty()) throw IllegalStateException("홈어시스턴트 답에 음성 주소가 없어요")
        val f = File(ctx.cacheDir, "say_ha.mp3").apply { delete() }
        http.newCall(req(path).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("음성 파일을 받지 못했어요 (${r.code})")
            f.outputStream().use { o -> r.body!!.byteStream().copyTo(o) }
        }
        try {
            return decode(ctx, android.net.Uri.fromFile(f), 120, fadeOut = false)
        } finally { f.delete() }
    }

    // ── 글 → 카메라 소리 ──

    private fun synth(ctx: Context, text: String, style: Style): ShortArray {
        val ready = CountDownLatch(1)
        var initOk = false
        val tts = TextToSpeech(ctx) { st -> initOk = st == TextToSpeech.SUCCESS; ready.countDown() }
        try {
            if (!ready.await(10, TimeUnit.SECONDS) || !initOk) throw IllegalStateException("폰의 음성 합성을 열 수 없어요")
            val lang = tts.setLanguage(Locale.KOREAN)
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED)
                throw IllegalStateException("폰에 한국어 음성이 없어요 (설정 → 텍스트 음성 변환에서 받기)")
            if (style.voice.isNotEmpty())
                tts.voices?.firstOrNull { it.name == style.voice }?.let { tts.voice = it }
            tts.setSpeechRate(style.rate / 100f)
            tts.setPitch(style.pitch / 100f)
            val out = File(ctx.cacheDir, "say.wav").apply { delete() }
            val done = CountDownLatch(1)
            var ok = false
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { ok = true; done.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { done.countDown() }
                override fun onError(id: String?, code: Int) { done.countDown() }
            })
            if (tts.synthesizeToFile(text, Bundle(), out, "say") != TextToSpeech.SUCCESS)
                throw IllegalStateException("음성을 만들지 못했어요")
            if (!done.await(30, TimeUnit.SECONDS) || !ok || !out.exists())
                throw IllegalStateException("음성을 만들지 못했어요")
            return readWav(out.readBytes()).also { out.delete() }
        } finally {
            runCatching { tts.shutdown() }
        }
    }

    /** WAV (16비트 PCM) → 카메라 빠르기 모노, 소리 크기를 꽉 차게 */
    private fun readWav(b: ByteArray): ShortArray {
        fun u16(o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") throw IllegalStateException("음성 파일 형식이 달라요")
        var rate = 0; var ch = 1; var bits = 16
        var dataOff = -1; var dataLen = 0
        var p = 12
        while (p + 8 <= b.size) {
            val id = String(b, p, 4)
            var len = u32(p + 4)
            if (id == "fmt ") { ch = u16(p + 10); rate = u32(p + 12).toInt(); bits = u16(p + 22) }
            if (id == "data") {
                dataOff = p + 8
                if (len <= 0 || dataOff + len > b.size) len = (b.size - dataOff).toLong()   // 크기가 안 적힌 파일
                dataLen = len.toInt()
                break
            }
            p += 8 + len.toInt() + (len.toInt() and 1)
        }
        if (dataOff < 0 || rate <= 0 || bits != 16 || ch < 1) throw IllegalStateException("음성 파일 형식이 달라요")
        val n = dataLen / (2 * ch)
        val src = FloatArray(n) { i ->
            var s = 0
            for (c in 0 until ch) s += u16(dataOff + (i * ch + c) * 2).toShort().toInt()
            s.toFloat() / ch
        }
        return toCam(src, rate)
    }

    // ── 카메라로 보내기 ──

    private fun send(voice: ShortArray, host: String, port: Int) {
        // 끝에 조용한 0.8초: talkd 는 몇 덩어리가 모여야 틀기 시작하므로, 짧은 말("네")도 나오게
        val pcm = voice.copyOf(voice.size + RATE * 8 / 10)
        val s = Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), 4000)
        }
        sock = s
        try {
            // 카메라 마이크 소리가 같은 연결로 돌아옴: 받아서 버림 (안 받으면 카메라 쪽이 막힐 수 있음)
            val input = s.getInputStream()
            Thread { runCatching { val b = ByteArray(4096); while (input.read(b) >= 0) {} } }.start()
            val out = s.getOutputStream()
            out.write("P16K".toByteArray())          // 16 kHz 로 보낸다는 표시 (talkd)
            val buf = ByteArray(CHUNK * 2)
            val t0 = System.currentTimeMillis()
            var i = 0
            while (i < pcm.size && !stopped) {
                val n = minOf(CHUNK, pcm.size - i)
                for (k in 0 until n) {
                    val v = pcm[i + k].toInt()
                    buf[2 * k] = v.toByte(); buf[2 * k + 1] = (v shr 8).toByte()
                }
                out.write(buf, 0, n * 2)
                i += n
                // 실제 시간보다 LEAD_MS 이상 앞서지 않게
                val due = t0 + i * 1000L / RATE - LEAD_MS
                val wait = due - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
            }
            out.flush()
            lastStats += " sent=$i/${pcm.size} in ${System.currentTimeMillis() - t0} ms stopped=$stopped"
            Thread.sleep(LEAD_MS + 600)        // 마지막 말이 다 나올 때까지
        } finally {
            runCatching { s.close() }
        }
    }
}
