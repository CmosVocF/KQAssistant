package com.workcam.maintenance.ui

import android.graphics.Canvas
import android.graphics.Paint
import androidx.recyclerview.widget.RecyclerView

/**
 * 表格行底部横线：每个 item 底部画一条全宽横线（默认 1px #BDBDBD）。
 *
 * 已停用：网格线（横线 + 列竖线）统一由 [GridLineDecoration] 绘制，
 * 保留本类仅作历史参考，不再被任何布局/Activity 使用。
 */
@Deprecated("改用 GridLineDecoration：横线与列竖线一起画，单元格不再画边框背景")
class BottomLineDecoration(
    private val heightPx: Int,
    color: Int
) : RecyclerView.ItemDecoration() {

    private val paint = Paint().apply {
        this.color = color
        isAntiAlias = false
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        for (i in 0 until parent.childCount) {
            val v = parent.getChildAt(i)
            c.drawRect(
                v.left.toFloat(), v.bottom - heightPx.toFloat(),
                v.right.toFloat(), v.bottom.toFloat(), paint
            )
        }
    }
}
