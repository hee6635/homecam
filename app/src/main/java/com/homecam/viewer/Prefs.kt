package com.homecam.viewer

import android.content.Context

/** 앱 설정 (카메라 주소, 조종 옵션 등). 기본값은 스펙 문서 기준. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("homecam", Context.MODE_PRIVATE)

    var host: String
        get() = sp.getString("host", "192.168.50.37")!!
        set(v) = sp.edit().putString("host", v.trim()).apply()

    /** 화면 맨 위에 보이는 카메라 이름 */
    var camName: String
        get() = sp.getString("camName", "우리집 거실")!!
        set(v) = sp.edit().putString("camName", v.trim()).apply()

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

    /** 카메라 화질 단계 (0~3, 카메라 cam.cgi "vq"), 버튼 글자용으로 마지막에 본 값 */
    var camVq: Int
        get() = sp.getInt("camVq", 0)
        set(v) = sp.edit().putInt("camVq", v).apply()

    /** true = 카메라 마이크 소리 재생, false = 소리 끔 (영상만) */
    var soundOn: Boolean
        get() = sp.getBoolean("soundOn", true)
        set(v) = sp.edit().putBoolean("soundOn", v).apply()

    /** 음성 방송: 최근에 말한 문장 (줄바꿈으로 나눔, 최근 것이 위) */
    var sayRecent: List<String>
        get() = sp.getString("sayRecent", "")!!.split('\n').filter { it.isNotBlank() }
        set(v) = sp.edit().putString("sayRecent", v.take(6).joinToString("\n")).apply()

    /** 음성 방송 목소리 (폰 음성 이름, "" = 기본), 속도·높낮이 (100 = 보통) */
    var sayVoice: String
        get() = sp.getString("sayVoice", "")!!
        set(v) = sp.edit().putString("sayVoice", v).apply()
    var sayRate: Int
        get() = sp.getInt("sayRate", 85)
        set(v) = sp.edit().putInt("sayRate", v).apply()
    var sayPitch: Int
        get() = sp.getInt("sayPitch", 90)
        set(v) = sp.edit().putInt("sayPitch", v).apply()

    /** 노래 잠깐 틀기: 몇 초까지 (15 / 30 / 60) */
    /** 양방향 대화 메아리 제거: true = WebRTC AEC3 (시험), false = 기존 방식. 대화 버튼을 길게 눌러 바꿈 */
    var aec3: Boolean
        get() = sp.getBoolean("aec3", true)
        set(v) = sp.edit().putBoolean("aec3", v).apply()

    var sayClipSec: Int
        get() = sp.getInt("sayClipSec", 30)
        set(v) = sp.edit().putInt("sayClipSec", v).apply()

    /** 절전 모드: 실시간 화면에서도 폰 설정대로 화면이 꺼짐 (꺼지면 영상도 멈춤) */
    var powerSave: Boolean
        get() = sp.getBoolean("powerSave", false)
        set(v) = sp.edit().putBoolean("powerSave", v).apply()

    /** 밖에서 보기(Tailscale)를 켠 적 있음 = 로그인함 */
    var remoteOn: Boolean
        get() = sp.getBoolean("remoteOn", false)
        set(v) = sp.edit().putBoolean("remoteOn", v).apply()

    // 실제로 접속할 곳: 집에서는 카메라 그대로, 밖에서는 앱 안 Tailscale 중계 (Remote.kt)
    val linkHost: String get() = if (Remote.via) "127.0.0.1" else host
    val linkRtspPort: Int get() = if (Remote.via) Remote.rtspPort else rtspPort
    val linkPtzPort: Int get() = if (Remote.via) Remote.httpPort else ptzPort
    /** 양방향 대화 (카메라 talkd) */
    val linkTalkPort: Int get() = if (Remote.via) Remote.talkPort else TALK_PORT

    fun rtspUrl(): String =
        "rtsp://$linkHost:$linkRtspPort/" + if (useMain) "mainstream" else "substream"

    fun ptzUrl(dir: String, steps: Int): String =
        "http://$linkHost:$linkPtzPort/cgi-bin/ptz.cgi?dir=$dir&steps=$steps"

    fun recFileUrl(day: String, file: String): String = "http://$linkHost:$linkPtzPort/rec/$day/$file"

    /** 홈어시스턴트 주소, 예: http://192.168.50.10:8123 */
    var haUrl: String
        get() = sp.getString("haUrl", "")!!.ifEmpty { "http://192.168.50.243" }
        set(v) = sp.edit().putString("haUrl", v.trim().trimEnd('/')).apply()

    /** 홈어시스턴트 장기 액세스 토큰 (폰 안에만 저장) */
    var haToken: String
        get() = sp.getString("haToken", "")!!
        set(v) = sp.edit().putString("haToken", v.trim()).apply()

    var haEntity: String
        get() = sp.getString("haEntity", "camera.360_kamera")!!
        set(v) = sp.edit().putString("haEntity", v.trim()).apply()

    /** 홈어시스턴트 수동 녹화 한 번의 최대 길이(분). 중간에 멈출 수 있음 */
    var haRecMinutes: Int
        get() = sp.getInt("haRecMinutes", 10)
        set(v) = sp.edit().putInt("haRecMinutes", v.coerceIn(1, 60)).apply()

    /** 진행 중인 홈어시스턴트 녹화가 끝날 시각 (ms, 0 = 없음) */
    var haRecEndsAt: Long
        get() = sp.getLong("haRecEndsAt", 0)
        set(v) = sp.edit().putLong("haRecEndsAt", v).apply()

    /** 녹화 설정/상태 (카메라 rec.cgi). query 예: "mode=sd", 빈 값이면 상태만 */
    /** 카메라 위치/기본 위치/절전/LED (cam.cgi). 항상 상태 JSON 을 돌려줌 */
    fun camUrl(query: String = ""): String =
        "http://$linkHost:$linkPtzPort/cgi-bin/cam.cgi" + if (query.isEmpty()) "" else "?$query"

    fun recUrl(query: String = ""): String =
        "http://$linkHost:$linkPtzPort/cgi-bin/rec.cgi" + if (query.isEmpty()) "" else "?$query"

    /** 움직임 측정/설정 (카메라 motion.cgi) */
    /** 홈어시스턴트 기기 연결 (카메라 hamqtt 의 MQTT 로그인) */
    fun mqttUrl(): String = "http://$linkHost:$linkPtzPort/cgi-bin/mqtt.cgi"

    /** 음성 비서 기록/테스트 모드 (카메라 assist.cgi) */
    fun assistUrl(query: String = ""): String =
        "http://$linkHost:$linkPtzPort/cgi-bin/assist.cgi" + if (query.isEmpty()) "" else "?$query"

    fun motionUrl(query: String = ""): String =
        "http://$linkHost:$linkPtzPort/cgi-bin/motion.cgi" + if (query.isEmpty()) "" else "?$query"

    /** 움직임 녹화: 카메라가 부르는 HA 웹훅 이름 (처음 한 번 무작위로 만듦) */
    val motionHookId: String
        get() = sp.getString("motionHookId", null) ?: ("homecam_" + java.util.UUID.randomUUID().toString().replace("-", "").take(20))
            .also { sp.edit().putString("motionHookId", it).apply() }

    /** 움직임 알림을 보낼 HA 알림 서비스 (예: notify.mobile_app_xxx), 빈 값 = 알림 끔 */
    var motionNotify: String
        get() = sp.getString("motionNotify", "")!!
        set(v) = sp.edit().putString("motionNotify", v).apply()

    var motionAwayOnly: Boolean
        get() = sp.getBoolean("motionAwayOnly", false)
        set(v) = sp.edit().putBoolean("motionAwayOnly", v).apply()

    /** 홈어시스턴트 녹화를 며칠 뒤 지울지 (0 = 안 지움). 녹화영상 화면을 열 때 정리 */
    var keepDays: Int
        get() = sp.getInt("keepDays", 0)
        set(v) = sp.edit().putInt("keepDays", v).apply()
}

/** 카메라 talkd 포트 (폰 마이크 → 카메라 스피커) */
const val TALK_PORT = 8556
