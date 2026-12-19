package com.homecam.viewer

import android.app.Activity
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView

/**
 * 앱 공통 디자인 규칙 (애플 다크 모드 느낌).
 *
 * - 색: 순수 검정 바탕 위에 한 단계씩 밝은 회색 판(1C1C1E → 2C2C2E), 글자는 흰색/회색 두 단계, 강조는 파랑 하나.
 * - 누르는 순간 반응: 눌리는 즉시 살짝 작아지고(0.97) 흐려졌다가, 손을 떼면 부드럽게 제자리로(튐 없이).
 * - 글자: 큰 글자일수록 자간을 좁힘 (20sp 이상 -0.02em, 17sp 이상 -0.01em), 작은 글자는 그대로.
 *
 * [install] 한 번이면 화면에 새로 생기는 버튼·카드에도 저절로 적용돼요.
 */
object Ui {
    const val BG = 0xFF000000.toInt()          // 바탕
    const val PANEL = 0xFF1C1C1E.toInt()       // 묶음 판 (카드, 목록)
    const val PANEL2 = 0xFF2C2C2E.toInt()      // 판 위의 버튼·칩
    const val LINE = 0xFF38383A.toInt()        // 구분선
    const val LABEL = 0xFFFFFFFF.toInt()
    const val SUB = 0xFF8E8E93.toInt()         // 보조 글자
    const val ACCENT = 0xFF0A84FF.toInt()      // 파랑
    const val ORANGE = 0xFFFF9F0A.toInt()
    const val RED = 0xFFFF453A.toInt()
    const val GREEN = 0xFF30D158.toInt()
    const val NAV_BG = 0xE61C1C1E.toInt()      // 떠 있는 아래 탭 (반투명, 뒤 내용이 비침)

    private const val TAG_PRESS = 0x48434d01   // 이미 손본 뷰 표시
    private const val TAG_TYPE = 0x48434d02

    /** 이 화면 전체에 누름 반응·자간을 적용하고, 나중에 생기는 뷰에도 계속 적용 */
    fun install(a: Activity) {
        a.window.statusBarColor = BG
        a.window.navigationBarColor = BG
        val root = a.window.decorView
        root.viewTreeObserver.addOnGlobalLayoutListener { apply(root) }
        apply(root)
    }

    private fun apply(v: View) {
        if (v is TextView) tuneType(v)
        // 크기를 알게 된 뒤에 한 번만 정함. 영상처럼 큰 판(160dp 넘게 높은 것)은 줄어들면 어색해서 뺌
        if (v.isClickable && v.getTag(TAG_PRESS) == null && v.height > 0 && pressable(v)) {
            v.setTag(TAG_PRESS, true)
            if (v.height <= dp(v, 160)) v.setOnTouchListener(pressListener)
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) apply(v.getChildAt(i))
    }

    /** 손으로 끄는 것(조이스틱·타임라인·슬라이더·스위치·입력칸)은 건드리지 않음 */
    private fun pressable(v: View): Boolean {
        if (v is CompoundButton || v is SeekBar || v is EditText) return false
        if (v is android.widget.AbsListView || v is android.widget.ScrollView || v is android.widget.HorizontalScrollView) return false
        val pkg = v.javaClass.name
        return pkg.startsWith("android.widget.") || pkg.startsWith("android.view.") || pkg.startsWith("androidx.appcompat.widget.")
    }

    private val pressListener = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.75f)
                .setDuration(90).setInterpolator(DecelerateInterpolator()).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(220).setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        false   // 누르기·길게 누르기는 원래대로
    }

    /** 크기별 자간: 큰 글자는 좁게 */
    private fun tuneType(t: TextView) {
        val sp = t.textSize / t.resources.displayMetrics.scaledDensity
        val want = when {
            sp >= 20f -> -0.02f
            sp >= 17f -> -0.01f
            else -> 0f
        }
        if (t.getTag(TAG_TYPE) == want) return
        t.setTag(TAG_TYPE, want)
        if (t.letterSpacing == 0f || t.letterSpacing < 0f) t.letterSpacing = want
    }

    fun dp(v: View, d: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, d.toFloat(), v.resources.displayMetrics).toInt()
}
