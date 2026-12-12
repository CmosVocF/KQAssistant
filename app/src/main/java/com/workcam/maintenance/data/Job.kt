package com.workcam.maintenance.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 一次"作业实例"。items 状态按检查项目数组下标 index 记录（仅存有状态的项，
 * item_count 可达 167，空项不落盘）。
 */
data class Job(
    val id: String,
    val tableIndex: Int,        // 对应 WorkItemData 类别下标（类别库可能更新，读不到则显示 workName 兜底）
    val workName: String,       // 冗余存一份类别名
    var worker: String,         // 作业人
    var workArea: String = "",  // 作业区域（用户手填：检修库/洗车库等；老 job 无此字段读出空串）
    var deviceNo: String = "",  // 设备编号（选填：如"3号"/"032"；空=水印与导出文件名都不出现；老 job 读出空串）
    var location: String,       // 作业地点
    var planTime: String,       // 时间字符串 yyyy-MM-dd HH:mm
    var note: String,           // 备注
    val itemStatus: MutableMap<Int, ItemStatus> = mutableMapOf()
) {
    /** 某项目某槽位（0=互验 1=专项验）的拍照状态 */
    class ItemStatus(
        var huYanPhoto: String? = null,
        var huYanAt: String? = null,
        var zhuanXiangPhoto: String? = null,
        var zhuanXiangAt: String? = null
    )

    /** 需要拍照的槽位总数（完成进度分母）：按类别去重后的要求数统计 */
    fun totalSlots(cat: WorkCategory): Int = cat.photoSlots.size

    /** 已拍照槽位数（完成进度分子） */
    fun doneSlots(): Int = itemStatus.values.sumOf {
        (if (it.huYanPhoto != null) 1 else 0) + (if (it.zhuanXiangPhoto != null) 1 else 0)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("table_index", tableIndex)
        put("work_name", workName)
        put("worker", worker)
        put("work_area", workArea)
        put("device_no", deviceNo)
        put("location", location)
        put("plan_time", planTime)
        put("note", note)
        val arr = JSONArray()
        for ((idx, s) in itemStatus) {
            if (s.huYanPhoto == null && s.zhuanXiangPhoto == null) continue
            arr.put(JSONObject().apply {
                put("index", idx)
                s.huYanPhoto?.let { put("hu_yan_photo", it); put("hu_yan_at", s.huYanAt ?: "") }
                s.zhuanXiangPhoto?.let { put("zhuan_xiang_photo", it); put("zhuan_xiang_at", s.zhuanXiangAt ?: "") }
            })
        }
        put("items", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): Job {
            val job = Job(
                id = o.optString("id"),
                tableIndex = o.optInt("table_index", -1),
                workName = o.optString("work_name"),
                worker = o.optString("worker"),
                workArea = o.optString("work_area"),
                deviceNo = o.optString("device_no"),
                location = o.optString("location"),
                planTime = o.optString("plan_time"),
                note = o.optString("note")
            )
            val arr = o.optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val idx = e.optInt("index", -1)
                if (idx < 0) continue
                val s = ItemStatus(
                    huYanPhoto = e.optString("hu_yan_photo").takeIf { it.isNotEmpty() },
                    huYanAt = e.optString("hu_yan_at").takeIf { it.isNotEmpty() },
                    zhuanXiangPhoto = e.optString("zhuan_xiang_photo").takeIf { it.isNotEmpty() },
                    zhuanXiangAt = e.optString("zhuan_xiang_at").takeIf { it.isNotEmpty() }
                )
                job.itemStatus[idx] = s
            }
            return job
        }
    }
}
