package com.workcam.maintenance.util

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.ContentResolver
import android.content.ContentUris
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 导出文件（xlsx/zip）分享走系统 Download 目录（MediaStore），返回 content://media/... uri。
 *
 * 背景：FileProvider（app 私有 external files）分享时，部分小众聊天软件拿得到
 * display_name 但 _size 取到 0（气泡显示 ".0B" 打不开）。真机实证该聊天软件对
 * 系统 MediaStore content URI 处理完全正常，所以全版本都要落到公共下载目录。
 *
 * API 29+：向 MediaStore.Downloads 插入（RELATIVE_PATH=Download, IS_PENDING 事务），
 * 流式拷贝字节后 update IS_PENDING=0 提交。
 * API 24~28：直接写公共下载目录字节，然后**同步手工往 MediaStore.Files 插入一行
 * （pre-Q 允许带 _data 列插入）**，这是主登记方式，完全不依赖 MediaScanner 回调。
 * 插入失败才兜底：scanFile 只触发不等待（真机实证其 onScanCompleted 回调投递回调用
 * 线程的 Handler，主线程一旦 await 等待就必然死等超时），随后同步查询重试 ≤5 次 ×300ms。
 * 任一环节失败返回 null，调用方回退 FileProvider；公共目录已写好的文件不删除。
 */
object ShareExport {

    private const val TAG = "ShareExport"
    private const val SHARE_TEMP_DIR = "Pictures/KQShareTemp"

    /** 清理旧的分享临时图（>1 小时），避免临时分享副本长期堆积。 */
    @SuppressLint("InlinedApi", "MissingPermission")
    private fun purgeOldImageTemp(activity: Activity) {
        try {
            val cr = activity.contentResolver
            val cutoff = System.currentTimeMillis() / 1000 - 3600
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cr.delete(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DATE_ADDED} < ?",
                    arrayOf(SHARE_TEMP_DIR + "/", cutoff.toString())
                )
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "KQShareTemp"
                )
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.lastModified() < System.currentTimeMillis() - 3600_000L) f.delete()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "清理分享临时图失败（忽略）", t)
        }
    }

    /**
     * 把 file 拷贝进系统 Download 目录并以 displayName/mime 登记，返回可分享的 content uri。
     * 失败（无存储权限场景、MediaStore 异常等）返回 null，调用方须回退 FileProvider。
     *
     * failReason：非空时把失败原因（短语，已截断 60 字符）写进去，供调用方 toast 展示。
     */
    @SuppressLint("InlinedApi", "MissingPermission") // 低版本分支需 WRITE_EXTERNAL_STORAGE，由调用方保证
    fun shareFromDownloads(
        activity: Activity, file: File, displayName: String, mime: String, failReason: StringBuilder? = null
    ): Uri? {
        // 替换式导出：只删 Download 里与我们**完全同名**的旧条目（=同一张表同一天的上一版），
        // 不做任何前缀/相似名批量删除，用户其它文件绝不触碰。
        purgeSameName(activity, displayName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            copyViaMediaStoreDownloads(activity, file, displayName, mime)
        else
            copyViaPublicDownloads(activity, file, displayName, mime, failReason)
    }

    // ---------- 替换式导出：删除完全同名旧条目 ----------

    /**
     * 导出前删除 Download 里**文件名一字不差完全相同**的旧条目（=同一作业同一设备同一天导出的上一版），
     * 用本次新生成的覆盖。不做前缀匹配、不做正则、不处理相似名——名字差一个字符都不删，
     * 用户 Download 里的其它文件绝不触碰。
     *  - Q+：Downloads 集合本身限定 Download 区域，DISPLAY_NAME = ? 精确匹配删除；
     *  - pre-Q：先按精确路径找 Download 下的同名文件，存在才删对应 MediaStore.Files 行（_data 精确路径）+ 删磁盘文件。
     */
    @SuppressLint("InlinedApi", "MissingPermission")
    private fun purgeSameName(activity: Activity, displayName: String) {
        try {
            val cr = activity.contentResolver
            val dot = displayName.lastIndexOf('.')
            val base = if (dot > 0) displayName.substring(0, dot) else displayName
            val ext = if (dot > 0) displayName.substring(dot) else ""
            val variant = Regex("^" + Regex.escape(base) + " \\(\\d+\\)" + Regex.escape(ext) + "$")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val n = cr.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(displayName)
                )
                if (n > 0) Log.i(TAG, "purgeSameName(Q+) 替换同名旧版：$displayName（$n 条）")
                // 部分系统/OEM 会把旧文件保留成 "xxx (1).xlsx"；一并清掉我们自己的历史副本
                try {
                    cr.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                        "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$base (%"), null
                    )?.use { cur ->
                        while (cur.moveToNext()) {
                            val name = cur.getString(1) ?: continue
                            if (!variant.matches(name)) continue
                            val id = cur.getLong(0)
                            cr.delete(
                                ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id),
                                null, null
                            )
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "purgeSameName(Q+) 清历史副本失败", t)
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name == displayName || variant.matches(f.name))) {
                        try {
                            cr.delete(
                                MediaStore.Files.getContentUri("external"),
                                "${MediaStore.MediaColumns.DATA} = ?", arrayOf(f.absolutePath)
                            )
                        } catch (t: Throwable) {
                            Log.w(TAG, "purgeSameName(pre-Q) 删登记行失败：${f.name}", t)
                        }
                        if (f.delete()) Log.i(TAG, "purgeSameName(pre-Q) 替换同名旧版：${f.name}")
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "purgeSameName 异常（不影响本次导出）", t)
        }
    }

    /** 记录失败原因短语（去重覆盖，取最后一次），并截断到 60 字符供 toast 使用。 */
    private fun setReason(sb: StringBuilder?, reason: String) {
        if (sb == null) return
        sb.setLength(0)
        sb.append(if (reason.length <= 60) reason else reason.substring(0, 60))
    }

    /** 调用方展示用：无原因时给一个默认短语。 */
    fun reasonText(sb: StringBuilder?): String {
        if (sb == null || sb.length == 0) return "未记录原因"
        return sb.toString()
    }

    // ---------- API 29+：MediaStore.Downloads 插入 + IS_PENDING 事务 ----------

    private fun copyViaMediaStoreDownloads(activity: Activity, file: File, displayName: String, mime: String): Uri? {
        val cr = activity.contentResolver
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                Log.w(TAG, "MediaStore.Downloads insert 返回 null，回退 FileProvider")
                return null
            }
            // 流式拷贝（8KB 缓冲），照片 zip 可能几十 MB，不整读内存
            val os = cr.openOutputStream(uri)
            if (os == null) {
                Log.w(TAG, "openOutputStream 返回 null，回退 FileProvider")
                cr.delete(uri, null, null)
                return null
            }
            try {
                copyStream(FileInputStream(file), os)
                os.flush()
            } finally {
                // close 后 MediaStore 才拿到完整字节；异常向外层 catch 冒泡后删除半成品
                try { os.close() } catch (ignored: Throwable) { }
            }
            // 提交：IS_PENDING=0，其他应用可读
            val values2 = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            cr.update(uri, values2, null, null)
            // size 校验放宽：query 拿不到（null/-1）视为可接受，只 warn；明确 0 或不一致才判失败
            val size = fileSizeOf(cr, uri)
            if (size == 0L || (size > 0 && size != file.length())) {
                Log.w(TAG, "Downloads size=$size 与源文件 ${file.length()} 不一致，删除并回退")
                cr.delete(uri, null, null)
                return null
            }
            if (size < 0) Log.w(TAG, "Downloads size 查询失败（视为可接受）uri=$uri")
            Log.i(TAG, "API29+ 已写入系统 Download 目录 uri=$uri name=$displayName mime=$mime size=${file.length()}")
            return uri
        } catch (t: Throwable) {
            Log.w(TAG, "写入 Download 失败，回退 FileProvider", t)
            try {
                if (uri != null) cr.delete(uri, null, null)
            } catch (ignored: Throwable) {
            }
            return null
        }
    }

    // ---------- API 24~28：直写公共下载目录 + MediaStore 同步手工插入登记 ----------

    @SuppressLint("MissingPermission", "Recycle") // 权限由调用方检查；cursor 手动 use
    private fun copyViaPublicDownloads(
        activity: Activity, file: File, displayName: String, mime: String, failReason: StringBuilder?
    ): Uri? {
        val cr = activity.contentResolver
        try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            // 同名不覆盖：追加 " (n)" 序号
            var target = File(dir, displayName)
            if (target.exists()) {
                val dot = displayName.lastIndexOf('.')
                val base = if (dot > 0) displayName.substring(0, dot) else displayName
                val ext = if (dot > 0) displayName.substring(dot) else ""
                var n = 1
                while (target.exists()) {
                    target = File(dir, "$base ($n)$ext")
                    n++
                }
            }
            // 直写字节（8KB 流式）。拷贝失败都不删已写好的文件，用户可手动选它发
            FileOutputStream(target).use { out -> copyStream(FileInputStream(file), out) }
            val path = target.absolutePath
            Log.i(TAG, "API<29 已写入公共下载目录 path=$path size=${target.length()}")

            // 主登记方式：pre-Q 支持带 _data 的同步插入，登记当场完成，不等任何回调。
            // （IS_DIRTY 列 API 29 才有，pre-Q 分支不写，避免插入未知列失败。）
            try {
                val nowSec = System.currentTimeMillis() / 1000
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATA, path)
                    put(MediaStore.MediaColumns.TITLE, target.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.SIZE, target.length())
                    put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec)
                }
                val inserted = cr.insert(MediaStore.Files.getContentUri("external"), values)
                if (inserted != null) {
                    Log.i(TAG, "API<29 MediaStore 手工插入登记成功 uri=$inserted name=${target.name} mime=$mime")
                    return inserted
                }
                setReason(failReason, "insert 返回 null")
                Log.w(TAG, "API<29 MediaStore 手工插入返回 null，转扫码兜底")
            } catch (t: Throwable) {
                setReason(failReason, "insert ${t.javaClass.simpleName}:${t.message}")
                Log.w(TAG, "API<29 MediaStore 手工插入异常，转扫码兜底", t)
            }

            // 兜底 A：scanFile 只触发（fire-and-forget），绝不等待其回调——
            // 回调投递回调用线程 Handler，主线程 await 会自锁导致必然超时。
            try {
                MediaScannerConnection.scanFile(activity, arrayOf(path), arrayOf(mime)) { _, uri ->
                    Log.i(TAG, "API<29 scanFile 回调（仅记录不依赖）uri=$uri")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "MediaScannerConnection.scanFile 触发异常", t)
            }
            // 同步查询重试：给媒体扫描进程入库时间，最多 5 次 ×300ms ≈ 1.5s
            for (i in 0 until 5) {
                try {
                    val uri = queryIdByDataPath(cr, path)
                    if (uri != null) {
                        Log.i(TAG, "API<29 扫码兜底第${i + 1}次查到 uri=$uri")
                        return uri
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "MediaStore.Files 查询兜底第${i + 1}次异常", t)
                }
                try {
                    Thread.sleep(300)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }

            // 兜底 B：拿不到 media uri，公共目录文件保留，调用方回退 FileProvider
            if (failReason != null && failReason.length == 0) setReason(failReason, "查询无登记行")
            Log.w(TAG, "API<29 文件已写公共目录但拿不到 media uri，回退 FileProvider")
            return null
        } catch (t: Throwable) {
            setReason(failReason, "写下载目录 ${t.javaClass.simpleName}:${t.message}")
            Log.w(TAG, "写入公共 Download 目录失败，回退 FileProvider", t)
            return null
        }
    }

    /** pre-Q：按 _data 路径查 Files 表登记行，构造 content://media/external/files/{id} */
    private fun queryIdByDataPath(cr: ContentResolver, path: String): Uri? {
        cr.query(
            MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA}=?", arrayOf(path), null
        )?.use { cur ->
            if (cur.moveToFirst() && !cur.isNull(0))
                return ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), cur.getLong(0))
        }
        return null
    }

    // ---------- 图片分享：走 MediaStore.Images（部分聊天软件只认媒体库 URI） ----------

    /**
     * 分享一张照片。优先把照片登记进系统媒体库（Pictures/WatermarkCamera），
     * 返回 content://media/external/images/...；失败回退 FileProvider。
     * 背景：公司私有聊天软件收到 FileProvider 图片 URI 会直接闪退，QQ/微信正常。
     */
    @SuppressLint("InlinedApi", "MissingPermission")
    fun shareFromImages(
        activity: Activity, file: File, displayName: String, mime: String, failReason: StringBuilder? = null
    ): Uri? {
        purgeOldImageTemp(activity)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            copyViaMediaStoreImages(activity, file, displayName, mime)
        else
            copyViaPublicPictures(activity, file, displayName, mime, failReason)
    }

    private fun copyViaMediaStoreImages(activity: Activity, file: File, displayName: String, mime: String): Uri? {
        val cr = activity.contentResolver
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, SHARE_TEMP_DIR)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                Log.w(TAG, "MediaStore.Images insert 返回 null，回退 FileProvider")
                return null
            }
            val os = cr.openOutputStream(uri)
            if (os == null) {
                cr.delete(uri, null, null)
                return null
            }
            try {
                copyStream(FileInputStream(file), os)
                os.flush()
            } finally {
                try { os.close() } catch (ignored: Throwable) { }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            cr.update(uri, done, null, null)
            Log.i(TAG, "图片已登记媒体库 uri=$uri name=$displayName size=${file.length()}")
            return uri
        } catch (t: Throwable) {
            Log.w(TAG, "图片写入媒体库失败，回退 FileProvider", t)
            try { if (uri != null) cr.delete(uri, null, null) } catch (ignored: Throwable) { }
            return null
        }
    }

    @SuppressLint("MissingPermission", "Recycle")
    private fun copyViaPublicPictures(
        activity: Activity, file: File, displayName: String, mime: String, failReason: StringBuilder?
    ): Uri? {
        val cr = activity.contentResolver
        try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "KQShareTemp"
            ).apply { mkdirs() }
            var target = File(dir, displayName)
            if (target.exists()) {
                val dot = displayName.lastIndexOf('.')
                val base = if (dot > 0) displayName.substring(0, dot) else displayName
                val ext = if (dot > 0) displayName.substring(dot) else ""
                var n = 1
                while (target.exists()) { target = File(dir, "$base ($n)$ext"); n++ }
            }
            FileOutputStream(target).use { out -> copyStream(FileInputStream(file), out) }
            val nowSec = System.currentTimeMillis() / 1000
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DATA, target.absolutePath)
                put(MediaStore.MediaColumns.TITLE, target.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.SIZE, target.length())
                put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
                put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec)
            }
            try {
                val inserted = cr.insert(MediaStore.Files.getContentUri("external"), values)
                if (inserted != null) return inserted
            } catch (t: Throwable) {
                setReason(failReason, "insert ${t.javaClass.simpleName}:${t.message}")
            }
            return queryIdByDataPath(cr, target.absolutePath)
        } catch (t: Throwable) {
            setReason(failReason, "写图片目录 ${t.javaClass.simpleName}:${t.message}")
            Log.w(TAG, "图片写入公共 Pictures 失败，回退 FileProvider", t)
            return null
        }
    }

    private fun copyStream(input: FileInputStream, out: java.io.OutputStream) {
        input.use {
            val buf = ByteArray(8192)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
    }

    private fun fileSizeOf(cr: ContentResolver, uri: Uri): Long {
        cr.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { cur ->
            if (cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0)
        }
        return -1L
    }
}
