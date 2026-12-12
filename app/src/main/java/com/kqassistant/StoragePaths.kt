package com.kqassistant

import android.content.Context
import java.io.File

/**
 * 统一存储布局（外部应用私有目录，无需存储权限；外部不可用时回退内部 filesDir）：
 *
 *   <externalFilesDir>/
 *     xuanlun/
 *       jobs/<jobId>.json         镟轮作业元数据
 *       <jobId>/<section>/<axle>.jpg   镟轮照片
 *       export/<name>.xlsx             镟轮导出中转
 *     works/
 *       jobs/<jobId>.json         作业水印作业元数据
 *       <jobId>/<yyyyMMdd>/<photo>.jpg  作业水印归档照片
 *       export/<name>.xlsx|zip    作业导出中转
 *
 * 内部 filesDir 只保留配置类数据（SharedPreferences 的 kqassistant_config / wm_prefs 等）。
 */
object StoragePaths {

    fun root(context: Context): File =
        (context.getExternalFilesDir(null) ?: context.filesDir).apply { mkdirs() }

    fun xuanlunRoot(context: Context): File =
        File(root(context), "xuanlun").apply { mkdirs() }

    fun xuanlunJobs(context: Context): File =
        File(xuanlunRoot(context), "jobs").apply { mkdirs() }

    fun xuanlunExport(context: Context): File =
        File(xuanlunRoot(context), "export").apply { mkdirs() }

    fun xuanlunJobPhotos(context: Context, jobId: String): File =
        File(xuanlunRoot(context), safeSegment(jobId)).apply { mkdirs() }

    fun worksRoot(context: Context): File =
        File(root(context), "works").apply { mkdirs() }

    fun worksJobs(context: Context): File =
        File(worksRoot(context), "jobs").apply { mkdirs() }

    fun worksJobPhotos(context: Context, jobId: String): File =
        File(worksRoot(context), safeSegment(jobId)).apply { mkdirs() }

    fun worksExport(context: Context): File =
        File(worksRoot(context), "export").apply { mkdirs() }

    /** 路径校验允许的根：外部应用私有根 + 内部 files/cache（配置/缓存）。 */
    fun allowedRoots(context: Context): List<File> {
        val list = ArrayList<File>()
        list.add(root(context))
        list.add(context.filesDir)
        list.add(context.cacheDir)
        return list.mapNotNull {
            try { it.canonicalFile } catch (e: Exception) { null }
        }.distinct()
    }

    fun safeSegment(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "item" }
}
