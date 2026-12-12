package com.workcam.maintenance.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * assets/work_items.json 加载与缓存。
 * 文件约 1.4MB / 4292 项，加载在后台线程执行；load 幂等，回调在主线程。
 * 文件不存在时 categories 为空列表，UI 显示"数据未导入"，不崩。
 */
object WorkItemData {

    private const val ASSET_NAME = "work_items.json"

    @Volatile
    private var categories: List<WorkCategory> = emptyList()

    @Volatile
    private var loaded = false

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** 是否已加载完成（含"文件不存在"的空结果） */
    val isLoaded: Boolean get() = loaded

    /** 数据是否可用（已加载且非空） */
    val hasData: Boolean get() = loaded && categories.isNotEmpty()

    fun getCategories(): List<WorkCategory> = categories

    fun getCategory(tableIndex: Int): WorkCategory? =
        categories.getOrNull(tableIndex)

    /** 按 equipment 分组：设备名 -> 该设备下的记录表列表（保持原文件顺序） */
    fun groupedByEquipment(): LinkedHashMap<String, List<WorkCategory>> {
        val map = LinkedHashMap<String, List<WorkCategory>>()
        for (c in categories) {
            map[c.equipment] = (map[c.equipment] ?: emptyList()) + c
        }
        return map
    }

    /**
     * 后台加载一次；onDone 在主线程回调。
     * 已加载过则直接回调。
     */
    fun load(context: Context, onDone: (List<WorkCategory>) -> Unit) {
        if (loaded) {
            main.post { onDone(categories) }
            return
        }
        val app = context.applicationContext
        worker.execute {
            val parsed = try {
                parse(String(app.assets.open(ASSET_NAME).readBytes()))
            } catch (_: Exception) {
                emptyList() // 文件缺失/解析失败：空列表
            }
            synchronized(this) {
                categories = parsed
                loaded = true
            }
            main.post { onDone(parsed) }
        }
    }

    private fun parse(text: String): List<WorkCategory> {
        val arr = JSONArray(text)
        val out = ArrayList<WorkCategory>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val cols = ArrayList<String>()
            o.optJSONArray("columns_cn")?.let { c ->
                for (j in 0 until c.length()) cols.add(c.getString(j))
            }
            val itemsArr = o.optJSONArray("items") ?: JSONArray()
            val items = ArrayList<WorkItem>(itemsArr.length())
            for (j in 0 until itemsArr.length()) {
                val it = itemsArr.optJSONObject(j) ?: JSONObject()
                items.add(
                    WorkItem(
                        seq = it.optString("seq"),
                        area = it.optString("area"),
                        name = it.optString("name"),
                        requirement = it.optString("requirement"),
                        record = it.optString("record"),
                        worker = it.optString("worker"),
                        huYan = it.optString("hu_yan"),
                        zhuanXiang = it.optString("zhuan_xiang"),
                        // docx 合并结构标志（旧 JSON 无这些键 -> 默认 1/0，行为与旧版一致）
                        ab = it.optInt("ab", 1),
                        nb = it.optInt("nb", 1),
                        hb = it.optInt("hb", 1),
                        zb = it.optInt("zb", 1),
                        hd = it.optInt("hd", 0),
                        zd = it.optInt("zd", 0)
                    )
                )
            }
            out.add(
                WorkCategory(
                    workName = o.optString("work_name"),
                    equipment = o.optString("equipment"),
                    tableIndex = out.size,
                    columnsCn = cols,
                    itemCount = o.optInt("item_count", items.size),
                    items = items
                )
            )
        }
        return out
    }
}
