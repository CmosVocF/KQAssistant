package com.workcam.maintenance.data

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Job 持久化：外部应用私有目录 works/jobs/<id>.json，一个作业实例一个文件，不用 Room。
 */
object JobStore {

    private const val TAG = "JobStore"

    private fun dir(context: Context): File = com.kqassistant.StoragePaths.worksJobs(context)

    /** 全部作业，按文件名（创建时 UUID 无时序）→ 按 planTime 字符串倒序不稳，改用 lastModified 倒序 */
    fun loadAll(context: Context): List<Job> {
        val files = dir(context).listFiles { f -> f.name.endsWith(".json") } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }.mapNotNull { f ->
            try {
                Job.fromJson(JSONObject(f.readText()))
            } catch (_: Exception) {
                null
            }
        }
    }

    fun findById(context: Context, id: String): Job? = try {
        val f = File(dir(context), "$id.json")
        if (f.exists()) Job.fromJson(JSONObject(f.readText())) else null
    } catch (t: Throwable) {
        Log.e(TAG, "findById 解析失败 id=$id", t)
        null
    }

    fun save(context: Context, job: Job) {
        try {
            File(dir(context), "${job.id}.json").writeText(job.toJson().toString())
        } catch (t: Throwable) {
            Log.e(TAG, "save 失败 id=${job.id} statusCount=${job.itemStatus.size}", t)
        }
    }

    fun delete(context: Context, id: String) {
        File(dir(context), "$id.json").delete()
    }

    fun newId(): String = UUID.randomUUID().toString()

    // ---------- 照片/归档连带删除与孤儿清扫 ----------

    /**
     * 删除作业 = 删 itemStatus 记录的照片文件 → 删 works/<jobId>/ 整个照片目录 → 删 JSON。
     * 单文件失败只记日志，不抛出。
     */
    fun deleteJobData(context: Context, job: Job) {
        // 1. 照片文件（JSON 里记录的归档件路径）
        try {
            for (s in job.itemStatus.values) {
                s ?: continue
                deleteFileQuietly(s.huYanPhoto)
                deleteFileQuietly(s.zhuanXiangPhoto)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "deleteJobData 删照片异常 id=${job.id}", t)
        }
        // 2. works/<jobId>/ 照片目录（按作业 ID 独立，不存在共享归属问题）
        try {
            val photos = com.kqassistant.StoragePaths.worksJobPhotos(context, job.id)
            if (photos.exists()) {
                val size = dirSize(photos)
                deleteDirQuietly(photos)
                Log.i(TAG, "deleteJobData 删照片目录 ${photos.name} 回收 ${size / 1024} KB")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "deleteJobData 删照片目录异常 id=${job.id}", t)
        }
        // 3. JSON
        delete(context, job.id)
    }

    /**
     * 手动"清理无用数据"：works/ 下不属于任何现存作业的作业目录整个删；
     * works/export/ 每个命名前缀只保留最新 1 个中转文件。返回回收字节数。
     * 只动应用私有目录（works/），不碰公共相册和系统下载目录。
     */
    fun sweepOrphans(context: Context): Long {
        var freed = 0L
        try {
            val jobs = loadAll(context)
            val works = com.kqassistant.StoragePaths.worksRoot(context)
            val dirs = works.listFiles()
                ?.filter { it.isDirectory && it.name != "jobs" && it.name != "export" }
                ?: emptyList()
            // 作业列表为空（JSON 丢失）时不清理，避免误删全部照片
            if (jobs.isNotEmpty()) {
                val ids = jobs.map { it.id }.toSet()
                for (d in dirs) {
                    if (ids.contains(d.name)) continue
                    freed += dirSize(d)
                    deleteDirQuietly(d)
                }
            }
            // export 中转件：同前缀只留最新
            val export = com.kqassistant.StoragePaths.worksExport(context)
            val files = export.listFiles()?.filter { it.isFile } ?: emptyList()
            val mods = HashMap<String, Long>()
            files.forEach { mods[it.name] = it.lastModified() }
            for (name in planExportSweep(files.map { it.name }, mods)) {
                val f = File(export, name)
                freed += f.length()
                if (!f.delete()) Log.w(TAG, "sweepOrphans 删 export 失败 $name")
            }
            // 相机/图片插件临时文件：只清 30 分钟前的
            val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
            File(context.cacheDir, "pictures").listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    freed += f.length()
                    if (!f.delete()) Log.w(TAG, "sweepOrphans 删缓存照片失败 ${f.name}")
                }
            }
            if (freed > 0)
                Log.i(TAG, "sweepOrphans 清理完成：回收 ${freed / 1024} KB（作业目录=${dirs.size}个候选, export=${files.size}个候选）")
        } catch (t: Throwable) {
            Log.e(TAG, "sweepOrphans 异常", t)
        }
        return freed
    }

    /**
     * 纯函数（可单测）：输入 export 文件名列表 + name→lastModified → 待删文件名。
     * 按「前缀 + 扩展名」分组（前缀 = 去掉 _yyyyMMdd 日期后缀的名字），每组只留 lastModified 最新 1 个；
     * 不符合 _yyyyMMdd 命名模式的文件（不是我们的导出件）一律不动。
     */
    fun planExportSweep(fileNames: List<String>, lastModified: Map<String, Long>): List<String> {
        val groups = HashMap<String, MutableList<String>>()
        for (n in fileNames) {
            val dot = n.lastIndexOf('.')
            if (dot <= 0) continue
            val base = n.substring(0, dot)
            val ext = n.substring(dot)
            val m = Regex("^(.*)_\\d{8}$").find(base) ?: continue
            groups.getOrPut(m.groupValues[1] + ext) { ArrayList() }.add(n)
        }
        val doomed = ArrayList<String>()
        for ((_, list) in groups) {
            if (list.size <= 1) continue
            val newest = list.maxByOrNull { lastModified[it] ?: 0L }
            doomed.addAll(list.filter { it != newest })
        }
        return doomed
    }

    private fun deleteFileQuietly(path: String?) {
        if (path.isNullOrEmpty()) return
        try {
            val f = File(path)
            if (f.isFile && !f.delete()) Log.w(TAG, "删照片失败 $path")
        } catch (t: Throwable) {
            Log.w(TAG, "删照片异常 $path", t)
        }
    }

    private fun deleteDirQuietly(d: File) {
        try {
            if (!d.deleteRecursively()) Log.w(TAG, "删目录不完整 ${d.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "删目录异常 ${d.absolutePath}", t)
        }
    }

    private fun dirSize(d: File): Long {
        var sum = 0L
        try {
            d.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        } catch (t: Throwable) { /* ignore */ }
        return sum
    }
}
