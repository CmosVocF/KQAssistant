package com.workcam.maintenance.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.workcam.maintenance.data.WorkItemData
import com.kqassistant.databinding.ActivityTablePreviewBinding

/**
 * 记录表只读预览：WebView + HTML table（TableHtml.build），浏览器原生 rowspan 真合并单元格，
 * 表头 sticky。无拍照槽位、无 JS 桥。
 * （旧的 RecyclerView + ColumnMerge 挖孔方案与 Word 原表不符，已废弃。）
 */
class TablePreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TABLE_INDEX = "table_index"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val b = ActivityTablePreviewBinding.inflate(layoutInflater)
        setContentView(b.root)

        WorkItemData.load(this) {
            val cat = WorkItemData.getCategory(intent.getIntExtra(EXTRA_TABLE_INDEX, -1))
            if (cat == null) {
                b.webTable.visibility = View.GONE
                return@load
            }
            title = cat.workName
            b.webTable.settings.javaScriptEnabled = false
            b.webTable.loadDataWithBaseURL(
                "file:///android_asset/", TableHtml.build(cat, false, null), "text/html", "utf-8", null
            )
        }
    }
}
