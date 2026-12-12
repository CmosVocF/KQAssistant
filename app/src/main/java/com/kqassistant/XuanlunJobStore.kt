package com.kqassistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 镟轮作业元数据存储：每个作业一个 JSON 文件，放在 App 私有 data 目录：
 *   files/xuanlun/jobs/<jobId>.json
 *   files/xuanlun/jobs/_meta.json   （jobs 之外的全局字段）
 *
 * 与作业水印助手 files/jobs/<id>.json 同一种“一个作业一个文件”的模式，
 * 但目录独立，避免两个模块的 Job schema 混在一起。
 *
 * 旧版本把整份数据存在 SharedPreferences("hrpunch_config"/"xuanlun_data")，
 * 首次访问时自动拆分迁移到文件，然后删除旧 key。
 */
object XuanlunJobStore {

    private const val PREFS = "hrpunch_config"
    private const val OLD_KEY = "xuanlun_data"
    private const val META = "_meta.json"
    private const val MARKER = ".migrated"

    private fun dir(context: Context): File =
        File(context.filesDir, "xuanlun/jobs").apply { mkdirs() }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun safeName(id: String): String =
        id.replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "job" }

    @Synchronized
    fun load(context: Context): String? {
        ensureMigrated(context)
        val d = dir(context)
        val meta = try {
            val f = File(d, META)
            if (f.isFile) JSONObject(f.readText()) else JSONObject()
        } catch (e: Exception) { JSONObject() }
        val jobs = JSONArray()
        val files = d.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != META }
            ?.sortedBy { it.name } ?: emptyList()
        for (f in files) {
            try {
                jobs.put(JSONObject(f.readText()))
            } catch (e: Exception) {
                android.util.Log.w("XuanlunJobStore", "跳过损坏的作业文件 ${f.name}", e)
            }
        }
        meta.put("jobs", jobs)
        // 迁移失败/尚未迁移时兜底读旧 SharedPreferences，避免升级后“作业列表突然空了”
        if (jobs.length() == 0) {
            val old = prefs(context).getString(OLD_KEY, null)
            if (!old.isNullOrBlank()) return old
        }
        return meta.toString()
    }

    @Synchronized
    fun save(context: Context, json: String) {
        ensureMigrated(context)
        val obj = try { JSONObject(json) } catch (e: Exception) { return }
        val jobs = obj.optJSONArray("jobs") ?: return
        val d = dir(context)
        val keep = HashSet<String>()
        for (i in 0 until jobs.length()) {
            val job = jobs.optJSONObject(i) ?: continue
            val id = job.optString("id")
            if (id.isEmpty()) continue
            val name = safeName(id)
            keep.add("$name.json")
            writeAtomic(File(d, "$name.json"), job.toString())
        }
        // 删除已不存在的作业文件（_meta.json 保留）
        d.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != META }
            ?.forEach { f -> if (!keep.contains(f.name)) f.delete() }

        val meta = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "jobs") meta.put(k, obj.opt(k))
        }
        val metaFile = File(d, META)
        if (meta.length() == 0) metaFile.delete() else writeAtomic(metaFile, meta.toString())
    }

    /** 删除单个作业文件（照片由 JSBridge.xuanlunDeleteJob 处理）。 */
    @Synchronized
    fun delete(context: Context, jobId: String) {
        ensureMigrated(context)
        File(dir(context), safeName(jobId) + ".json").delete()
    }

    private fun writeAtomic(target: File, text: String) {
        try {
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                tmp.delete()
            }
        } catch (e: Exception) {
            android.util.Log.w("XuanlunJobStore", "写入失败 ${target.name}", e)
        }
    }

    private fun ensureMigrated(context: Context) {
        val d = dir(context)
        val marker = File(d, MARKER)
        if (marker.exists()) return
        val old = prefs(context).getString(OLD_KEY, null)
        if (!old.isNullOrBlank()) {
            try {
                val obj = JSONObject(old)
                val jobs = obj.optJSONArray("jobs") ?: JSONArray()
                // 已存在的文件不覆盖；只补缺失的作业，防止迁移中断后丢数据
                for (i in 0 until jobs.length()) {
                    val job = jobs.optJSONObject(i) ?: continue
                    val id = job.optString("id")
                    if (id.isEmpty()) continue
                    val f = File(d, safeName(id) + ".json")
                    if (!f.exists()) writeAtomic(f, job.toString())
                }
                val meta = JSONObject()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k != "jobs") meta.put(k, obj.opt(k))
                }
                val metaFile = File(d, META)
                if (meta.length() > 0 && !metaFile.exists()) writeAtomic(metaFile, meta.toString())
            } catch (e: Exception) {
                android.util.Log.w("XuanlunJobStore", "旧数据迁移失败，保留 SharedPreferences", e)
                return // 迁移失败不写 marker，下次再试
            }
        }
        try { marker.createNewFile() } catch (e: Exception) { /* ignore */ }
        prefs(context).edit().remove(OLD_KEY).apply()
    }
}
