package com.homecam.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 영상 틀. 첫 번째 자식(영상)을 확대/이동함.
 * - 두 손가락 벌리기 / 두 번 탭 = 확대 (최대 4배)
 * - 확대된 상태에서 한 손가락 끌기 = 확대된 화면 이동
 * - 확대 안 된 상태에서 한 손가락 끌기 = 카메라 돌리기 (손가락 따라 화면이 끌려오는 방향)
 */
class ZoomVideoFrame @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 끄는 방향 (up/down/left/right), 손 떼면 null */
    var onDragDir: ((String?) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null

    var scale = 1f
        private set
    private var tx = 0f
    private var ty = 0f

    private val slop = 28 * resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var multi = false
    private var dragDir: String? = null

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(scale * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scale > 1.05f) resetZoom() else zoomTo(2.5f, e.x, e.y)
            return true
        }
    })

    fun resetZoom() {
        scale = 1f; tx = 0f; ty = 0f
        apply()
    }

    private fun zoomTo(s: Float, fx: Float, fy: Float) {
        val ns = s.coerceIn(1f, 4f)
        // 손가락 위치(초점)가 화면에서 그대로 있도록 이동량 조정
        tx = fx - (fx - tx) * ns / scale
        ty = fy - (fy - ty) * ns / scale
        scale = ns
        apply()
    }

    private fun apply() {
        tx = tx.coerceIn(width - width * scale, 0f)
        ty = ty.coerceIn(height - height * scale, 0f)
        if (scale <= 1.001f) { scale = 1f; tx = 0f; ty = 0f }
        getChildAt(0)?.let {
            it.pivotX = 0f; it.pivotY = 0f
            it.scaleX = scale; it.scaleY = scale
            it.translationX = tx; it.translationY = ty
        }
        onZoomChanged?.invoke(scale)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { resetZoom() }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                multi = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multi = true
                setDrag(null)
            }
            MotionEvent.ACTION_MOVE -> if (!multi && !scaler.isInProgress) {
                if (scale > 1f) {
                    tx += e.x - lastX
                    ty += e.y - lastY
                    apply()
                } else {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    if (hypot(dx, dy) > slop) {
                        // 지도처럼: 손가락을 왼쪽으로 끌면 오른쪽이 보이게 카메라가 돎
                        setDrag(
                            if (abs(dx) > abs(dy)) (if (dx < 0) "right" else "left")
                            else (if (dy < 0) "down" else "up")
                        )
                    }
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> setDrag(null)
        }
        return true
    }

    private fun setDrag(d: String?) {
        if (d == dragDir) return
        dragDir = d
        onDragDir?.invoke(d)
    }

    // 16:9 고정 (전체화면에서는 끔)
    var keepAspect = true
        set(v) { field = v; requestLayout() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (keepAspect) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            // 16:9, 단 화면 높이의 절반을 넘지 않게 (아래 버튼 자리 확보)
            val h = minOf(w * 9 / 16, resources.displayMetrics.heightPixels / 2)
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
        } else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
