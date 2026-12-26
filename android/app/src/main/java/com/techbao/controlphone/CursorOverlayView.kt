package com.techbao.controlphone

/*
 * CursorOverlayView —— 鼠标光标叠加层
 *
 * 原实现用 TYPE_ACCESSIBILITY_OVERLAY 挂一个自绘 View（圆环 + 箭头），
 * 通过 FLAG_NOT_TOUCHABLE 保证它不拦截真实触摸——手环端算坐标，
 * 手机端只负责"显示"和"在落点 dispatchGesture"。
 */

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.WindowManager

class CursorOverlayView(context: Context) : View(context) {

    private val density = context.resources.displayMetrics.density

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC1E293B")
        style = Paint.Style.FILL
    }

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFFFFF")
        style = Paint.Style.FILL
    }

    private val arrow = Path()

    private var offsetX = 0
    private var offsetY = 0

    /** 由 showCursor 注入，moveTo 时复用同一份 LayoutParams */
    var windowParams: WindowManager.LayoutParams? = null

    /** 由服务调用：把窗口整体平移到光标位置（比每次重绘大图更省电） */
    fun moveTo(x: Float, y: Float) {
        offsetX = x.toInt()
        offsetY = y.toInt()
        val params = windowParams ?: return
        params.x = offsetX
        params.y = offsetY
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        try {
            wm.updateViewLayout(this, params)
        } catch (_: Throwable) {
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = width / 2f - 2f * density

        // 外圈
        canvas.drawCircle(cx, cy, radius, ringPaint)
        // 中心点
        canvas.drawCircle(cx, cy, 2f * density, dotPaint)
        // 指向箭头（左上 45°）
        arrow.reset()
        arrow.moveTo(cx - radius * 0.55f, cy - radius * 0.55f)
        arrow.lineTo(cx - radius * 0.55f + 9f * density, cy - radius * 0.55f + 3f * density)
        arrow.lineTo(cx - radius * 0.55f + 3f * density, cy - radius * 0.55f + 9f * density)
        arrow.close()
        canvas.drawPath(arrow, arrowPaint)
    }
}
