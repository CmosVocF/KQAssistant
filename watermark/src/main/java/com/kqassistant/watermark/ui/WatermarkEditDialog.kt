package com.kqassistant.watermark.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.kqassistant.watermark.AppState
import com.kqassistant.watermark.R
import com.kqassistant.watermark.render.WatermarkTemplates

/**
 * 水印编辑对话框（DESIGN.md 4.3）：标题/施工区域/施工内容/地点/备注。
 * 经典时间地点模板只显示「标题 + 地点/备注」两项字段。
 * 确定 → AppState.updateFields（内存 O(1) 生效）+ 写 wm_prefs 作默认值 + overlay 刷新。
 */
object WatermarkEditDialog {

    fun show(context: Context, onSaved: () -> Unit) {
        val model = AppState.model
        val classic = model.templateId == WatermarkTemplates.ID_CLASSIC

        val rows = ArrayList<Pair<String, EditText>>(5)
        fun add(hintRes: Int, value: String, multiline: Boolean) {
            val et = EditText(context)
            et.setHint(hintRes)
            et.setText(value)
            et.setSingleLine(!multiline)
            if (multiline) {
                et.inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE
                et.minLines = 2
                et.maxLines = 3
            }
            et.setPadding(0, (10 * context.resources.displayMetrics.density).toInt(), 0,
                (10 * context.resources.displayMetrics.density).toInt())
            rows.add(Pair(context.getString(hintRes), et))
        }

        add(R.string.wm_field_title, model.title, false)
        if (!classic) {
            add(R.string.wm_field_work_area, model.workArea, false)
            add(R.string.wm_field_work_content, model.workContent, true)
            // B16「作业项目」：紧跟「作业内容」下面
            add(R.string.wm_field_item_name, model.itemName, false)
        }
        add(R.string.wm_field_location, AppState.editLocation(), false)
        add(R.string.wm_field_remark, model.remark, true)

        val form = LinearLayout(context)
        form.orientation = LinearLayout.VERTICAL
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        form.setPadding(pad, pad, pad, 0)
        for (row in rows) form.addView(row.second)

        val scroll = ScrollView(context)
        scroll.addView(form)

        AlertDialog.Builder(context)
            .setTitle(R.string.wm_edit_title)
            .setView(scroll)
            .setNegativeButton(R.string.wm_cancel, null)
            .setPositiveButton(R.string.wm_ok) { _, _ ->
                val map = HashMap<String, String>(5)
                for (row in rows) map[row.first] = row.second.text.toString().trim()
                val title = map.getValue(context.getString(R.string.wm_field_title))
                val workArea = map[context.getString(R.string.wm_field_work_area)] ?: model.workArea
                val workContent = map[context.getString(R.string.wm_field_work_content)]
                    ?: model.workContent
                val location = map[context.getString(R.string.wm_field_location)] ?: ""
                val remark = map[context.getString(R.string.wm_field_remark)] ?: model.remark
                // apply() 异步落盘，不阻塞主线程
                AppState.updateFields(context, title, workArea, workContent, location, remark)
                if (!classic) {
                    // B16「作业项目」单独落盘（updateFields 不带该字段）
                    AppState.setItemName(context, map[context.getString(R.string.wm_field_item_name)] ?: model.itemName)
                }
                onSaved()
            }
            .show()
    }
}
