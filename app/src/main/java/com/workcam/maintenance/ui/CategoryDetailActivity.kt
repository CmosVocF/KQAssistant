package com.workcam.maintenance.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.workcam.maintenance.data.WorkCategory
import com.workcam.maintenance.data.WorkItemData
import com.kqassistant.databinding.ActivityCategoryLibraryBinding
import com.kqassistant.databinding.ItemTwoLineBinding

/** 类别库第一级：按 equipment（设备大类）分组；顶部搜索按设备名+记录表名实时过滤 */
class CategoryLibraryActivity : AppCompatActivity() {

    private lateinit var b: ActivityCategoryLibraryBinding
    private var allGroups: List<List<WorkCategory>> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCategoryLibraryBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.rvList.layoutManager = LinearLayoutManager(this)

        WorkItemData.load(this) { list ->
            if (list.isEmpty()) {
                b.tvEmpty.visibility = View.VISIBLE
                return@load
            }
            allGroups = WorkItemData.groupedByEquipment().values.toList()
            b.rvList.adapter = TwoLineAdapter(
                ArrayList(allGroups),
                bind = { g, vb ->
                    vb.tvTitle.text = g.first().equipment
                    vb.tvSub.text = g.joinToString("；") { "${it.workName}（${it.itemCount} 项）" }
                },
                onClick = { g ->
                    val ids = IntArray(g.size) { g[it].tableIndex }
                    startActivity(Intent(this, CategoryDetailActivity::class.java)
                        .putExtra(CategoryDetailActivity.EXTRA_TABLE_INDEXES, ids)
                        .putExtra(CategoryDetailActivity.EXTRA_TITLE, g.first().equipment))
                }
            )
            b.etSearch.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b2: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b2: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    @Suppress("UNCHECKED_CAST")
                    filterInto(b.rvList.adapter as TwoLineAdapter<List<WorkCategory>>,
                        s?.toString()?.trim().orEmpty())
                }
            })
        }
    }

    /** 设备名或组内任一记录表名命中即保留该组 */
    private fun filterInto(adapter: TwoLineAdapter<List<WorkCategory>>, q: String) {
        val list = if (q.isEmpty()) allGroups else allGroups.filter { g ->
            g.first().equipment.contains(q, true) ||
                g.any { it.workName.contains(q, true) || it.simpleName.contains(q, true) }
        }
        adapter.replaceAll(list)
    }
}

/** 类别库第二级：某设备下的记录表列表 */
class CategoryDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TABLE_INDEXES = "table_indexes"
        const val EXTRA_TITLE = "title"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val b = ActivityCategoryLibraryBinding.inflate(layoutInflater)
        setContentView(b.root)
        title = intent.getStringExtra(EXTRA_TITLE) ?: "记录表"
        val indexes = intent.getIntArrayExtra(EXTRA_TABLE_INDEXES) ?: IntArray(0)
        b.rvList.layoutManager = LinearLayoutManager(this)

        WorkItemData.load(this) {
            val cats = indexes.map { WorkItemData.getCategory(it) }.filterNotNull()
            if (cats.isEmpty()) {
                b.tvEmpty.visibility = View.VISIBLE
                b.tvEmpty.text = "类别数据不可用"
                return@load
            }
            b.rvList.adapter = TwoLineAdapter(
                cats,
                bind = { c, vb ->
                    vb.tvTitle.text = c.workName
                    vb.tvSub.text = "${c.itemCount} 个检查项目 · 点击查看表格"
                },
                onClick = { c ->
                    startActivity(Intent(this, TablePreviewActivity::class.java)
                        .putExtra(TablePreviewActivity.EXTRA_TABLE_INDEX, c.tableIndex))
                }
            )
        }
    }
}

/** 通用两行列表适配器（类别库两级共用） */
private class TwoLineAdapter<T>(
    private var items: List<T>,
    private val bind: (T, ItemTwoLineBinding) -> Unit,
    private val onClick: (T) -> Unit
) : RecyclerView.Adapter<TwoLineAdapter<T>.VH>() {

    fun replaceAll(list: List<T>) {
        items = list
        notifyDataSetChanged()
    }

    inner class VH(val vb: ItemTwoLineBinding) : RecyclerView.ViewHolder(vb.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemTwoLineBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        bind(item, holder.vb)
        holder.itemView.setOnClickListener { onClick(item) }
    }
}
