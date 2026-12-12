package com.workcam.maintenance.data

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Job 持久化：filesDir/jobs/<id>.json，一个作业实例一个文件，不用 Room。
 */
object JobStore {

    private const val TAG = "JobStore"

    private fun dir(context: Context): File =
        File(context.filesDir, "jobs").apply { mkdirs() }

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

    /** 与 JobDetailActivity.sanitize 同规则：只保留汉字/字母/数字（archives 目录名由它生成） */
    fun sanitizeName(s: String): String =
        s.filter { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF
        }.ifEmpty { "item" }

    /**
     * B：删除作业 = 删 itemStatus 记录的照片文件 → 删该作业的 archives 子目录
     * （仅当没有其他幸存作业认领同名前缀）→ 删 JSON。单文件失败只记日志，不抛出。
     * @param remainingJobs 删除本作业后仍然存在的其它作业（归档目录归属判断用）
     */
    fun deleteJobData(context: Context, job: Job, remainingJobs: List<Job>) {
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
        // 2. archives/<sanitize(workName)>_<yyyyMMdd>/ 子目录（可能跨天多个）；
        //    若其它幸存作业也用同一 workName 前缀，则保留目录（照片已在第 1 步按路径删过自己的）
        try {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            val archives = File(base, "archives")
            val mine = sanitizeName(job.workName) + "_"
            val claimedByOthers = remainingJobs.map { sanitizeName(it.workName) + "_" }
            archives.listFiles()?.forEach { d ->
                if (d.isDirectory && d.name.startsWith(mine) &&
                    claimedByOthers.none { d.name.startsWith(it) }
                ) {
                    val size = dirSize(d)
                    deleteDirQuietly(d)
                    Log.i(TAG, "deleteJobData 删归档目录 ${d.name} 回收 ${size / 1024} KB")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "deleteJobData 删归档目录异常 id=${job.id}", t)
        }
        // 3. JSON
        delete(context, job.id)
    }

    /**
     * 手动"清理无用数据"。archives/ 里不属于任何现存作业的目录（已删作业残留/改名遗留）整个删；
     * export/ 每个命名前缀只保留最新 1 个中转文件。返回回收字节数。
     * 只动应用私有目录（archives/export），不碰公共相册和系统下载目录。
     */
    fun sweepOrphans(context: Context): Long {
        var freed = 0L
        try {
            val jobs = loadAll(context)
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            // archives 孤儿目录：作业列表为空（JSON 丢失）时不清理，避免误删全部照片
            val archives = File(base, "archives")
            val dirs = archives.listFiles()?.filter { it.isDirectory } ?: emptyList()
            val prefixes = jobs.map { sanitizeName(it.workName) + "_" }
            if (jobs.isNotEmpty()) {
                for (name in planArchiveSweep(dirs.map { it.name }, prefixes)) {
                    val d = File(archives, name)
                    freed += dirSize(d)
                    deleteDirQuietly(d)
                }
            }
            // export 中转件：同前缀只留最新
            val export = File(base, "export")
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
                Log.i(TAG, "sweepOrphans 清理完成：回收 ${freed / 1024} KB（archives孤儿=${dirs.size}个候选, export=${files.size}个候选）")
        } catch (t: Throwable) {
            Log.e(TAG, "sweepOrphans 异常", t)
        }
        return freed
    }

    /**
     * 纯函数（可单测）：输入 archives 目录名列表 + 现存作业归属前缀列表（"<sanitize(workName)>_"）
     * → 孤儿目录名。目录名以任一归属前缀开头 = 有主；无人认领 = 待删。
     */
    fun planArchiveSweep(dirNames: List<String>, ownedPrefixes: List<String>): List<String> =
        dirNames.filter { name -> ownedPrefixes.none { name.startsWith(it) } }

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
