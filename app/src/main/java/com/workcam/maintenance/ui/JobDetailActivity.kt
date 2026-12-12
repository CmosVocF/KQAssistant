package com.workcam.maintenance.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.kqassistant.watermark.WatermarkCamera
import com.workcam.maintenance.data.Job
import com.workcam.maintenance.data.JobStore
import com.workcam.maintenance.data.PhotoReq
import com.workcam.maintenance.data.PhotoSlot
import com.workcam.maintenance.data.WorkCategory
import com.workcam.maintenance.data.WorkItemData
import com.kqassistant.databinding.ActivityJobDetailBinding
import com.workcam.maintenance.util.PhotosZipWriter
import com.workcam.maintenance.util.ShareExport
import com.workcam.maintenance.util.XlsxWriter
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 作业详情：信息卡片 + 检修记录表（WebView + HTML table，TableHtml.build，rowspan 真合并单元格）。
 * 拍照要求按"检查位置区域"去重（WorkCategory.photoSlots），一区同一要求只一个槽位。
 * HTML 内槽位 div onclick="app.tap(i,t)" 走 JS 桥调起水印相机（engineering_record 模板），
 * 回传照片归档并更新 Job，再用 evaluateJavascript("setSlot(...)") 局部更新缩略图（不整表重建）。
 * （旧的 RecyclerView + ColumnMerge 挖孔"假合并"方案与 Word 原表不符，已废弃。）
 */
class JobDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_JOB_ID = "job_id"
        private const val TAG = "JobDetail"
        private const val SLOT_HUYAN = 0
        private const val SLOT_ZX = 1
        private const val MENU_EDIT = 10
        private const val MENU_EXPORT = 11
        private const val MENU_ZIP = 12
    }

    private lateinit var b: ActivityJobDetailBinding
    private lateinit var job: Job
    private var cat: WorkCategory? = null
    private var pendingPair: Pair<Int, Int>? = null   // (index, slot) 兜底对号
    private val slotMap = HashMap<Int, PhotoSlot>()   // itemIndex*2+slot -> 去重槽位

    /** API<29 写公共下载目录需要的 WRITE_EXTERNAL_STORAGE：待授权后继续执行的导出动作 */
    private var pendingExport: Runnable? = null
    private val writeStoragePerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingExport
        pendingExport = null
        if (action == null) return@registerForActivityResult
        if (!granted) {
            Log.i(TAG, "WRITE_EXTERNAL_STORAGE 被拒绝，ShareExport 将返回 null 回退 FileProvider")
            Toast.makeText(this, "存储权限被拒绝，将使用应用内目录分享", Toast.LENGTH_SHORT).show()
        }
        action.run()
    }

    /** API 29+ 走 scoped storage 无需权限；API 24~28 先确保 WRITE_EXTERNAL_STORAGE 再执行导出 */
    private fun withStoragePermissionThen(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
            return
        }
        pendingExport = Runnable(action)
        writeStoragePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** JS 桥：HTML 里 onclick="app.tap(index,slot)" -> 主线程。已有照片弹菜单，无照片直接调相机 */
    inner class JsBridge {
        @JavascriptInterface
        fun tap(index: Int, slot: Int) {
            runOnUiThread {
                if (slotPhotoPath(index, slot) == null) launchCamera(index, slot)
                else showSlotMenu(index, slot)
            }
        }
    }

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val pair = pendingPair
        pendingPair = null
        if (res.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        try {
            val data = res.data
            val path = data?.extras?.getString(WatermarkCamera.RESULT_PHOTO_PATH)
            if (path.isNullOrEmpty() || !File(path).exists()) {
                Toast.makeText(this, "未收到照片", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val tag = data.extras?.getString(WatermarkCamera.RESULT_REQUEST_TAG)
            val idx = if (pair != null) pair.first else tag?.substringBefore("-")?.toIntOrNull() ?: -1
            val slot = if (pair != null) pair.second else tag?.substringAfter("-")?.toIntOrNull() ?: -1
            if (idx < 0 || slot < 0) return@registerForActivityResult
            onPhotoCaptured(idx, slot, path)
        } catch (t: Throwable) {
            Log.e(TAG, "拍照回传处理失败 pair=$pair", t)
            Toast.makeText(this, "照片处理失败：${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityJobDetailBinding.inflate(layoutInflater)
        setContentView(b.root)

        val id = intent.getStringExtra(EXTRA_JOB_ID).orEmpty()
        job = JobStore.findById(this, id) ?: run {
            Log.e(TAG, "job 不存在 id=$id")
            finish(); return
        }
        title = "作业详情"
        bindHeader()

        b.webTable.settings.apply {
            javaScriptEnabled = true
            // API30+ 默认 false，槽位缩略图是 file:// 的 <img>，必须显式开启
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        b.webTable.addJavascriptInterface(JsBridge(), "app")
        WorkItemData.load(this) {
            cat = WorkItemData.getCategory(job.tableIndex)
            if (cat == null) {
                Toast.makeText(this, "该作业对应的类别数据缺失", Toast.LENGTH_SHORT).show()
                return@load
            }
            buildSlotMap()
            loadTable()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从编辑页返回：重新读 Job 刷新信息卡片
        if (::job.isInitialized) {
            JobStore.findById(this, job.id)?.let {
                job = it
                bindHeader()
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_EDIT, 0, "编辑")
        menu.add(0, MENU_EXPORT, 1, "导出专项验记录表")
        menu.add(0, MENU_ZIP, 2, "导出照片打包")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_EDIT) {
            startActivity(Intent(this, NewJobActivity::class.java)
                .putExtra(NewJobActivity.EXTRA_EDIT_JOB_ID, job.id))
            return true
        }
        if (item.itemId == MENU_EXPORT) {
            withStoragePermissionThen { exportZxXlsx() }
            return true
        }
        if (item.itemId == MENU_ZIP) {
            withStoragePermissionThen { exportPhotosZip() }
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** 导出"专项验记录表"xlsx 到 getExternalFilesDir("export") 并唤起系统分享 */
    private fun exportZxXlsx() {
        val c = cat ?: run {
            Toast.makeText(this, "该作业对应的类别数据缺失", Toast.LENGTH_SHORT).show(); return
        }
        val slots = c.photoSlots.filter { it.slotType == SLOT_ZX }.sortedBy { it.itemIndex }
        if (slots.isEmpty()) {
            Toast.makeText(this, "该作业没有专项验拍照项目", Toast.LENGTH_SHORT).show()
            return
        }
        val device = c.equipment.ifBlank { c.simpleName }
        try {
            val rows = ArrayList<XlsxWriter.Row>()
            val images = ArrayList<XlsxWriter.ImageSpec>()
            for ((n, ps) in slots.withIndex()) {
                val std = PhotoReq.strip(c.items[ps.itemIndex].requirement)
                rows.add(XlsxWriter.Row(n + 1, ps.label, std, "√"))
                val p = job.itemStatus[ps.itemIndex]?.zhuanXiangPhoto
                if (!p.isNullOrEmpty()) {
                    val f = File(p)
                    if (f.isFile) {
                        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(p, o)
                        if (o.outWidth > 0 && o.outHeight > 0)
                            images.add(XlsxWriter.ImageSpec(2 + n, f, o.outWidth, o.outHeight))
                    }
                }
            }
            // 文件名 = 表名_设备[_设备编号]_yyyyMMdd：当天重复导出完全同名 → 精确替换上一份。
            // 设备编号填了才拼进名字（区分三台同名设备），没填不出现。
            val stamp = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
            val noSeg = if (job.deviceNo.isBlank()) "" else "_${sanitize(job.deviceNo)}"
            val dir = getExternalFilesDir("export") ?: filesDir
            dir.mkdirs()
            val out = File(dir, "专项验记录表_${sanitize(device)}${noSeg}_$stamp.xlsx")
            XlsxWriter.write(out, "电客车/工程车/工艺设备专项验记录表（$device）", rows, images)

            val mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            // 优先走系统 Download 目录（MediaStore），小众聊天软件对 FileProvider URI 取 size=0
            val reason = StringBuilder()
            val dlUri = ShareExport.shareFromDownloads(this, out, out.name, mime, reason)
            val uri = dlUri ?: FileProvider.getUriForFile(this, packageName + WatermarkCamera.FILEPROVIDER_SUFFIX, out)
            Log.i(TAG, "专项验记录表分享渠道=" + (if (dlUri != null) "MediaStoreDownloads" else "FileProvider") + " uri=$uri")
            // 已成功复制到 Download：立即删除应用私有目录里的中转副本。
            // 接收方拿到的是 Download 的 media URI，不依赖中转文件；仅在回退 FileProvider 时必须保留。
            if (dlUri != null) deleteTransferQuietly(out)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享专项验记录表"))
            Toast.makeText(this,
                if (dlUri != null) "已保存到系统下载目录并唤起分享"
                else "已通过应用目录分享（下载登记失败：${ShareExport.reasonText(reason)}）",
                Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Log.e(TAG, "导出专项验记录表失败", t)
            Toast.makeText(this, "导出失败：${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 把本作业全部已拍照片打成 zip（顶层两个文件夹 互验/ 与 专项验/）并分享 */
    private fun exportPhotosZip() {
        val c = cat ?: run {
            Toast.makeText(this, "该作业对应的类别数据缺失", Toast.LENGTH_SHORT).show(); return
        }
        val entries = ArrayList<PhotosZipWriter.Entry>()
        val total = maxOf(c.items.size, (job.itemStatus.keys.maxOrNull() ?: -1) + 1)
        for (i in 0 until total) {
            val s = job.itemStatus[i] ?: continue
            val fallback = c.items.getOrNull(i)?.name ?: "项目${i + 1}"
            val nameNo = String.format(Locale.CHINA, "%03d", i + 1)
            s.huYanPhoto?.let { p ->
                val f = File(p)
                if (f.isFile) {
                    val label = sanitize(slotMap[i * 2 + SLOT_HUYAN]?.label ?: fallback)
                    entries.add(PhotosZipWriter.Entry("互验/${nameNo}_${label}.jpg", f))
                }
            }
            s.zhuanXiangPhoto?.let { p ->
                val f = File(p)
                if (f.isFile) {
                    val label = sanitize(slotMap[i * 2 + SLOT_ZX]?.label ?: fallback)
                    entries.add(PhotosZipWriter.Entry("专项验/${nameNo}_${label}.jpg", f))
                }
            }
        }
        if (entries.isEmpty()) {
            Toast.makeText(this, "该作业还没有已拍照片", Toast.LENGTH_SHORT).show()
            return
        }
        val device = c.equipment.ifBlank { c.simpleName }
        try {
            // 同上：表名_设备[_设备编号]_yyyyMMdd，当天重复导出同名精确替换
            val stamp = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
            val noSeg = if (job.deviceNo.isBlank()) "" else "_${sanitize(job.deviceNo)}"
            val dir = getExternalFilesDir("export") ?: filesDir
            dir.mkdirs()
            val out = File(dir, "照片打包_${sanitize(device)}${noSeg}_$stamp.zip")
            PhotosZipWriter.write(out, entries)

            val mime = "application/zip"
            // 优先走系统 Download 目录（MediaStore），小众聊天软件对 FileProvider URI 取 size=0
            val reason = StringBuilder()
            val dlUri = ShareExport.shareFromDownloads(this, out, out.name, mime, reason)
            val uri = dlUri ?: FileProvider.getUriForFile(this, packageName + WatermarkCamera.FILEPROVIDER_SUFFIX, out)
            Log.i(TAG, "照片压缩包分享渠道=" + (if (dlUri != null) "MediaStoreDownloads" else "FileProvider") + " uri=$uri")
            if (dlUri != null) deleteTransferQuietly(out) // 同上：Download 成功后中转件即删
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享照片压缩包"))
            Toast.makeText(this,
                if (dlUri != null) "已保存到系统下载目录并唤起分享（${entries.size} 张照片）"
                else "已通过应用目录分享（${entries.size} 张照片，下载登记失败：${ShareExport.reasonText(reason)}）",
                Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Log.e(TAG, "导出照片打包失败", t)
            Toast.makeText(this, "打包失败：${t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 导出件成功复制到 Download 后删除应用私有 export/ 目录里的中转副本（只动自家文件） */
    private fun deleteTransferQuietly(f: File) {
        try {
            if (f.isFile && f.delete()) Log.i(TAG, "已删中转件 ${f.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "删中转件异常 ${f.name}", t)
        }
    }

    private fun bindHeader() {
        b.tvWorkName.text = job.workName
        b.tvInfo.text = "作业人：${job.worker}    区域：${job.workArea}    地点：${job.location}\n日期：${job.planTime}" +
            if (job.note.isNotEmpty()) "\n备注：${job.note}" else ""
        updateProgress()
    }

    private fun updateProgress() {
        val total = cat?.photoSlots?.size ?: 0
        val done = job.doneSlots()
        b.tvProgress.text = if (total > 0) "拍照进度 $done/$total" else "拍照进度 $done 张"
    }

    // ---------- 拍照 ----------

    /** 取槽位当前已归档照片路径（无则 null）。弹窗存续期间按 index/slot 现取，不缓存旧路径 */
    private fun slotPhotoPath(index: Int, slot: Int): String? {
        val s = job.itemStatus[index] ?: return null
        val p = if (slot == SLOT_HUYAN) s.huYanPhoto else s.zhuanXiangPhoto
        return if (!p.isNullOrEmpty() && File(p).exists()) p else null
    }

    /** 已拍槽位点击菜单：重新拍照 / 查看预览 / 分享图片（index、slot 由闭包捕获，不串行错位） */
    private fun showSlotMenu(index: Int, slot: Int) {
        val options = arrayOf("重新拍照", "查看预览", "分享图片")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("该槽位已有照片")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> launchCamera(index, slot)   // 归档 copyTo(overwrite=true) 替换旧图，setSlot 局部刷新
                    1 -> viewSlotPhoto(index, slot)
                    2 -> shareSlotPhoto(index, slot)
                }
            }
            .show()
    }

    /** 系统默认查看器打开归档照片（不加 chooser） */
    private fun viewSlotPhoto(index: Int, slot: Int) {
        val path = slotPhotoPath(index, slot)
        if (path == null) { Toast.makeText(this, "照片文件不存在", Toast.LENGTH_SHORT).show(); return }
        try {
            val uri = FileProvider.getUriForFile(this, packageName + WatermarkCamera.FILEPROVIDER_SUFFIX, File(path))
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "没有可查看图片的应用", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e(TAG, "查看照片失败 path=$path", e)
            Toast.makeText(this, "查看照片失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 分享归档照片（优先媒体库 URI，避免部分聊天软件解析 FileProvider 图片时闪退） */
    private fun shareSlotPhoto(index: Int, slot: Int) {
        val path = slotPhotoPath(index, slot)
        if (path == null) { Toast.makeText(this, "照片文件不存在", Toast.LENGTH_SHORT).show(); return }
        try {
            val f = File(path)
            val reason = StringBuilder()
            val mediaUri = ShareExport.shareFromImages(this, f, f.name, "image/jpeg", reason)
            val uri = mediaUri ?: FileProvider.getUriForFile(
                this, packageName + WatermarkCamera.FILEPROVIDER_SUFFIX, f
            )
            if (mediaUri == null) {
                Log.w(TAG, "图片媒体库通道失败：${ShareExport.reasonText(reason)}")
                Toast.makeText(this, "使用文件通道分享，若对方闪退请重试", Toast.LENGTH_SHORT).show()
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "分享照片"))
        } catch (e: Exception) {
            Log.e(TAG, "分享照片失败 path=$path", e)
            Toast.makeText(this, "分享失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchCamera(index: Int, slot: Int) {
        val c = cat ?: return
        val item = c.items.getOrNull(index) ?: return
        pendingPair = index to slot
        val ps = slotMap[index * 2 + slot]
        val intent = WatermarkCamera.buildIntent(
            this,
            template = WatermarkCamera.TEMPLATE_ENGINEERING_RECORD,
            title = "检修作业",
            workArea = job.workArea.ifEmpty { null },
            workContent = c.simpleName,
            person = job.worker,
            location = job.location.ifEmpty { null },
            remark = job.note.ifEmpty { null },
            requestTag = "$index-$slot",
            deviceNo = job.deviceNo.ifEmpty { null }
        )
        // 水印"作业项目"：主题匹配到具体 item -> "area-item.name"；主题就是区域本身 -> area。
        // label 已在 WorkCategory.computePhotoSlots 里按该规则算好。
        intent.putExtra("item_name", ps?.label ?: item.name)
        try {
            capture.launch(intent)
        } catch (e: Exception) {
            Log.e(TAG, "调起相机失败 index=$index slot=$slot", e)
            Toast.makeText(this, "调起相机失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 复制照片到归档目录，按 序号+项目名+槽位 命名 */
    private fun onPhotoCaptured(index: Int, slot: Int, srcPath: String) {
        Log.d(TAG, "photo captured index=$index slot=$slot path=$srcPath catLoaded=${cat != null}")
        // 进程被杀重建后类别数据可能还没加载完：不丢弃照片，用序号兜底命名
        val itemName = slotMap[index * 2 + slot]?.label
            ?: cat?.items?.getOrNull(index)?.name ?: "项目${index + 1}"
        val stamp = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
        val dirName = sanitize(job.workName) + "_" + stamp
        val base = getExternalFilesDir(null) ?: filesDir
        val dir = File(base, "archives/$dirName").apply { mkdirs() }
        val slotTag = if (slot == SLOT_HUYAN) "互验" else "专项验"
        val dest = File(dir, String.format(Locale.CHINA, "%03d_%s_%s.jpg", index + 1, sanitize(itemName), slotTag))
        try {
            File(srcPath).copyTo(dest, overwrite = true)
        } catch (e: Exception) {
            Log.e(TAG, "归档失败 src=$srcPath dest=$dest", e)
            Toast.makeText(this, "照片归档失败：${e.message}", Toast.LENGTH_SHORT).show()
            return
        }
        // 注意：相机输出的原图保留在公共相册 Pictures/WatermarkCamera（用户要求全尺寸备份，
        // 不算应用数据）。应用归档目录另存一份副本供表格/xlsx/zip 使用，两者互不影响。
        val s = job.itemStatus.getOrPut(index) { Job.ItemStatus() }
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        if (slot == SLOT_HUYAN) { s.huYanPhoto = dest.absolutePath; s.huYanAt = now }
        else { s.zhuanXiangPhoto = dest.absolutePath; s.zhuanXiangAt = now }
        JobStore.save(this, job)
        updateProgress()
        // 局部更新：只把对应槽位 div 的 innerHTML 换成 <img>（setSlot 内联在 HTML head 里），
        // 不整表重建，避免 WebView 滚回顶部。路径对 JS 单引号字符串做转义。
        val src = ("file://" + dest.absolutePath).replace("\\", "\\\\").replace("'", "\\'")
        b.webTable.evaluateJavascript("setSlot($index,$slot,'$src')", null)
    }

    /** 文件名清洗：只保留汉字/字母/数字。
     *  不用 \p{IsHan}（部分设备正则引擎报 PatternSyntaxException），按码点手动过滤。 */
    private fun sanitize(s: String): String =
        s.filter { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF
        }.ifEmpty { "item" }

    // ---------- 表格（WebView + HTML rowspan，见 TableHtml） ----------

    /** 去重槽位表：导出照片命名 / 相机水印 label 仍需要；表格渲染本身由 TableHtml 完成 */
    private fun buildSlotMap() {
        slotMap.clear()
        cat?.photoSlots?.forEach { ps -> slotMap[ps.itemIndex * 2 + ps.slotType] = ps }
    }

    /** 生成并加载整表 HTML；status 回调给每行已拍照片路径（渲染成缩略图） */
    private fun loadTable() {
        val c = cat ?: return
        val html = TableHtml.build(c, true) { idx ->
            job.itemStatus[idx]?.let { it.huYanPhoto to it.zhuanXiangPhoto }
        }
        b.webTable.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null)
    }
}
