package com.homecam.viewer

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 울림 제거: 카메라 마이크 소리에서, 카메라 스피커가 낸 내 목소리만 빼냄.
 *
 * - 앱은 보낸 내 목소리를 알고 있음 (reference). 카메라(talkd)는 마이크 소리 한 덩어리마다
 *   "그때 스피커가 틀던 내 목소리의 위치(샘플 번호)" 를 붙여 보냄. 그래서 네트워크 지연과 상관없이
 *   돌아온 소리와 보낸 소리를 정확히 맞출 수 있음.
 * - 스피커 → 방 → 마이크로 가는 소리의 모양을 NLMS 필터로 계속 배움 → 그만큼 빼냄.
 * - 남는 찌꺼기는 잔향 억제로 더 줄임 (내 목소리가 날 때만, 상대 목소리가 크면 줄이지 않음).
 * - 스피커까지 걸리는 시간(delay)은 처음 잠깐과 그 뒤 2초마다 저절로 다시 찾음.
 *
 * PC 에서 실제 카메라로 사람 목소리(음성합성)를 틀어 맞춘 값: 보통 크기 44 dB, 최대 크기(스피커
 * 찌그러짐) 36 dB 줄어듦. (8 kHz 때 값. 16 kHz 는 같은 시간 길이로 늘려 씀)
 */
class EchoCanceller(rate: Int = 8000) {
    /** 8 kHz 기준 몇 배인지 (16 kHz = 2). 샘플 수와 '샘플마다' 바뀌는 값들을 이걸로 맞춤 */
    private val sc = (rate / 8000).coerceAtLeast(1)
    /** 8 kHz 에서 샘플마다 a 로 줄던 것을, 같은 시간에 같은 만큼 줄게 */
    private fun per(a: Float) = 1f - (1f - a) / sc
    private val taps = 256 * sc     // 32 ms
    private val pre = 64 * sc       // 찾은 delay 보다 앞쪽 여유
    private val mu = 0.5f
    private val supK = 3f
    private val supMin = 0.015f
    private val erlK = 3f
    /** 배울 때만 쓰는 고음 강조 (사람 목소리는 저음에 몰려 있어 그냥 배우면 아주 느림) */
    private val pa = if (sc > 1) 0.95f else 0.9f
    private val a999 = per(0.999f); private val a99 = per(0.99f); private val a995 = per(0.995f)
    private val a98 = per(0.98f); private val up = 1f + 0.0002f / sc
    private val gDown = 0.05f / sc; private val gUp = 0.002f / sc

    /** 스피커가 talkd 가 붙인 위치보다 늦게 내는 만큼 (샘플). 3덩어리 쿠션 기준 8 kHz 약 2285 */
    @Volatile var delay = lastDelay * sc
        private set
    @Volatile var lastCorr = 0.0
        private set

    // 보낸 내 목소리 (앱 샘플 번호 = 보낸 순서)
    private val rb = 1 shl 16
    private val refBuf = ShortArray(rb)
    @Volatile private var refEnd = 0L

    /** 소켓에 실제로 쓴 내 목소리 (보낸 순서대로, 보낸 스레드에서) */
    fun addRef(s: ShortArray, n: Int) {
        val e = refEnd
        for (i in 0 until n) refBuf[((e + i) and (rb - 1).toLong()).toInt()] = s[i]
        refEnd = e + n
    }

    /** true: 빼지는 않고 delay 만 찾음 (AEC3 가 대신 뺄 때) */
    @Volatile var bypass = false

    /** 보낸 내 목소리의 pos 번째 샘플 (없으면 0) */
    fun refAt(pos: Long): Short {
        val end = refEnd
        return if (pos < 0 || pos >= end || end - pos >= rb) 0 else refBuf[(pos and (rb - 1).toLong()).toInt()]
    }

    private fun ref(i: Long, end: Long): Float =
        if (i < 0 || i >= end || end - i >= rb) 0f else refBuf[(i and (rb - 1).toLong()).toInt()].toFloat()

    private val w = FloatArray(taps)
    private var ey = 0f
    private var ee = 0f
    private var supGain = 1f
    private var dPrev = 0f
    private var rp = 0f              // 최근 가장 큰 내 목소리 (방 울림 길이만큼)
    private var ep = 0f
    private var erl = lastErl          // 내 목소리 대비 메아리 크기 (상대가 말해도 안 커지게 최소값 추적)

    // 통계
    var echoIn = 0.0; var echoOut = 0.0
        private set

    // delay 찾기용 기록
    private val hist = 48000 * sc
    private val hMic = FloatArray(hist)
    private val hPos = LongArray(hist)
    private var hN = 0L
    private var nextSearch = 4000L * sc
    private var searches = 0
    private var moves = 0
    private var cand = -1

    /** idx: 이 덩어리 첫 샘플 때 스피커가 틀던 내 목소리 위치 (-1: 없음). m 을 그 자리에서 고침 */
    fun process(idx: Long, m: ShortArray, n: Int) {
        val end = refEnd
        if (bypass) {
            for (j in 0 until n) if (idx >= 0) {
                val h = (hN % hist).toInt()
                hMic[h] = m[j].toFloat(); hPos[h] = idx + j; hN++
            }
            if (hN >= nextSearch) { nextSearch = hN + 16000L * sc; search(end) }
            return
        }
        for (j in 0 until n) {
            val pos = if (idx >= 0) idx + j else -1L
            val r =if (pos >= 0) pos - delay + pre else -1L       // 가장 최근 탭
            var y = 0f
            var xx = 1e3f
            if (r >= 0) for (k in 0 until taps) { val x = ref(r - k, end); y += w[k] * x; xx += x * x }
            val d = m[j].toFloat()
            val e = d - y
            if (r >= 0 && xx > 1e5f) {
                // 고음 강조한 신호로 배움 (같은 메아리 경로, 실제 목소리에서 훨씬 빨리 맞춰짐)
                var yw = 0f
                var xw2 = 1e3f
                for (k in 0 until taps) { val xw = ref(r - k, end) - pa * ref(r - k - 1, end); yw += w[k] * xw; xw2 += xw * xw }
                val g = mu * ((d - pa * dPrev) - yw) / xw2
                for (k in 0 until taps) w[k] += g * (ref(r - k, end) - pa * ref(r - k - 1, end))
            }
            dPrev = d
            // 남은 메아리 크기 추정: 필터 추정과, 스피커가 찌그러져도 맞는 '내 목소리 크기 × 비율' 중 큰 쪽
            var rmax = 0f
            if (r >= 0) { var k = 0; while (k < taps) { val x = ref(r - k, end); if (x * x > rmax) rmax = x * x; k += 8 } }
            rp = max(rmax, a999 * rp)
            ep = a99 * ep + (1f - a99) * e * e
            if (rp > 1e6f) { val ratio = ep / rp; erl = if (ratio < erl) a98 * erl + (1f - a98) * ratio else erl * up }
            val echoEst = max(y * y, erl * rp)
            ey = a995 * ey + (1f - a995) * echoEst
            ee = a995 * ee + (1f - a995) * e * e
            val want = max(supMin, min(ee / (ee + supK * ey + 1f), 1f - erlK * ey / (ee + 1f)))
            supGain += (want - supGain) * (if (want < supGain) gDown else gUp)
            val o = e * supGain
            m[j] = o.coerceIn(-32768f, 32767f).toInt().toShort()
            if (xx > 1e6f) { echoIn += (d * d).toDouble(); echoOut += (o * o).toDouble() }
            if (pos >= 0) {
                val h = (hN % hist).toInt()
                hMic[h] = d; hPos[h] = pos; hN++
            }
        }
        if (hN >= nextSearch) { nextSearch = hN + 16000L * sc; search(end) }
    }

    /** 내 목소리 크기 변화와 마이크 크기 변화가 가장 잘 맞는 delay 를 찾음 */
    private fun search(end: Long) {
        val nAll = min(hN, hist.toLong()).toInt()
        val b = 40 * sc                             // 5 ms 덩어리
        val nb = nAll / b
        if (nb < 50) return
        val start = hN - nAll
        val me = DoubleArray(nb)
        val p0 = LongArray(nb)
        for (k in 0 until nb) {
            var s = 0.0
            for (i in 0 until b) { val v = hMic[((start + k * b + i) % hist).toInt()].toDouble(); s += v * v }
            me[k] = sqrt(s / b); p0[k] = hPos[((start + k * b) % hist).toInt()]
        }
        val step = 4 * sc
        fun corrAt(d: Int): Double {
            var sxy = 0.0; var sxx = 0.0; var syy = 0.0; var sx = 0.0; var sy = 0.0
            for (k in 0 until nb) {
                var s = 0.0
                var i = 0
                while (i < b) { val v = ref(p0[k] - d + i, end).toDouble(); s += v * v; i += step }
                val re = sqrt(s / (b / step))
                sxy += re * me[k]; sxx += re * re; syy += me[k] * me[k]; sx += re; sy += me[k]
            }
            val cov = sxy - sx * sy / nb
            val vx = sxx - sx * sx / nb
            val vy = syy - sy * sy / nb
            return if (vx > 0 && vy > 0) cov / sqrt(vx * vy) else 0.0
        }
        var best = -1.0
        var bestD = delay
        var d = 800 * sc
        while (d <= 4400 * sc) {
            val c = corrAt(d)
            if (c > best) { best = c; bestD = d }
            d += b
        }
        lastCorr = best
        searches++
        // 한 번 애매하게(TV 소리 등) 다른 곳이 맞아 보였다고 옮기면 배운 걸 버리게 됨 (실제로 8.9 dB 로 떨어짐):
        // 처음 찾을 때, 지금 자리보다 확실히 나을 때, 또는 두 번 연달아 같은 곳일 때만 옮김
        val far = abs(bestD - delay) > 48 * sc
        if (!far) cand = -1
        val confirmed = cand >= 0 && abs(bestD - cand) <= 48 * sc
        if (best > 0.5 && far && !(searches == 1 || confirmed || best - corrAt(delay) > 0.2)) { cand = bestD; return }
        if (best > 0.5 && far) {
            cand = -1
            moves++
            // 같은 실제 지연을 가리키도록 필터를 옮겨 둠 (배운 걸 버리지 않게)
            val delta = bestD - delay
            val nw = FloatArray(taps)
            for (k in 0 until taps) { val k2 = k - delta; if (k2 in 0 until taps) nw[k2] = w[k] }
            nw.copyInto(w)
            delay = bestD
        }
    }

    /** 다음 대화를 지난번 값으로 시작 (처음 배우는 동안 새는 메아리를 줄임) */
    fun remember() { lastDelay = delay / sc; lastErl = erl.coerceIn(1e-5f, 1f) }

    companion object {
        /** 8 kHz 샘플 단위로 기억 (속도가 바뀌어도 같은 시간) */
        @Volatile private var lastDelay = 2000
        @Volatile private var lastErl = 1e-3f
    }

    fun stats(): String {
        val db = if (echoOut > 0) 10 * kotlin.math.log10((echoIn + 1) / (echoOut + 1)) else 0.0
        return String.format(java.util.Locale.US, "echo cut %.1f dB, delay %d (corr %.2f, moved %d of %d)", db, delay, lastCorr, moves, searches)
    }
}
