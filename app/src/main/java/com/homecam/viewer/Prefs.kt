package com.homecam.viewer

import android.content.Context

/** 앱 설정 (카메라 주소, 조종 옵션 등). 기본값은 스펙 문서 기준. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("homecam", Context.MODE_PRIVATE)

    var host: String
        get() = sp.getString("host", "192.168.50.37")!!
        set(v) = sp.edit().putString("host", v.trim()).apply()

    var rtspPort: Int
        get() = sp.getInt("rtspPort", 8554)
        set(v) = sp.edit().putInt("rtspPort", v).apply()

    var ptzPort: Int
        get() = sp.getInt("ptzPort", 8081)
        set(v) = sp.edit().putInt("ptzPort", v).apply()

    /** 한 번 누를 때 움직일 양 */
    var steps: Int
        get() = sp.getInt("steps", 5)
        set(v) = sp.edit().putInt("steps", v.coerceIn(1, 50)).apply()

    /** 영상 버퍼(ms). 낮을수록 지연이 짧고, 끊기면 300~500으로 */
    var cachingMs: Int
        get() = sp.getInt("cachingMs", 150)
        set(v) = sp.edit().putInt("cachingMs", v.coerceIn(0, 5000)).apply()

    var invertPan: Boolean
        get() = sp.getBoolean("invertPan", false)
        set(v) = sp.edit().putBoolean("invertPan", v).apply()

    var invertTilt: Boolean
        get() = sp.getBoolean("invertTilt", false)
        set(v) = sp.edit().putBoolean("invertTilt", v).apply()

    /** true = UDP로 받기 (지연 짧음, 와이파이 약하면 화면 깨짐), false = TCP (안정적) */
    var useUdp: Boolean
        get() = sp.getBoolean("useUdp", false)
        set(v) = sp.edit().putBoolean("useUdp", v).apply()

    /** true = mainstream(고화질), false = substream(저지연) */
    var useMain: Boolean
        get() = sp.getBoolean("useMain", false)
        set(v) = sp.edit().putBoolean("useMain", v).apply()

    /** true = 카메라 마이크 소리 재생, false = 소리 끔 (영상만) */
    var soundOn: Boolean
        get() = sp.getBoolean("soundOn", true)
        set(v) = sp.edit().putBoolean("soundOn", v).apply()

    fun rtspUrl(): String =
        "rtsp://$host:$rtspPort/" + if (useMain) "mainstream" else "substream"

    fun ptzUrl(dir: String, steps: Int): String =
        "http://$host:$ptzPort/cgi-bin/ptz.cgi?dir=$dir&steps=$steps"

    /** 녹화 설정/상태 (카메라 rec.cgi). query 예: "mode=sd", 빈 값이면 상태만 */
    fun recUrl(query: String = ""): String =
        "http://$host:$ptzPort/cgi-bin/rec.cgi" + if (query.isEmpty()) "" else "?$query"
}
