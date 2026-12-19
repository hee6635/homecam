package com.homecam.viewer

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * 앱 공통 디자인 규칙 (애플 라이트 모드).
 *
 * - 색: 흰 바탕(FFFFFF) 위에 옅은 회색 묶음 판(F2F2F7), 글자는 검정/회색 두 단계, 강조는 파랑 하나. 영상 칸만 검정.
 * - 누르는 순간 반응: 눌리는 즉시 살짝 작아지고 흐려졌다가, 손을 떼면 부드럽게 제자리로(튐 없이).
 * - 글자: 큰 글자일수록 자간을 좁힘 (20sp 이상 -0.02em, 17sp 이상 -0.01em).
 */
object Ui {
    const val BG = 0xFFFFFFFF.toInt()          // 바탕 (묶음 목록 뒤)
    const val PANEL = 0xFFF2F2F7.toInt()       // 묶음 판
    const val PANEL2 = 0xFFE5E5EA.toInt()      // 판 위의 칩·버튼 바탕
    const val LINE = 0xFFE5E5EA.toInt()        // 구분선
    const val LABEL = 0xFF1C1C1E.toInt()
    const val LABEL2 = 0xFF3C3C43.toInt()      // 덜 중요한 본문
    const val SUB = 0xFF6E6E73.toInt()         // 보조 글자
    const val ACCENT = 0xFF3D5AFE.toInt()      // 파랑
    const val ORANGE = 0xFFFF9500.toInt()
    const val RED = 0xFFFF3B30.toInt()
    const val GREEN = 0xFF34C759.toInt()
    const val PURPLE = 0xFFAF52DE.toInt()
    const val NAV_BG = 0xF7F2F2F7.toInt()      // 떠 있는 아래 탭 (반투명 흰색)
    const val NAV_OFF = 0xFF6E6E73.toInt()

    private const val TAG_PRESS = 0x48434d01
    private const val TAG_TYPE = 0x48434d02

    /** 화면을 위 상태 막대(시계·날짜)와 아래 제스처 막대 안쪽으로: 막대가 숨으면(전체화면) 여백도 0 */
    fun fitBars(root: View) {
        root.setOnApplyWindowInsetsListener { v, ins ->
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val b = ins.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            }
            ins
        }
        root.requestApplyInsets()
    }

    /** 이 화면 전체에 누름 반응·자간을 적용하고, 나중에 생기는 뷰에도 계속 적용 */
    fun install(a: Activity) {
        a.window.statusBarColor = BG
        a.window.navigationBarColor = BG
        @Suppress("DEPRECATION")
        a.window.decorView.systemUiVisibility = a.window.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val root = a.window.decorView
        root.viewTreeObserver.addOnGlobalLayoutListener { apply(root) }
        apply(root)
    }

    fun apply(v: View) {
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
        if (v is android.widget.AbsListView || v is ScrollView || v is android.widget.HorizontalScrollView) return false
        val pkg = v.javaClass.name
        return pkg.startsWith("android.widget.") || pkg.startsWith("android.view.")
    }

    private val pressListener = View.OnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.6f)
                .setDuration(80).setInterpolator(DecelerateInterpolator()).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(240).setInterpolator(DecelerateInterpolator(1.6f)).start()
        }
        false
    }

    private fun tuneType(t: TextView) {
        val sp = t.textSize / t.resources.displayMetrics.scaledDensity
        val want = when { sp >= 20f -> -0.02f; sp >= 17f -> -0.01f; else -> 0f }
        if (t.getTag(TAG_TYPE) == want) return
        t.setTag(TAG_TYPE, want)
        if (t.letterSpacing <= 0f) t.letterSpacing = want
    }

    fun dp(v: View, d: Int) = dp(v.context, d)
    fun dp(c: Context, d: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, d.toFloat(), c.resources.displayMetrics).toInt()

    fun round(c: Context, color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(c, r).toFloat(); if (stroke != 0) setStroke(maxOf(1, dp(c, 1) / 2), stroke)
    }

    /** 아이폰 스위치 색 (켜면 초록) */
    fun iosSwitch(s: Switch, on: Int = GREEN) {
        s.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        s.trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, 0xFFE5E5EA.toInt()))
    }

    /** 떠 있는 아래 탭의 한 칸 색 */
    fun navColor(on: Boolean) = if (on) ACCENT else NAV_OFF
}

/**
 * 아이폰 설정 앱 같은 전체 화면 양식: 회색 바탕 위 흰 묶음, 묶음 위 작은 제목, 아래 회색 설명.
 * 줄: 글자칸(오른쪽 값), 스위치, 체크 표시 고르기, › 이동, 파란 글자 버튼.
 */
class Form(private val ctx: Context, title: String) {
    private fun dp(d: Int) = Ui.dp(ctx, d)
    val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(40)) }
    private var group: LinearLayout? = null
    private val head = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(6), dp(8), dp(6)) }
    private val titleView = text(title, 17f, Ui.LABEL, true).apply { gravity = Gravity.CENTER }
    private val big = text(title, 32f, Ui.LABEL, true).apply { setPadding(dp(4), dp(2), 0, dp(10)) }
    lateinit var dialog: Dialog

    fun text(s: String, size: Float, color: Int = Ui.LABEL, bold: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    init { body.addView(big) }

    /** 새 묶음 (위에 작은 제목) */
    fun section(header: String? = null) {
        if (header != null) body.addView(text(header, 13f, Ui.SUB).apply { setPadding(dp(16), dp(18), dp(16), dp(7)) })
        else body.addView(View(ctx), LinearLayout.LayoutParams(1, dp(20)))
        group = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; background = Ui.round(ctx, Ui.PANEL, 12) }
        body.addView(group)
    }

    /** 묶음 아래 회색 설명 */
    fun footer(s: String): TextView = text(s, 13f, Ui.SUB).apply {
        setPadding(dp(16), dp(7), dp(16), 0); setLineSpacing(0f, 1.15f); body.addView(this)
    }

    private fun g(): LinearLayout { if (group == null) section(); return group!! }

    private fun add(v: View) {
        val gr = g()
        if (gr.childCount > 0) gr.addView(View(ctx).apply { setBackgroundColor(Ui.LINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2)).apply { marginStart = dp(16) })
        gr.addView(v)
    }

    private fun row(): LinearLayout = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48); setPadding(dp(16), dp(8), dp(14), dp(8))
    }

    private fun labelCol(label: String, sub: String?) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(label, 16f))
        if (!sub.isNullOrEmpty()) addView(text(sub, 12f, Ui.SUB).apply { setPadding(0, dp(1), 0, 0) })
    }

    /** 글자칸. wide = 긴 값(주소·토큰)은 이름 아래 한 줄 전체 */
    fun field(label: String, value: String, number: Boolean = false, sub: String? = null, wide: Boolean = false, password: Boolean = false): EditText {
        val e = EditText(ctx).apply {
            setText(value); textSize = 16f; background = null; setPadding(0, dp(4), 0, dp(4))
            setTextColor(if (wide) Ui.LABEL else Ui.SUB); setHintTextColor(0xFFC7C7CC.toInt())
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                number -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            isSingleLine = true
            gravity = if (wide) Gravity.START else Gravity.END
        }
        if (wide) {
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(14), dp(6)) }
            col.addView(labelCol(label, sub))
            col.addView(e)
            add(col)
        } else {
            val r = row()
            r.addView(labelCol(label, sub), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            r.addView(e, LinearLayout.LayoutParams(dp(if (number) 84 else 150), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
            add(r)
        }
        return e
    }

    /** 켜고 끄기 */
    fun toggle(label: String, checked: Boolean, sub: String? = null): CompoundButton {
        val r = row()
        r.addView(labelCol(label, sub), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val s = Switch(ctx).apply { isChecked = checked; Ui.iosSwitch(this) }
        r.addView(s)
        r.setOnClickListener { if (s.isEnabled) s.toggle() }
        add(r)
        return s
    }

    /** 여러 개 중 하나: 고른 줄 오른쪽에 파란 체크 (RadioGroup 이라 기존 코드 그대로 isChecked 씀) */
    fun choices(labels: List<String>, enabled: Boolean = true): Pair<RadioGroup, List<RadioButton>> {
        val rg = RadioGroup(ctx)
        val bs = labels.mapIndexed { i, l -> choiceButton(rg, l, i > 0).apply { isEnabled = enabled } }
        add(rg)
        return rg to bs
    }

    /** 이미 있는 고르기 묶음에 줄 하나 더 (카메라에서 목록을 받은 뒤 채울 때) */
    fun choiceButton(rg: RadioGroup, label: String, line: Boolean = rg.childCount > 0): RadioButton {
        if (line) rg.addView(View(ctx).apply { setBackgroundColor(Ui.LINE) },
            RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2)).apply { marginStart = dp(16) })
        val b = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = label; textSize = 16f; setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(0xFFC7C7CC.toInt(), Ui.LABEL)))
            buttonDrawable = null; background = null
            minHeight = dp(46); setPadding(dp(16), 0, dp(16), 0)
            val check = ctx.getDrawable(R.drawable.ic_check)!!.mutate()
            setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, check, null)
            fun mark() { compoundDrawablesRelative[2]?.alpha = if (isChecked) 255 else 0 }
            setOnCheckedChangeListener { _, _ -> mark() }
            post { mark() }
        }
        rg.addView(b, RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return b
    }

    /** › 다른 화면으로 */
    fun link(label: String, sub: String? = null, value: String? = null, onClick: () -> Unit): TextView {
        val r = row()
        r.addView(labelCol(label, sub), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val v = text(value ?: "", 16f, Ui.SUB)
        r.addView(v)
        r.addView(text("›", 22f, 0xFFC4C4C7.toInt()).apply { setPadding(dp(10), 0, 0, dp(2)) })
        r.isClickable = true
        r.setOnClickListener { onClick() }
        add(r)
        return v
    }

    /** 파란 글자 버튼 줄 */
    fun button(label: String, color: Int = Ui.ACCENT, onClick: () -> Unit): TextView {
        val t = text(label, 16f, color).apply { minHeight = dp(46); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        t.setOnClickListener { onClick() }
        add(t)
        return t
    }

    /** 묶음 안 회색 글 (상태 표시 등) */
    fun info(s: String): TextView {
        val t = text(s, 14f, Ui.SUB).apply { setPadding(dp(16), dp(11), dp(16), dp(11)); setLineSpacing(0f, 1.15f) }
        add(t)
        return t
    }

    /** 묶음 안에 아무 뷰나 */
    fun custom(v: View) = add(v)

    /** 전체 화면으로 띄움. done = 오른쪽 위 '완료'(null 이면 닫기만), 왼쪽 위 '취소' */
    fun show(doneLabel: String? = "완료", cancelLabel: String? = "취소", onDone: (() -> Unit)?): Dialog {
        val d = Dialog(ctx, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        dialog = d
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.BG) }
        val left = text(cancelLabel ?: "", 17f, Ui.ACCENT).apply { setPadding(dp(8), dp(10), dp(8), dp(10)); setOnClickListener { d.dismiss() } }
        val right = text(doneLabel ?: "닫기", 17f, Ui.ACCENT, true).apply {
            setPadding(dp(8), dp(10), dp(8), dp(10)); gravity = Gravity.END
            setOnClickListener { onDone?.invoke(); d.dismiss() }
        }
        head.addView(left, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT))
        head.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(right, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT))
        if (cancelLabel == null) left.visibility = View.INVISIBLE
        titleView.alpha = 0f
        root.addView(head)
        val sc = ScrollView(ctx).apply { addView(body); isFillViewport = true }
        // 큰 제목이 위로 사라지면 가운데 작은 제목이 나타남 (아이폰처럼)
        sc.setOnScrollChangeListener { _, _, y, _, _ -> titleView.alpha = (y / dp(40).toFloat()).coerceIn(0f, 1f) }
        root.addView(sc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        d.setContentView(root)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            statusBarColor = Ui.BG; navigationBarColor = Ui.BG
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            setWindowAnimations(android.R.style.Animation_Activity)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        d.show()
        d.window?.decorView?.let { dv -> dv.viewTreeObserver.addOnGlobalLayoutListener { Ui.apply(dv) } }
        return d
    }
}
