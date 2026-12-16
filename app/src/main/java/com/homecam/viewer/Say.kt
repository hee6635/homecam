package com.homecam.viewer

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * ?뚯꽦 諛⑹넚 (TTS): ?곗쓽 ?뚯꽦 ?⑹꽦?쇰줈 湲???뚮━濡?留뚮뱾??移대찓???ㅽ뵾而ㅻ줈 ???以?
 *
 * ?묐갑????붿? 媛숈? 移대찓??talkd (?ы듃 8556) 濡?蹂대깂. 癒몃━留?"P16K" ?ㅼ쓬??16鍮꾪듃 PCM,
 * 16 kHz, 紐⑤끂 (移대찓???ㅽ뵾而ㅺ? 16 kHz, camera/ao16.md) 瑜??ㅼ젣 ?쒓컙??留욎떠 議곌툑??蹂대깂.
 */
object Say {
    private const val RATE = 16000
    private const val CHUNK = 640               // 40 ms
    private const val LEAD_MS = 160L            // ?대쭔?쇱? 誘몃━ 蹂대궡 ??(?딄? 諛⑹?)

    @Volatile var busy = false
        private set
    @Volatile private var sock: Socket? = null

    /** 紐⑹냼由??ㅼ젙: voice = ???뚯꽦 ?대쫫 ("" = 湲곕낯), rate쨌pitch = ?쇱꽱??(100 = 蹂댄넻) */
    data class Style(val voice: String, val rate: Int, val pitch: Int)

    /** ?곗뿉 ?덈뒗 ?쒓뎅??紐⑹냼由??대쫫??(UI ?ㅻ젅???꾨떂?먯꽌 遺由? */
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

    /** onEnd(null) = ??留먰븿, onEnd("??) = 臾몄젣 (UI ?ㅻ젅???꾨떂) */
    fun speak(ctx: Context, text: String, style: Style, host: String, port: Int, onEnd: (String?) -> Unit) =
        run(host, port, onEnd) { synth(ctx.applicationContext, text, style) }

    /** ?뚯븙 ?뚯씪 (?곗뿉 ?덈뒗 mp3쨌m4a ?? ???욎뿉?쒕???maxSec 珥덈쭔 ?湲?*/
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

    // ?? ?뚯븙 ?뚯씪 ??8 kHz ?뚮━ ??

    private fun decode(ctx: Context, uri: android.net.Uri, maxSec: Int): ShortArray {
        val ex = android.media.MediaExtractor()
        var codec: android.media.MediaCodec? = null
        try {
            ex.setDataSource(ctx, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("?뚮━媛 ?ㅼ뼱 ?덈뒗 ?뚯씪???꾨땲?먯슂")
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
            val monoList = ArrayList<FloatArray>()      // 紐⑤끂濡??⑹튇 ?뚮━ (?먮옒 鍮좊Ⅴ湲?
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
                    // 異쒕젰 ?뺤떇? 踰꾪띁留덈떎 ?ㅼ떆 ?뺤씤 (?뺤떇 諛붾??뚮┝?????ㅻ뒗 ?곕룄 ?덉쓬)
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
            if (frames == 0L) throw IllegalStateException("?뚯씪???吏 紐삵뻽?댁슂 ($mime)")
            if (rawPeak < 1f) throw IllegalStateException("?뚯씪????덈뒗???뚮━媛 鍮꾩뼱 ?덉뼱??($mime)")
            val src = FloatArray(minOf(frames, maxSec.toLong() * rate).toInt())
            var p = 0
            for (f in monoList) {
                if (p >= src.size) break
                if (f.isEmpty()) continue               // 鍮?議곌컖 (?붿퐫?붽? 泥섏쓬???먯＜ ?? ? 嫄대꼫?
                val n = minOf(f.size, src.size - p)
                System.arraycopy(f, 0, src, p, n); p += n
            }
            // 吏꾨떒: ?먮낯 1珥덈쭏?ㅼ쓽 ?뚮━ ?ш린 (RMS)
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
            // ?앹? 1珥??숈븞 ?쒖꽌??以꾩뿬?????딄린吏 ?딄쾶
            val fade = minOf(out.size, RATE)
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

    /** ?뚯븙 ?뚯씪??留덉?留됱쑝濡???덉쓣 ?뚯쓽 ?섏튂 (臾몄젣 李얘린?? 移대찓??湲곕줉?쇰줈 蹂대깂) */
    @Volatile var lastStats = ""
        private set

    /** ?붿퐫??異쒕젰 ?뺤떇: 鍮좊Ⅴ湲? 梨꾨꼸 ?? float ?몄? */
    private fun readOutFmt(f: android.media.MediaFormat): Triple<Int, Int, Boolean> {
        val r = f.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE)
        val c = maxOf(1, f.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT))
        val fl = android.os.Build.VERSION.SDK_INT >= 24 && f.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING) &&
            f.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
        return Triple(r, c, fl)
    }

    /** ?먮옒 鍮좊Ⅴ湲?紐⑤끂 ??移대찓??鍮좊Ⅴ湲?(RATE), ?뚮━ ?ш린瑜?苑?李④쾶.
     *  李??뚯슫 sinc 濡??ㅼ떆 戮묒쓬: 移대찓?쇨? 紐??대뒗 ?믪? ?뚮━??嫄몃윭??嫄곗튌寃??욎씠吏 ?딄쾶 */
    private fun toCam(src: FloatArray, rate: Int): ShortArray {
        val n = src.size
        val ratio = rate.toDouble() / RATE              // ?먮낯 紐?移몄씠 異쒕젰 ??移몄씤吏
        val m = (n / ratio).toInt()
        val fc = 0.9 / maxOf(1.0, ratio)                // ?먮Ⅴ??怨?(?먮낯 ?섏씠?댁뒪??湲곗?)
        val half = (12 * maxOf(1.0, ratio)).toInt()     // ?묒そ ????        // ?꾪꽣 紐⑥뼇??誘몃━ ?쒕줈 (1/256 移?媛꾧꺽): ??쭏??sin쨌cos 瑜?怨꾩궛?섎㈃ 湲?怨≪뿉???먮┝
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

    // ?? 湲 ??8 kHz ?뚮━ ??

    private fun synth(ctx: Context, text: String, style: Style): ShortArray {
        val ready = CountDownLatch(1)
        var initOk = false
        val tts = TextToSpeech(ctx) { st -> initOk = st == TextToSpeech.SUCCESS; ready.countDown() }
        try {
            if (!ready.await(10, TimeUnit.SECONDS) || !initOk) throw IllegalStateException("?곗쓽 ?뚯꽦 ?⑹꽦???????놁뼱??)
            val lang = tts.setLanguage(Locale.KOREAN)
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED)
                throw IllegalStateException("?곗뿉 ?쒓뎅???뚯꽦???놁뼱??(?ㅼ젙 ???띿뒪???뚯꽦 蹂?섏뿉??諛쏄린)")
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
                throw IllegalStateException("?뚯꽦??留뚮뱾吏 紐삵뻽?댁슂")
            if (!done.await(30, TimeUnit.SECONDS) || !ok || !out.exists())
                throw IllegalStateException("?뚯꽦??留뚮뱾吏 紐삵뻽?댁슂")
            return readWav(out.readBytes()).also { out.delete() }
        } finally {
            runCatching { tts.shutdown() }
        }
    }

    /** WAV (16鍮꾪듃 PCM) ??8 kHz 紐⑤끂, ?뚮━ ?ш린瑜?苑?李④쾶 */
    private fun readWav(b: ByteArray): ShortArray {
        fun u16(o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = u16(o).toLong() or (u16(o + 2).toLong() shl 16)
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") throw IllegalStateException("?뚯꽦 ?뚯씪 ?뺤떇???щ씪??)
        var rate = 0; var ch = 1; var bits = 16
        var dataOff = -1; var dataLen = 0
        var p = 12
        while (p + 8 <= b.size) {
            val id = String(b, p, 4)
            var len = u32(p + 4)
            if (id == "fmt ") { ch = u16(p + 10); rate = u32(p + 12).toInt(); bits = u16(p + 22) }
            if (id == "data") {
                dataOff = p + 8
                if (len <= 0 || dataOff + len > b.size) len = (b.size - dataOff).toLong()   // ?ш린媛 ???곹엺 ?뚯씪
                dataLen = len.toInt()
                break
            }
            p += 8 + len.toInt() + (len.toInt() and 1)
        }
        if (dataOff < 0 || rate <= 0 || bits != 16 || ch < 1) throw IllegalStateException("?뚯꽦 ?뚯씪 ?뺤떇???щ씪??)
        val n = dataLen / (2 * ch)
        val src = FloatArray(n) { i ->
            var s = 0
            for (c in 0 until ch) s += u16(dataOff + (i * ch + c) * 2).toShort().toInt()
            s.toFloat() / ch
        }
        return toCam(src, rate)
    }

    // ?? 移대찓?쇰줈 蹂대궡湲???

    private fun send(voice: ShortArray, host: String, port: Int) {
        // ?앹뿉 議곗슜??0.8珥? talkd ??紐??⑹뼱由ш? 紐⑥뿬???湲??쒖옉?섎?濡? 吏㏃? 留?"??)???섏삤寃?        val pcm = voice.copyOf(voice.size + RATE * 8 / 10)
        val s = Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(host, port), 4000)
        }
        sock = s
        try {
            // 移대찓??留덉씠???뚮━媛 媛숈? ?곌껐濡??뚯븘?? 諛쏆븘??踰꾨┝ (??諛쏆쑝硫?移대찓??履쎌씠 留됲옄 ???덉쓬)
            val input = s.getInputStream()
            Thread { runCatching { val b = ByteArray(4096); while (input.read(b) >= 0) {} } }.start()
            val out = s.getOutputStream()
            out.write("P16K".toByteArray())          // 16 kHz 濡?蹂대궦?ㅻ뒗 ?쒖떆 (talkd)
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
                // ?ㅼ젣 ?쒓컙蹂대떎 LEAD_MS ?댁긽 ?욎꽌吏 ?딄쾶
                val due = t0 + i * 1000L / RATE - LEAD_MS
                val wait = due - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
            }
            out.flush()
            lastStats += " sent=$i/${pcm.size} in ${System.currentTimeMillis() - t0} ms stopped=$stopped"
            Thread.sleep(LEAD_MS + 600)        // 留덉?留?留먯씠 ???섏삱 ?뚭퉴吏
        } finally {
            runCatching { s.close() }
        }
    }
}
