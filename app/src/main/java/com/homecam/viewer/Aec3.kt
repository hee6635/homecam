package com.homecam.viewer

/**
 * WebRTC AEC3 (영상통화 앱들이 쓰는 메아리 제거). aec3/ 에서 CI 가 libhcaec.so 로 만듦 (64비트 폰만).
 * 10 ms 단위: render(카메라 스피커가 낸 내 목소리) 를 먼저, 그다음 capture(카메라 마이크) 를 넣으면
 * capture 에서 내 목소리를 뺀 걸 돌려줌.
 */
object Aec3 {
    val ok: Boolean = runCatching { System.loadLibrary("hcaec"); true }.getOrDefault(false)

    external fun create(rate: Int): Long
    external fun render(h: Long, s: ShortArray)
    external fun capture(h: Long, s: ShortArray)
    /** 메아리를 얼마나 줄였는지 (dB, AEC3 가 직접 잰 값, 모르면 -1) */
    external fun erle(h: Long): Double
    external fun delayMs(h: Long): Int
    external fun destroy(h: Long)
}
