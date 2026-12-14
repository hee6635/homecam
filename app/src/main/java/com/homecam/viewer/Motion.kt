package com.homecam.viewer

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 카메라 움직임 기록 (camrtsp 가 영상 데이터량으로 재고 motion.cgi 로 줌).
 * level: 50 = 평소, 100 = 평소의 두 배쯤 바쁨. 네트워크를 쓰니 백그라운드에서.
 */
object Motion {
    const val BIN_SEC = 10

    /** 민감도 → 문턱값 */
    val SENS = listOf("낮음" to 150, "보통" to 100, "높음" to 75)

    class Event(val start: Long, val end: Long, val peak: Int)

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun get(url: String): ByteArray? = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (r.isSuccessful) r.body?.bytes() else null
        }
    }.getOrNull()

    fun status(prefs: Prefs, query: String = ""): JSONObject? =
        get(prefs.motionUrl(query))?.let { runCatching { JSONObject(String(it)) }.getOrNull() }

    /** 최근 10분, 1초에 하나 */
    fun live(prefs: Prefs): ByteArray? = get(prefs.motionUrl("live"))

    /** 그날 10초 칸 8640개 (없으면 null) */
    fun day(prefs: Prefs, day: String): ByteArray? =
        get(prefs.motionUrl("act=$day"))?.takeIf { it.size >= 8640 }

    fun events(prefs: Prefs, day: String): List<Event> {
        val t = get(prefs.motionUrl("ev=$day"))?.let { String(it) } ?: return emptyList()
        return t.lines().mapNotNull { l ->
            val p = l.trim().split(" ")
            if (p.size < 3) null else {
                val s = p[0].toLongOrNull(); val e = p[1].toLongOrNull(); val k = p[2].toIntOrNull()
                if (s == null || e == null || k == null) null else Event(s, e, k)
            }
        }
    }
}
