package com.kqassistant.watermark.ui

import android.content.Context
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.kqassistant.watermark.AppState
import com.kqassistant.watermark.render.WatermarkModel
import com.kqassistant.watermark.render.WatermarkRenderer

/**
 * 实时水印 overlay（DESIGN.md 5.2 第 3/5 条）：
 * - 取景页只有这一个水印 View，onMeasure 走 super（常量时间，无 measure/layout 风暴）；
 * - onDraw 零对象分配：只用缓存的 renderModel 调 WatermarkRenderer.draw，不 new Paint/Rect/DateFormat；
 * - 不是每帧重绘：仅"分钟变化 / 模型变化 / 定位更新"时 invalidate，检查周期 20s。
 */
class WatermarkOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 捏合缩放回调（由 CaptureActivity 注入） */
    fun interface PinchListener {
        fun onScale(detector: ScaleGestureDetector)
    }

    /**
     * 单击 / 双击取景区回调（B3）：x/y 为 View 像素坐标，double=true 表示双击。
     * 落在水印可点热区时 hotEdit=true，CaptureActivity 据此弹编辑对话框。
     */
    fun interface TapListener {
        fun onTap(x: Float, y: Float, double: Boolean, hotEdit: Boolean)
    }

    var pinchListener: PinchListener? = null
    var tapListener: TapListener? = null

    /**
     * B13 设备物理方向（0 / 90 / 270）。界面与预览画框永远竖屏，
     * 只有水印在旋转设备时转 90°（对齐原版）；由 CaptureActivity 的方向监听写入。
     */
    @Volatile
    var rotationDeg: Int = 0

    /** 缓存快照：onDraw 直接使用，避免逐帧 copy/分配 */
    private var renderModel: WatermarkModel? = null
    private var lastMinute: Long = -1L
    private var scaleDetector: ScaleGestureDetector? = null
    private var tapDetector: GestureDetector? = null
    private val hitRect = android.graphics.RectF()

    /**
     * B6 定案：预览 FILL_CENTER 铺满、**无黑遮罩、无白细线**；水印按「屏幕百分比」锚定
     * （设计画布宽 320 → View 宽，底距 70/480 或 57/480 视高），因此 overlay 不再需要画框几何。
     */

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            val minute = System.currentTimeMillis() / 60_000L
            if (minute != lastMinute) refreshAndInvalidate() // 大字只显示 HH:mm：分钟变化才重绘
            handler.postDelayed(this, CHECK_MS)
        }
    }

    private val scaleListener = object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchListener?.onScale(detector)
            return true
        }
    }

    init {
        setClickable(true)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // match_parent 直接吃父类测量：无子 View、无文本测量，常量时间
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** 内容变了才刷新快照并重绘（模型赋值 / 定位回来 / 分钟翻页时调用） */
    fun refreshAndInvalidate() {
        renderModel = AppState.currentModel()
        lastMinute = System.currentTimeMillis() / 60_000L
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshAndInvalidate()
        handler.postDelayed(ticker, CHECK_MS)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        var detector = scaleDetector
        if (detector == null) {
            detector = ScaleGestureDetector(context, scaleListener)
            scaleDetector = detector
        }
        detector.onTouchEvent(event)
        var gd = tapDetector
        if (gd == null) {
            gd = GestureDetector(context, tapListenerHost)
            tapDetector = gd
        }
        gd.onTouchEvent(event)
        return true // 吞掉预览区触摸，仅用于捏合/点击对焦；顶/底栏在 overlay 之上，不受影响
    }

    /** 单击=对焦（等双打超时判定后才回调，避免二次按下误对焦）；双击=变焦复位 */
    private val tapListenerHost = object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val cb = tapListener ?: return false
            val m = renderModel
            val hot = m != null && run {
                // 热区几何与绘制同一坐标系（设计画布 = 整个 View），无需偏移
                WatermarkRenderer.enterFrameBox()
                val inBox = WatermarkRenderer.editPreviewHotArea(m, width, height, rotationDeg, hitRect)
                WatermarkRenderer.exitFrameBox()
                inBox && hitRect.contains(e.x, e.y)
            }
            cb.onTap(e.x, e.y, false, hot)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            tapListener?.onTap(e.x, e.y, true, false)
            return true
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val model = renderModel ?: return
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        // B6 定案：预览铺满无黑块；水印按屏幕百分比锚定（设计画布宽 320 → View 宽，
        // 工程面板底距 70/480 视高、经典日期行底距 57/480 视高），onDraw 零分配。
        // B13：竖持 rotationDeg=0 与原逻辑完全一致；横持时只有水印转 90°。
        WatermarkRenderer.enterFrameBox()
        WatermarkRenderer.drawPreview(canvas, w, h, rotationDeg, model)
        WatermarkRenderer.exitFrameBox()
    }

    companion object {
        private const val CHECK_MS = 20_000L
    }
}
