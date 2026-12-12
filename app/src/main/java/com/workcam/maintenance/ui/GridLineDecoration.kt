package com.workcam.maintenance.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * 表格列宽权重 14/18/42/13/13（合计 99）。
 * 行布局（row_item_photo / row_item_preview）与表头（view_table_header）用的是同一套权重，
 * 因此按权重累加算出的列分界 x 在表头和每一行上都完全对齐，竖线跨行贯通。
 */
object TableGrid {

    private val WEIGHTS = intArrayOf(14, 18, 42, 13, 13)
    private const val TOTAL = 99

    /** 返回 4 条列分界线的 x 坐标（不含左右外边缘），left/right 为表格可用宽度的左右边界 */
    fun boundaries(left: Int, right: Int): IntArray {
        val w = (right - left).toFloat()
        val out = IntArray(WEIGHTS.size - 1)
        var cum = 0
        for (i in 0 until WEIGHTS.size - 1) {
            cum += WEIGHTS[i]
            out[i] = left + Math.round(w * cum / TOTAL.toFloat())
        }
        return out
    }
}

/**
 * 表格网格线统一由本 Decoration 绘制（单元格自身不再画任何边框背景，全部 wrap_content）：
 *  1) 每个 item 底部画 1px 全宽横线（最后一行也画），行与行之间连续；
 *  2) 按权重累加算出 4 条列分界 x，在每个 item 的高度范围内画 1px 竖线；
 *  3) 不画顶线——第一行上方由表头 + 表头底部 2px 深色线压住。
 */
class GridLineDecoration(
    private val lineThickness: Int = 1,
    lineColor: Int = 0xFFBDBDBD.toInt()
) : RecyclerView.ItemDecoration() {

    private val paint = Paint().apply {
        color = lineColor
        isAntiAlias = false
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        for (i in 0 until parent.childCount) {
            val v = parent.getChildAt(i)
            // 底部横线：全宽贯通
            c.drawRect(
                v.left.toFloat(),
                (v.bottom - lineThickness).toFloat(),
                v.right.toFloat(),
                v.bottom.toFloat(),
                paint
            )
            // 列分界竖线：整个 item 高度范围
            val xs = TableGrid.boundaries(v.left, v.right)
            val top = v.top.toFloat()
            val bottom = v.bottom.toFloat()
            for (x in xs) {
                c.drawRect(x.toFloat(), top, (x + lineThickness).toFloat(), bottom, paint)
            }
        }
    }
}

/**
 * 表头用的格线视图：覆盖在表头 LinearLayout 之上，按同一套权重画 4 条贯穿表头全高的竖线。
 * 这样表头 cell 只需 wrap_content（不会有 match_parent 被撑高的风险），
 * 也不会因为某个表头标题换行导致各 cell 高度不等、底部边框错位形成灰带。
 */
class GridLineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint().apply {
        color = 0xFF9E9E9E.toInt()
        isAntiAlias = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val xs = TableGrid.boundaries(0, width)
        val h = height.toFloat()
        for (x in xs) {
            canvas.drawRect(x.toFloat(), 0f, (x + 1).toFloat(), h, paint)
        }
    }
}
