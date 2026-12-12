package com.kqassistant.watermark.render

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import com.kqassistant.watermark.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 水印渲染器（DESIGN.md 5.1 契约；渲染参数以 TEMPLATE_SPEC.md 为准）。
 * 坐标系：320 宽设计画布等比缩放，scale = widthPx / 320f，设计高 = heightPx / scale。
 * 无状态（素材缓存除外）、不申权限、不依赖 Activity。
 *
 * B3：Paint / RectF / SimpleDateFormat 全部提为复用件（每线程一份 ThreadLocal，
 * 取景页主线程与拍照后台线程各用各的，零跨线程竞争、draw 内零分配，DESIGN 5.2 第 3/6 条）。
 * templateId = [WatermarkTemplates.ID_NONE] 时什么都不画（overlay 与烧录同一入口，天然一致）。
 */
object WatermarkRenderer {

    private const val DESIGN_W = 320f
    private const val DESIGN_H_REF = 480f

    /**
     * B11a 短边对齐基准：设计画布 320×426（= 4:3 画框的设计高）。
     * 竖屏 3000×4000 → min(9.375, 9.389) = 9.375（与旧版 w/320 完全一致，竖屏观感不变）；
     * 横屏 4000×3000 → min(12.5, 7.042) = 7.042（面板 188×7.042 ≈ 1324px ≈ 画面 33% 宽）。
     * designH = heightPx / scale 恒 ≈ 426，故底距/左边距的百分比常量（446/480、452/480、10/320）两个方向都成立。
     */
    private const val DESIGN_H_MIN = 426f

    /**
     * 缩放唯一入口（预览 overlay / 成片烧录 / 热区三处同源，杜绝口径漂移）：
     * scale = min(宽/320, 高/426) —— 取**短边**对齐，横屏时按高度收缩而不是被宽度放大。
     */
    fun scaleOf(widthPx: Int, heightPx: Int): Float =
        if (widthPx <= 0 || heightPx <= 0) 1f
        else minOf(widthPx / DESIGN_W, heightPx / DESIGN_H_MIN)

    private const val PANEL_W = 188f
    private const val PANEL_LEFT = 10f
    /** 面板最小高：只启用 1 行表体时的自然高（BODY_TOP 43 + ROW_PITCH 21 + 4 = 68）
     *  仍兜到 73（B8b 定案），内容少则面板矮 —— 用户明确要求去掉 200 硬底。 */
    private const val PANEL_MIN_H = 73f

    // ---------------- B10 工程记录表体：一套显式几何（设计单位，画布宽 320） ----------------
    /** 标签列 x=10，宽 52：标签 disperse 疏排撑满 10..62（原版观感，4 字最典型） */
    private const val LABEL_X = 10f
    private const val LABEL_W = 52f
    /** 值列 x=66，宽 112（66..178，面板 188 右留 10） */
    private const val VALUE_X = 66f
    private const val VALUE_W = 112f
    /** 值列自动换行：最多 3 行；多行时每加一行 +LINE_H（行距严格相等） */
    private const val VALUE_MAX_LINES = 3
    private const val LINE_H = 10f
    /** 表体首行顶 43（=蓝头 35 + 8 上留白）；单行行距 21 */
    private const val BODY_TOP = 43f
    private const val ROW_PITCH = 21f
    /** 首行 baseline = rowTop + 13（标签与值共用同一个数，严格同高） */
    private const val BASE_OFF = 13f
    /** 下划线 y = rowTop + (lines-1)*LINE_H + 17.5，从 VALUE_X 到 VALUE_X+VALUE_W，1 设计单位高 */
    private const val UL_OFF = 17.5f
    /** 文字底缘（baseline+descent）与下划线的最小空隙：任何字体度量下都不压线 */
    private const val UL_MIN_GAP = 2f

    // B8a 动态行：蓝头高 35、底部留白 4、行槽上限 = 默认 5 表体行 + 8 自定义行
    private const val HEADER_H = 35f
    private const val PANEL_BOTTOM_PAD = 4f
    private const val MAX_ROWS = 15 // B16：表体默认 6 行（区域/内容/项目/人/地点/备注）+ 自定义 8 行，留冗余

    // ---- B5-C 画框制（WYSIWYG）：取景 overlay 与拍照烧录都把"照片画框 RatioBox"当画布，
    // 画框内按 TEMPLATE_SPEC 原版留空锚定（工程记录面板底缘距画框底 70 设计单位、经典日期行底 57）。
    // 关闭画框制 = 离屏等比版式（DebugPreviewActivity 全图预览、抽屉卡片缩略图）。
    /** 工程记录：面板底缘距画框底的设计单位留空（B8a 446/480 → 底留 34） */
    private const val FRAME_PAD_PROJECT = 34f

    /** 经典时间地点：日期行底缘距画框底的设计单位留空（B8a 452/480 → 底留 28） */
    private const val FRAME_PAD_CLASSIC = 28f

    @Volatile
    private var frameBox = false

    /** 进入画框制：此后 draw/editHotArea 的 heightPx 必须是画框高度（overlay 与烧录同源） */
    fun enterFrameBox() {
        frameBox = true
    }

    fun exitFrameBox() {
        frameBox = false
    }

    fun inFrameBox(): Boolean = frameBox

    /** 临时退出画框制（离屏缩略图走等比版式），返回原状态供 restoreFrameBox 复原 */
    fun takeFrameBox(): Boolean {
        val was = frameBox
        frameBox = false
        return was
    }

    fun restoreFrameBox(was: Boolean) {
        frameBox = was
    }

    // 素材缓存（preload 未调用或加载失败时回退纯色/纯几何，保证 draw 仍可用）
    private var bmpBluebg: Bitmap? = null
    private var bmpIcon: Bitmap? = null
    private var bmpWhitebg: Bitmap? = null
    private var bmpLine: Bitmap? = null
    private var bmpPin: Bitmap? = null
    @Volatile private var preloaded = false

    /** 建议在进取景页/预览前调用一次；不在 draw 契约内，纯增量 API。 */
    fun preload(context: Context) {
        if (preloaded) return
        val res: Resources = context.applicationContext.resources
        bmpBluebg = decode(res, R.drawable.wm_bluebg)
        bmpIcon = decode(res, R.drawable.wm_project_icon)
        bmpWhitebg = decode(res, R.drawable.wm_whitebg)
        bmpLine = decode(res, R.drawable.wm_project_line)
        bmpPin = decode(res, R.drawable.wm_location_pin)
        preloaded = true
    }

    private fun decode(res: Resources, id: Int): Bitmap? =
        try { BitmapFactory.decodeResource(res, id) } catch (t: Throwable) { null }

    /** 每线程一套复用件：主线程 overlay 与 ioThread 烧录互不干扰。 */
    private class Kit {
        val fill = Paint(Paint.FILTER_BITMAP_FLAG) // 贴图/纯色矩形
        val shape = Paint(Paint.ANTI_ALIAS_FLAG)   // 回退几何
        val pTitle = TextPaint(0)
        val pDate = TextPaint(0)
        val pLabel = TextPaint(0)
        val pValue = TextPaint(0)
        /** B10 设计单位量测笔（textSize=sizeDesign、scale=1）：只用于疏排位置与 descent，不直接 draw */
        val pDesign = TextPaint(0)
        /** B11b 自定义图标 emoji 笔（不设 typeface，走系统 emoji 字体） */
        val pIcon = TextPaint(0)
        val pTime = TextPaint(0)
        val pRow = TextPaint(0)
        val r = RectF()
        val date = Date(0L)
        val calendar = Calendar.getInstance()
        val widths = FloatArray(8)
        val sdfDay = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val sdfTime24 = SimpleDateFormat("HH:mm", Locale.CHINA)
        val sdfTime12 = SimpleDateFormat("h:mm a", Locale.CHINA)
        val sdfStamp24 = SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.CHINA)
        val sdfStamp12 = SimpleDateFormat("yyyy.MM.dd h:mm a", Locale.CHINA)

        // B4b/B8a 工程记录值列分行缓存：仅当值文本变化才重算（draw 内零分配，DESIGN 5.2 第 3 条）
        // 槽位下标 = 本帧启用行的序号（0..rowCount-1），缓存键只有文本，文本没变就不重算
        val brkTexts = arrayOfNulls<String>(MAX_ROWS)
        val brkLines = Array(MAX_ROWS) { arrayOfNulls<String>(VALUE_MAX_LINES) }
        val brkCounts = IntArray(MAX_ROWS)

        // B8a 动态行槽位（每帧按 fields 顺序填，复用数组零分配）
        val rowKeys = arrayOfNulls<String>(MAX_ROWS)
        val rowLabels = arrayOfNulls<String>(MAX_ROWS)
        val rowVals = arrayOfNulls<String>(MAX_ROWS)
        var rowCount = 0

        // B9 标签左对齐绘制缓存：自定义标签可能超宽，仅在文本变化时做一次 ellipsize
        val labelSrc = arrayOfNulls<String>(MAX_ROWS)
        val labelDraw = arrayOfNulls<String>(MAX_ROWS)

        // B4b 经典模板地点换行缓存：日期/星期/地点任一文本变化才重算
        var clKeyFlags = -1 // B8a：字段开关位（时间/日期/星期/地点），变了也要重算
        var clKeyDate: String? = null
        var clKeyWeek: String? = null
        var clKeyLoc: String? = null
        var clTwoLine = false
        var clOverhang = 15f // 最底缘元素(pin 底/第二行文字底)超出 timeBottom 的设计单位数
        var clLoc1: String? = null
        var clLoc2: String? = null
        var clDateW = 0f
        var clWeekW = 0f // 含后随 5 间距
        var clLoc1W = 0f
        var clLoc2W = 0f
    }

    private val kitLocal = ThreadLocal<Kit>()

    private fun kit(): Kit {
        var k = kitLocal.get()
        if (k == null) {
            k = Kit()
            kitLocal.set(k)
        }
        return k
    }

    /** draw 前重置属性即可复用（reset() 会清 antialias/shadow/align，故逐项重设）。 */
    private fun text(
        p: TextPaint,
        sizeDesign: Float,
        scale: Float,
        color: Int,
        bold: Boolean,
        shadow: Boolean
    ) {
        p.reset()
        p.isAntiAlias = true
        p.color = color
        p.textSize = sizeDesign * scale
        p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.SANS_SERIF
        if (shadow) applyShadow(p, scale)
    }

    fun draw(canvas: Canvas, widthPx: Int, heightPx: Int, model: WatermarkModel) {
        when (model.templateId) {
            WatermarkTemplates.ID_PROJECT -> drawProject(canvas, widthPx, heightPx, model)
            WatermarkTemplates.ID_CLASSIC -> drawClassic(canvas, widthPx, heightPx, model)
            else -> Unit // ID_NONE / 未知模板：不画（无水印）
        }
    }

    /**
     * B13 取景叠加层专用：界面与预览画框永远竖屏，只有水印按设备方向旋转 90°（原版行为）。
     * - rotationDeg == 0 → 与 [draw] 完全一致（竖持时行为零变化）；
     * - 90 / 270 → 把画布旋转到「拍照时的真实朝向」，再用**交换宽高**的横屏画布画一次：
     *   水印因此变成旋转 90° 的竖排样式，几何（scale / 底距 / 左边距）仍是短边基准那套。
     * 成片烧录**不走这里** —— 横屏 JPEG 像素本身已是正立横图，直接 [draw] 即可。
     *
     * B13b：方向修正（用户反馈"转反了"）—— 90/270 两支互换。
     * 屏幕 W×H，横屏画布 H×W：
     * - deg=90 → translate(0,H) + rotate(-90)：屏幕 = (y', H - x')，水印落在屏幕左上；
     * - deg=270 → translate(W,0) + rotate(90)：屏幕 = (W - y', x')，水印落在屏幕右下。
     */
    fun drawPreview(
        canvas: Canvas,
        widthPx: Int,
        heightPx: Int,
        rotationDeg: Int,
        model: WatermarkModel
    ) {
        if (rotationDeg != 90 && rotationDeg != 270) {
            draw(canvas, widthPx, heightPx, model)
            return
        }
        canvas.save()
        if (rotationDeg == 90) {
            canvas.translate(0f, heightPx.toFloat())
            canvas.rotate(-90f)
        } else {
            canvas.translate(widthPx.toFloat(), 0f)
            canvas.rotate(90f)
        }
        draw(canvas, heightPx, widthPx, model)
        canvas.restore()
    }

    /**
     * [drawPreview] 的热区镜像：把「交换宽高」坐标系里算出的水印矩形变换回屏幕坐标，
     * 保证横持时点水印仍能进编辑页。
     */
    fun editPreviewHotArea(
        model: WatermarkModel,
        widthPx: Int,
        heightPx: Int,
        rotationDeg: Int,
        out: RectF
    ): Boolean {
        if (rotationDeg != 90 && rotationDeg != 270) {
            return editHotArea(model, widthPx, heightPx, out)
        }
        if (!editHotArea(model, heightPx, widthPx, hotTmp)) return false
        val r = hotTmp
        if (rotationDeg == 90) {
            // 屏幕 = (y', H - x')
            out.set(r.top, heightPx - r.right, r.bottom, heightPx - r.left)
        } else {
            // 屏幕 = (W - y', x')
            out.set(widthPx - r.bottom, r.left, widthPx - r.top, r.right)
        }
        return true
    }

    /** 热区临时矩形（仅点击路径使用，非 onDraw，一次分配可忽略） */
    private val hotTmp = RectF()

    /**
     * 可点热区（B3 编辑对话框入口）：工程记录=整块面板，经典=大字时间+日期行区块。
     * 返回 false 表示该模板无可点区域（如无水印）。纯几何计算，不 new 对象（out 由调用方给）。
     */
    fun editHotArea(model: WatermarkModel, widthPx: Int, heightPx: Int, out: RectF): Boolean =
        when (model.templateId) {
            WatermarkTemplates.ID_PROJECT -> {
                projectPanel(model, widthPx, heightPx, out)
                true
            }
            WatermarkTemplates.ID_CLASSIC -> {
                val scale = scaleOf(widthPx, heightPx)
                val k = kit()
                k.date.time = model.captureTime
                val dateStr = k.sdfDay.format(k.date)
                k.calendar.timeInMillis = model.captureTime
                val timeOn = fieldEnabled(model, WatermarkFieldKeys.TIME, true)
                val dateOn = fieldEnabled(model, WatermarkFieldKeys.DATE, true)
                val weekOn = fieldEnabled(model, WatermarkFieldKeys.WEEK, true) && model.showWeek
                val locOn = fieldEnabled(model, WatermarkFieldKeys.LOCATION, true)
                val flags = (if (timeOn) 1 else 0) or (if (dateOn) 2 else 0) or
                    (if (weekOn) 4 else 0) or (if (locOn) 8 else 0)
                val weekStr = if (weekOn)
                    "星期" + WEEK_NAMES[k.calendar.get(Calendar.DAY_OF_WEEK) - 1] else null
                ensureClassicBreak(k, dateStr, weekStr, model.location.ifEmpty { PLACEHOLDER }, flags, dateOn, locOn)
                val timeBottom = classicTimeBottom(k, widthPx, heightPx)
                val bottomOverhang = if (k.clTwoLine) k.clOverhang + 3f else 18f
                out.set(0f, (timeBottom - 34f) * scale, widthPx.toFloat(), (timeBottom + bottomOverhang) * scale)
                true
            }
            else -> false
        }

    // ---------------- 工程记录（TEMPLATE_SPEC §1） ----------------

    /** 面板像素矩形（几何与 drawProject 严格一致，供热区/后续复用） */
    private fun projectPanel(model: WatermarkModel, widthPx: Int, heightPx: Int, out: RectF) {
        val k = kit()
        val scale = scaleOf(widthPx, heightPx)
        val panelH = projectLayout(k, model) // 与 drawProject 共用同一套高度/行数计算
        var panelTop = projectPanelBottom(widthPx, heightPx) - panelH
        if (frameBox && panelTop < 0f) panelTop = 0f // 画框制：顶部不越框即可
        out.set(
            PANEL_LEFT * scale, panelTop * scale,
            (PANEL_LEFT + PANEL_W) * scale, (panelTop + panelH) * scale
        )
    }

    /**
     * 面板底缘（设计单位 y）：统一按「高度百分比」锚定 —— 446/480 = 92.9%，
     * 即面板底距底缘 34/480 = 7.1% 高（B8a 由 410/70 下调，预览与成片同一公式）。
     */
    private fun projectPanelBottom(widthPx: Int, heightPx: Int): Float {
        val scale = scaleOf(widthPx, heightPx)
        val designH = heightPx / scale
        return designH * ((DESIGN_H_REF - FRAME_PAD_PROJECT) / DESIGN_H_REF)
    }

    /**
     * B8a/B10 面板布局唯一真源：填 Kit 行槽（按 fields 顺序，仅 enabled）+ 算面板总高（设计单位）。
     * 高度 = BODY_TOP 43 + Σ rowHeight(该行换行数) + 4 底部留白；rowHeight = 21 + (lines-1)×10；
     * 纯自然高，最小只兜到「1 行」（PANEL_MIN_H=73），不再有 200 硬底。
     * 底缘锚定不变、向上长高（panelTop = bottom - panelH）。projectPanel 与 drawProject 都只调它。
     */
    private fun projectLayout(k: Kit, m: WatermarkModel): Float {
        val n = collectProjectRows(k, m)
        var y = BODY_TOP
        for (i in 0 until n) y += rowHeight(projectRowLines(k, i))
        val h = y + PANEL_BOTTOM_PAD
        return if (h > PANEL_MIN_H) h else PANEL_MIN_H
    }

    /** B10 行块高：单行 = ROW_PITCH(21)，多行每加一行 +LINE_H(10) */
    private fun rowHeight(lines: Int): Float = ROW_PITCH + (lines - 1) * LINE_H

    /**
     * 收集工程记录启用行：**严格按 model.fields 数组顺序自上而下**，只收 enabled 的（不反转、不排序）。
     * 头部「拍摄时间」由 time 字段控制，不占表体行；fields 为空时回退老 4 行顺序保证兼容。
     * 结果写进 Kit 复用数组（draw 内零分配），返回行数。
     */
    private fun collectProjectRows(k: Kit, m: WatermarkModel): Int {
        val fs = m.fields
        if (fs.isEmpty()) {
            // 空值行整行跳过（不渲染、不占行高）；「设备编号」非空时插在「作业内容」之后
            var n0 = 0
            if (m.workArea.isNotEmpty()) {
                k.rowKeys[n0] = WatermarkFieldKeys.WORK_AREA
                k.rowLabels[n0] = PROJECT_LABELS[0]
                k.rowVals[n0] = m.workArea
                n0++
            }
            if (m.workContent.isNotEmpty()) {
                k.rowKeys[n0] = WatermarkFieldKeys.WORK_CONTENT
                k.rowLabels[n0] = PROJECT_LABELS[1]
                k.rowVals[n0] = m.workContent
                n0++
            }
            if (m.deviceNo.isNotEmpty()) {
                k.rowKeys[n0] = WatermarkFieldKeys.DEVICE_NO
                k.rowLabels[n0] = "设备编号"
                k.rowVals[n0] = m.deviceNo
                n0++
            }
            if (m.location.isNotEmpty()) {
                k.rowKeys[n0] = WatermarkFieldKeys.LOCATION
                k.rowLabels[n0] = PROJECT_LABELS[2]
                k.rowVals[n0] = m.location
                n0++
            }
            if (m.remark.isNotEmpty()) {
                k.rowKeys[n0] = WatermarkFieldKeys.REMARK
                k.rowLabels[n0] = PROJECT_LABELS[3]
                k.rowVals[n0] = m.remark
                n0++
            }
            k.rowCount = n0
            return n0
        }
        var n = 0
        for (i in 0 until fs.size) { // 下标循环：避免 iterator 分配（DESIGN 5.2 第 3 条）
            val f = fs[i]
            if (!f.enabled) continue
            // 蓝头元素不占表体行：时间画在蓝头第二行、标题/图标画在蓝头左侧
            if (f.key == WatermarkFieldKeys.TIME || f.key == WatermarkFieldKeys.TITLE ||
                f.key == WatermarkFieldKeys.ICON
            ) continue
            // 值为空（null 或 ""）→ 整行不渲染、不占行高
            if (f.value.isEmpty()) continue
            if (n >= MAX_ROWS) break
            k.rowKeys[n] = f.key
            k.rowLabels[n] = f.label.ifEmpty { f.key }
            k.rowVals[n] = f.value
            n++
        }
        k.rowCount = n
        return n
    }

    /** 第 i 个启用行的值列换行数（缓存：文本没变不重量，DESIGN 5.2 第 3 条）。
     *  B9：空值渲染占位文案「点击编辑本条内容」（参与换行/行高计算）。 */
    private fun projectRowLines(k: Kit, i: Int): Int {
        val raw = k.rowVals[i] ?: ""
        val v = if (raw.isEmpty()) EMPTY_VALUE_HINT else raw
        if (k.brkTexts[i] != v) {
            design(k, 9f) // 设计单位宽度（scale=1）
            k.brkCounts[i] = breakLines(v, VALUE_W, VALUE_MAX_LINES, k.pDesign, k.brkLines[i])
            k.brkTexts[i] = v
        }
        return if (k.brkCounts[i] < 1) 1 else k.brkCounts[i]
    }

    /** B10 设计单位量测笔：textSize=sizeDesign、scale=1（量出来的数就是设计单位） */
    private fun design(k: Kit, sizeDesign: Float) {
        text(k.pDesign, sizeDesign, 1f, 0xFF3D3D4D.toInt(), true, false)
    }

    /** 字段开关查询：fields 里没有该 key 时用 default（老调用方/字段缺省兼容） */
    private fun fieldEnabled(m: WatermarkModel, key: String, default: Boolean): Boolean {
        val fs = m.fields
        if (fs.isEmpty()) return default
        for (i in 0 until fs.size) {
            val f = fs[i]
            if (f.key == key) return f.enabled
        }
        return default
    }

    /** B11b 字段值查询：fields 里没有该 key 时返回空串 */
    private fun fieldValue(m: WatermarkModel, key: String): String {
        val fs = m.fields
        for (i in 0 until fs.size) {
            val f = fs[i]
            if (f.key == key) return f.value
        }
        return ""
    }

    /**
     * B11b/B12 自定义图标：把 emoji 当文字画在默认菱形贴图的**同一 15×15 区域**（面板 10,3 起）内居中。
     * 用 TextPaint 走系统字体，彩色 emoji（API 24+）由 Canvas 直接出彩；颜色对彩色字形无效但兜住单色字形。
     * B12：组合 emoji（ZWJ 序列）字形更宽，先按 14 设计单位试排，超出 15×15 盒子就等比缩小字号再居中。
     */
    private fun drawIconEmoji(c: Canvas, k: Kit, emoji: String, panelTop: Float, scale: Float) {
        val p = k.pIcon
        p.reset()
        p.isAntiAlias = true
        p.color = Color.WHITE
        p.textAlign = Paint.Align.LEFT
        val box = 15f * scale
        var size = 14f * scale
        p.textSize = size
        var w = p.measureText(emoji)
        var fm = p.fontMetrics
        var h = fm.descent - fm.ascent
        if (w > box || h > box) {
            val ratio = minOf(if (w > 0f) box / w else 1f, if (h > 0f) box / h else 1f)
            if (ratio.isFinite() && ratio > 0f && ratio < 1f) {
                size *= ratio
                p.textSize = size
                w = p.measureText(emoji)
                fm = p.fontMetrics
            }
        }
        val cx = (PANEL_LEFT + 10f + 15f / 2f) * scale
        val cy = (panelTop + 3f + 15f / 2f) * scale
        c.drawText(emoji, cx - w / 2f, cy - (fm.ascent + fm.descent) / 2f, p)
    }

    /**
     * 按字词边界分行：中文按字断行；西文优先在空格后断（单词不拆）。宽度单位=传入 paint 的当前字号
     * （即设计单位）。超出 maxLines 时在最后一行末尾加 …。返回实际行数（空文本=1 个空行，保持行距稳定）。
     */
    private fun breakLines(
        src: String,
        maxW: Float,
        maxLines: Int,
        paint: Paint,
        out: Array<String?>
    ): Int {
        if (src.isEmpty()) {
            out[0] = ""
            for (i in 1 until maxLines) out[i] = null
            return 1
        }
        if (paint.measureText(src) <= maxW) {
            out[0] = src
            for (i in 1 until maxLines) out[i] = null
            return 1
        }
        val ellipsisW = paint.measureText("…")
        var line = 0
        var start = 0
        while (line < maxLines) {
            val last = line == maxLines - 1
            val end = fillLine(src, start, if (maxW > 8f) maxW else 8f, paint)
            var endE = end
            if (endE < src.length && last) {
                // 末行仍有剩余：加省略号，必要时从行尾回退字符保证宽度
                var w = paint.measureText(src, 0, endE) - paint.measureText(src, 0, start)
                while (endE > start + 1 && w + ellipsisW > maxW) {
                    endE--
                    w -= paint.measureText(src, endE, endE + 1)
                }
            }
            val ellipsize = endE < src.length && last
            out[line] = if (ellipsize) src.substring(start, endE) + "…" else src.substring(start, endE)
            line++
            start = endE
            if (!last && start < src.length && src[start] == ' ') start++ // 换行处空格不带入下一行
            if (start >= src.length) break
        }
        for (i in line until maxLines) out[i] = null
        return line
    }

    /** 从 start 起填一行到不超过 maxW（宽度单位=设计），返回行尾 exclusive 下标。 */
    private fun fillLine(src: String, start: Int, maxW: Float, paint: Paint): Int {
        var i = start
        var w = 0f
        var lastSpace = -1
        while (i < src.length) {
            val cw = paint.measureText(src, i, i + 1)
            if (w + cw > maxW && i > start) break
            w += cw
            if (src[i] == ' ') lastSpace = i
            i++
        }
        // 西文单词边界：溢出点之前最近的空格后断行（该空格后内容挪到下一行）
        if (i < src.length && lastSpace > start) return lastSpace + 1
        return i
    }

    private fun drawProject(c: Canvas, widthPx: Int, heightPx: Int, m: WatermarkModel) {
        val k = kit()
        val scale = scaleOf(widthPx, heightPx)
        val panelH = projectLayout(k, m) // 填行槽（行序=fields 顺序）并算面板高，与热区同源
        var panelTop = projectPanelBottom(widthPx, heightPx) - panelH
        if (frameBox && panelTop < 0f) panelTop = 0f // 画框制：顶部不越框即可

        fun rect(left: Float, top: Float, w: Float, h: Float): RectF {
            k.r.set(
                (PANEL_LEFT + left) * scale, (panelTop + top) * scale,
                (PANEL_LEFT + left + w) * scale, (panelTop + top + h) * scale
            )
            return k.r
        }

        val fill = k.fill

        // 头部 35 高：wm_bluebg 拉伸 188×35（回退实测色 #3A73C3）
        val blue = bmpBluebg
        if (blue != null) c.drawBitmap(blue, null, rect(0f, 0f, PANEL_W, HEADER_H), fill)
        else { fill.color = 0xFF3A73C3.toInt(); c.drawRect(rect(0f, 0f, PANEL_W, HEADER_H), fill) }

        // 图标 15×15 @ 面板(10,3)：B11b 值非空 → 画该 emoji 文字；空 → 画默认菱形贴图（是否显示只看 enabled）
        if (fieldEnabled(m, WatermarkFieldKeys.ICON, true)) {
            val emoji = fieldValue(m, WatermarkFieldKeys.ICON)
            if (emoji.isNotEmpty()) {
                drawIconEmoji(c, k, emoji, panelTop, scale)
            } else {
                val icon = bmpIcon
                if (icon != null) c.drawBitmap(icon, null, rect(10f, 3f, 15f, 15f), fill)
            }
        }

        // 标题：字号12 bold 白 @(30,2)，B9 由「标题」字段控制显示/隐藏，文字取 model.title
        if (fieldEnabled(m, WatermarkFieldKeys.TITLE, true)) {
            text(k.pTitle, 12f, scale, Color.WHITE, true, false)
            c.drawText(m.title.ifEmpty { "工程记录" }, (PANEL_LEFT + 30f) * scale,
                (panelTop + 2f) * scale - k.pTitle.fontMetrics.top, k.pTitle)
        }

        // 蓝头第二行时间 yyyy.MM.dd HH:mm 受 time 字段控制；B9 去掉「拍摄时间 」前缀只留时间本身
        if (fieldEnabled(m, WatermarkFieldKeys.TIME, true)) {
            text(k.pDate, 10f, scale, Color.WHITE, true, false)
            k.date.time = m.captureTime
            val stamp = (if (m.show24h) k.sdfStamp24 else k.sdfStamp12).format(k.date)
            c.drawText(stamp, (PANEL_LEFT + 30f) * scale,
                (panelTop + 22f) * scale - k.pDate.fontMetrics.top, k.pDate)
        }

        // 表体白底 188×(panelH-35) @ 面板(0,35)：目标矩形 y 拉伸=随内容变高（原版即拉伸贴图）
        val white = bmpWhitebg
        if (white != null) c.drawBitmap(white, null, rect(0f, HEADER_H, PANEL_W, panelH - HEADER_H), fill)
        else { fill.color = 0xFFF8FAFC.toInt(); c.drawRect(rect(0f, HEADER_H, PANEL_W, panelH - HEADER_H), fill) }

        // ---------------- B10 表体（整段显式几何，不再拼旧公式） ----------------
        // 每行 rowTop 严格累加 rowHeight(lines)；标签与值首行共用 baseline = rowTop + BASE_OFF；
        // 下划线 y = rowTop + (lines-1)*LINE_H + UL_OFF（多行块整体下移），再兜一次「文字底缘 + UL_MIN_GAP」防压线。
        text(k.pLabel, 9f, scale, 0xFF3F4F6D.toInt(), true, false)
        text(k.pValue, 9f, scale, 0xFF3D3D4D.toInt(), true, false)
        design(k, 9f)
        val desc = k.pDesign.fontMetrics.descent // 设计单位 descent（只用于防压线兜底）
        var rowTop = BODY_TOP
        for (i in 0 until k.rowCount) {
            val lines = if (k.brkCounts[i] < 1) 1 else k.brkCounts[i]
            val b0 = rowTop + BASE_OFF // 首行 baseline：标签与值完全相同
            drawLabel(c, k, i, b0, panelTop, scale)
            val empty = k.rowVals[i].isNullOrEmpty()
            k.pValue.color = if (empty) 0xFF99A3AE.toInt() else 0xFF3D3D4D.toInt()
            val slot = k.brkLines[i]
            for (j in 0 until lines) {
                val s = slot[j] ?: ""
                c.drawText(
                    s, 0, s.length, (PANEL_LEFT + VALUE_X) * scale,
                    (panelTop + b0 + j * LINE_H) * scale, k.pValue
                )
            }
            // 下划线：固定在 UL_OFF；若字体度量导致文字底缘更靠下，则下移到 文字底缘+UL_MIN_GAP（永不留压线）
            val textBottom = b0 + (lines - 1) * LINE_H + desc
            var ulY = rowTop + (lines - 1) * LINE_H + UL_OFF
            if (ulY < textBottom + UL_MIN_GAP) ulY = textBottom + UL_MIN_GAP
            val lineRect = rect(VALUE_X, ulY, VALUE_W, 1f)
            val line = bmpLine
            if (line != null) c.drawBitmap(line, null, lineRect, fill)
            else { fill.color = 0xFF99A3AE.toInt(); c.drawRect(lineRect, fill) }
            rowTop += rowHeight(lines)
        }
    }

    /**
     * B10 标签绘制：**disperse 疏排**撑满 LABEL_X..LABEL_X+LABEL_W（原版观感），
     * baseline 由调用方给定且与值首行完全相同（不额外加任何偏移）。
     *  - 单字：不疏排，直接左对齐；
     *  - 字宽总和 + (n-1)*1 设计单位 > LABEL_W（自定义长标签）：退化为左对齐 + ellipsize，保证不压值列。
     */
    private fun drawLabel(c: Canvas, k: Kit, i: Int, b0: Float, panelTop: Float, scale: Float) {
        val s = k.rowLabels[i] ?: ""
        val n = s.length
        if (n == 0) return
        val pm = k.pDesign
        val ws = k.widths
        var total = 0f
        for (j in 0 until n) {
            val w = if (j < ws.size) pm.measureText(s, j, j + 1) else 0f
            if (j < ws.size) ws[j] = w
            total += w
        }
        if (n == 1 || n > ws.size || total + (n - 1) > LABEL_W) {
            // 退化：左对齐 + 超宽 ellipsize
            c.drawText(labelText(k, i), (PANEL_LEFT + LABEL_X) * scale, (panelTop + b0) * scale, k.pLabel)
            return
        }
        val gap = (LABEL_W - total) / (n - 1) // 疏排字距：把 (n-1) 个空隙均分剩余宽度
        var x = LABEL_X
        for (j in 0 until n) {
            c.drawText(s, j, j + 1, (PANEL_LEFT + x) * scale, (panelTop + b0) * scale, k.pLabel)
            x += ws[j] + gap
        }
    }

    /**
     * B10 标签退化文本：左对齐；仅在超宽时做一次 ellipsize（结果缓存，文本没变不重算）。
     * 量测用 pDesign（设计单位），不影响 pLabel 的像素字号。
     */
    private fun labelText(k: Kit, i: Int): String {
        val src = k.rowLabels[i] ?: ""
        val cached = k.labelDraw[i]
        if (cached != null && k.labelSrc[i] == src) return cached
        design(k, 9f)
        val out = if (k.pDesign.measureText(src) <= LABEL_W) src
        else TextUtils.ellipsize(src, k.pDesign, LABEL_W, TextUtils.TruncateAt.END).toString()
        k.labelSrc[i] = src
        k.labelDraw[i] = out
        return out
    }

    // ---------------- 经典时间地点（TEMPLATE_SPEC §2） ----------------

    private fun drawClassic(c: Canvas, widthPx: Int, heightPx: Int, m: WatermarkModel) {
        val k = kit()
        val scale = scaleOf(widthPx, heightPx)

        k.date.time = m.captureTime
        val dateStr = k.sdfDay.format(k.date)
        k.calendar.timeInMillis = m.captureTime
        // B8a 字段开关：time=大字时间 / date=日期 / week=星期 / location=定位针+地点（fields 为空时全开=原版行为）
        val timeOn = fieldEnabled(m, WatermarkFieldKeys.TIME, true)
        val dateOn = fieldEnabled(m, WatermarkFieldKeys.DATE, true)
        val weekOn = fieldEnabled(m, WatermarkFieldKeys.WEEK, true) && m.showWeek
        val locOn = fieldEnabled(m, WatermarkFieldKeys.LOCATION, true)
        val flags = (if (timeOn) 1 else 0) or (if (dateOn) 2 else 0) or
            (if (weekOn) 4 else 0) or (if (locOn) 8 else 0)
        val weekStr = if (weekOn)
            "星期" + WEEK_NAMES[k.calendar.get(Calendar.DAY_OF_WEEK) - 1] else null
        val locStr = m.location.ifEmpty { PLACEHOLDER }
        ensureClassicBreak(k, dateStr, weekStr, locStr, flags, dateOn, locOn)

        // 时间 layout 底缘：锚点模式=最底缘元素(单行 pin 底/双行第二行文字底)落锚点线；
        // 无锚点回退旧版基准画布 y=384/480 等比
        val timeBottom = classicTimeBottom(k, widthPx, heightPx)

        // 大字时间 HH:mm（12 小时制为 h:mm a），HelveticaNeue-Light≈sans-serif，44 号白，居中，阴影黑@60% dy1 blur3
        // time 字段关闭则不画（日期行仍贴锚点线，不留空洞）
        if (timeOn) {
            text(k.pTime, 44f, scale, Color.WHITE, false, true)
            k.pTime.textAlign = Paint.Align.CENTER
            val fmTime = k.pTime.fontMetrics
            val frameCenterY = (timeBottom - 27.5f) * scale // 320×55 frame，底缘 timeBottom
            k.date.time = m.captureTime
            c.drawText((if (m.show24h) k.sdfTime24 else k.sdfTime12).format(k.date),
                widthPx / 2f, frameCenterY - (fmTime.ascent + fmTime.descent) / 2f, k.pTime)
        }

        // 日期行 12 号白：日期 + 星期X(showWeek) + 定位针10×15 + 位置文本。
        // B4b：地点超长时整行不超过左右 44 设计边距（可用宽 232）。放得下→单行（与 B3 版式一致）；
        // 放不下→第一行地点截到定位针右侧可用宽，剩余在第二行整块水平居中（≤232，超出 …）。
        text(k.pRow, 12f, scale, Color.WHITE, false, true)
        val fmRow = k.pRow.fontMetrics
        val dateW = k.clDateW * scale
        val weekW = k.clWeekW * scale
        val loc1 = k.clLoc1 ?: ""
        val loc1W = k.clLoc1W * scale
        val loc2 = k.clLoc2
        val twoLine = k.clTwoLine

        // 整行居中：只累计**实际会画**的元素（关掉的字段不占位、不留空洞）；尾部虚间距保留原版口径
        var total = 0f
        if (dateOn) total += dateW + 5f * scale
        if (weekStr != null) total += weekW + 5f * scale
        if (locOn) total += 12f * scale + loc1W
        var x = (widthPx - total) / 2f
        val baseline = (timeBottom + 7.5f) * scale - (fmRow.ascent + fmRow.descent) / 2f

        if (dateOn) { c.drawText(dateStr, x, baseline, k.pRow); x += dateW + 5f * scale }
        if (weekStr != null) { c.drawText(weekStr, x, baseline, k.pRow); x += weekW + 5f * scale }
        if (locOn) {
            val pinRect = RectF(x, timeBottom * scale, x + 10f * scale, (timeBottom + 15f) * scale)
            val pin = bmpPin
            if (pin != null) c.drawBitmap(pin, null, pinRect, k.fill)
            else {
                k.shape.color = 0xFFE23A3A.toInt()
                c.drawCircle(pinRect.centerX(), pinRect.top + 5f * scale, 5f * scale, k.shape)
            }
            x += 10f * scale + 2f * scale
            c.drawText(loc1, 0, loc1.length, x, baseline, k.pRow)

            if (twoLine && loc2 != null && loc2.isNotEmpty()) {
                // 第二行：剩余地点整块水平居中，行距 16
                k.pRow.textAlign = Paint.Align.CENTER
                c.drawText(loc2, 0, loc2.length, widthPx / 2f, baseline + 16f * scale, k.pRow)
            }
        }
    }

    /** 经典 timeBottom（设计单位）：需先调 ensureClassicBreak 以取用缓存的行数/悬垂高度 */
    private fun classicTimeBottom(k: Kit, widthPx: Int, heightPx: Int): Float {
        val scale = scaleOf(widthPx, heightPx)
        val designH = heightPx / scale
        // 日期行底距底缘 28/480 = 5.8% 高（B8a 由 57 下调；预览与成片同一公式）；离屏缩略图沿用旧 384/480 基准
        return if (frameBox) designH * ((DESIGN_H_REF - FRAME_PAD_CLASSIC) / DESIGN_H_REF) - k.clOverhang
        else designH * (384f / DESIGN_H_REF)
    }

    /**
     * 经典地点换行计算（设计单位，scale=1 量宽）：仅日期/星期/地点文本变化时重算，结果缓存在 Kit。
     * 推导：整行居中 x=(320-total)/2，total=链宽+尾部虚位10；右缘约束 x+链宽 ≤ 320-44
     *      ⟺ 链宽 ≤ 242-…（化简后）⟺ chain+loc ≤ 232（chain=日期+星期+10针+2隙，loc 含于链）。
     */
    private fun ensureClassicBreak(
        k: Kit,
        dateStr: String,
        weekStr: String?,
        locStr: String,
        flags: Int,
        dateOn: Boolean,
        locOn: Boolean
    ) {
        if (k.clKeyFlags == flags && k.clKeyDate == dateStr && k.clKeyWeek == weekStr && k.clKeyLoc == locStr) return
        text(k.pRow, 12f, 1f, Color.WHITE, false, false) // 设计单位量宽
        val fm = k.pRow.fontMetrics
        val dateW = if (dateOn) k.pRow.measureText(dateStr) else 0f
        val weekW = if (weekStr != null) k.pRow.measureText(weekStr) + 5f else 0f
        k.clDateW = dateW
        k.clWeekW = weekW
        if (!locOn) {
            // B8a：地点字段关闭 → 不画定位针+地点，最底缘=日期/星期行文字底（仍贴锚点线，不留空洞）
            k.clTwoLine = false
            k.clLoc1 = null
            k.clLoc2 = null
            k.clLoc1W = 0f
            k.clLoc2W = 0f
            k.clOverhang = 7.5f - (fm.ascent + fm.descent) / 2f + fm.descent
            k.clKeyFlags = flags
            k.clKeyDate = dateStr
            k.clKeyWeek = weekStr
            k.clKeyLoc = locStr
            return
        }
        val chain = dateW + weekW + 10f + 2f // 到定位针右侧间隙为止
        val locW = k.pRow.measureText(locStr)
        if (chain + locW <= 232f) { // 单行放得下：真实链宽（不含尾部虚位）≤ 可用宽 232（左右 44 边距）
            k.clTwoLine = false
            k.clLoc1 = locStr
            k.clLoc2 = null
            k.clLoc1W = locW
            k.clLoc2W = 0f
            k.clOverhang = 15f // 单行最底缘=定位针底（timeBottom+15）
        } else {
            val max1 = (232f - chain).coerceAtLeast(8f) // 第一行地点可用宽
            var e1 = fillLine(locStr, 0, max1, k.pRow)
            if (e1 < 1) e1 = 1
            var s2 = e1
            if (s2 < locStr.length && locStr[s2] == ' ') s2++
            if (s2 >= locStr.length) {
                k.clTwoLine = false
                k.clLoc1 = locStr.substring(0, e1)
                k.clLoc1W = k.pRow.measureText(k.clLoc1 ?: "")
                k.clLoc2 = null
                k.clLoc2W = 0f
                k.clOverhang = 15f
            } else {
                var e2 = fillLine(locStr, s2, 232f, k.pRow)
                val full2 = e2 < locStr.length
                var loc2Str = locStr.substring(s2, e2)
                if (full2) {
                    // 第二行也放不下：末尾 …（宽度约束 232）
                    val ellipsisW = k.pRow.measureText("…")
                    var w = k.pRow.measureText(loc2Str)
                    while (e2 > s2 + 1 && w + ellipsisW > 232f) {
                        e2--
                        w -= k.pRow.measureText(locStr, e2, e2 + 1)
                        loc2Str = locStr.substring(s2, e2)
                    }
                    loc2Str += "…"
                }
                k.clTwoLine = true
                k.clLoc1 = locStr.substring(0, e1)
                k.clLoc1W = k.pRow.measureText(k.clLoc1 ?: "")
                k.clLoc2 = loc2Str
                k.clLoc2W = k.pRow.measureText(loc2Str)
                // 双行最底缘=第二行文字底：b2+descent-timeBottom
                k.clOverhang = 7.5f - (fm.ascent + fm.descent) / 2f + 16f + fm.descent
            }
        }
        k.clKeyFlags = flags
        k.clKeyDate = dateStr
        k.clKeyWeek = weekStr
        k.clKeyLoc = locStr
    }

    /** 全模板文字统一阴影：RGBA(0,0,0,0.6)，offset(0,1)，blur 3（设计单位×scale）。 */
    private fun applyShadow(p: Paint, scale: Float) {
        p.setShadowLayer(3f * scale, 0f, 1f * scale, 0x99000000.toInt())
    }

    /** B15/B16 检修场景用语（fields 为空时的老版式兜底标签；行高/面板高由 projectLayout 按行数动态算，MAX_ROWS=13 足够 6 行） */
    private val PROJECT_LABELS = arrayOf("作业区域", "作业内容", "地点", "备注")
    private val WEEK_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")
    private const val PLACEHOLDER = "我在这里"
    /** B9 工程记录空值占位文案（浅色 #99A3AE，字号同值列；参与换行与行高计算） */
    private const val EMPTY_VALUE_HINT = "点击编辑本条内容"
}
