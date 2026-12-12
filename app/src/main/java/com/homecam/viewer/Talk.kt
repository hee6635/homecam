package com.homecam.viewer

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 양방향 대화: 버튼을 누르는 동안 폰 마이크 소리를 카메라 talkd 로 보냄
 * (16비트 PCM, 8 kHz, 모노, 그대로). 카메라 스피커에 맞게 바꾸는 일은 카메라 쪽
 * (/mnt/data/etc/talk.conf)에서 하므로, 소리를 고칠 때 앱 업데이트가 필요 없음.
 */
object Talk {
    @Volatile private var running = false
    private var thread: Thread? = null

    val active get() = running

    /** onEnd(null) = 잘 끝남, onEnd("…") = 문제 (UI 스레드 아님) */
    @SuppressLint("MissingPermission")
    fun start(host: String, port: Int, onEnd: (String?) -> Unit) {
        if (running) return
        running = true
        thread = Thread {
            var err: String? = null
            var rec: AudioRecord? = null
            var sock: Socket? = null
            try {
                val rate = 8000
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200) * 2)
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("마이크를 열 수 없어요")
                sock = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(host, port), 3000)
                }
                val out = sock.getOutputStream()
                val buf = ShortArray(320)            // 40 ms
                val bytes = ByteArray(640)
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        bytes[2 * i] = (v and 0xff).toByte()
                        bytes[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                    }
                    out.write(bytes, 0, 2 * n)
                }
                out.flush()
            } catch (t: Throwable) {
                err = t.message ?: t.javaClass.simpleName
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { sock?.close() }
                running = false
            }
            onEnd(err)
        }.apply { start() }
    }

    fun stop() {
        running = false
    }
}
