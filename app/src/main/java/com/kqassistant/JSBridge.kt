package com.kqassistant

import android.content.Context
import android.content.SharedPreferences
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject

class JSBridge(
    private val context: Context,
    private val locationHelper: LocationHelper? = null,
    private val onUaChanged: ((String) -> Unit)? = null,
    private val onOpenSite: ((String) -> Unit)? = null,
    private val onPickImage: ((String) -> Unit)? = null,
    private val onRecognize: ((String) -> Unit)? = null,
    private val onLlmResult: ((String, String) -> Unit)? = null,
    private val onHiddenResult: ((Boolean) -> Unit)? = null,
    private val onActivateHidden: ((Boolean, String) -> Unit)? = null,
    private val currentPageUrl: (() -> String?)? = null
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("kqassistant_config", Context.MODE_PRIVATE)

    /** 隐藏功能本次进程的校验结果：未校验前一律视为关闭，避免启动闪现。 */
    @Volatile private var hiddenChecked = false
    @Volatile private var hiddenValue = false
    @Volatile private var hiddenChecking = false

    /** 本地引导页/本地功能页。 */
    private fun localAllowed(): Boolean =
        (currentPageUrl?.invoke() ?: "").startsWith("file:///android_asset/")

    /** 当前页面 host（远程页面来源判断）。 */
    private fun pageHost(): String = try {
        android.net.Uri.parse(currentPageUrl?.invoke() ?: "").host ?: ""
    } catch (e: Exception) {
        ""
    }

    /** 人力资源打卡页：只放行 inject.js 需要的少量方法。 */
    private fun hrAllowed(): Boolean =
        localAllowed() || pageHost() == "hr-mobile.hncsmtr.com"

    /** 员工培训页：只放行 autoexam.js 需要的后端请求方法。 */
    private fun examAllowed(): Boolean =
        localAllowed() || pageHost() == "hrt-mobile.hncsmtr.com"

    private val forbiddenJson = "{\"ok\":false,\"error\":\"forbidden\"}"

    /** 只允许读取/分享 App 私有文件：外部应用私有根 + 内部 files/cache，防路径穿越。 */
    private fun isUnderAppStorage(path: String): Boolean {
        return try {
            val f = java.io.File(path).canonicalFile
            StoragePaths.allowedRoots(context).any { root ->
                f.path == root.path || f.path.startsWith(root.path + java.io.File.separator)
            }
        } catch (e: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun getPresets(): String? {
        if (!hrAllowed()) return null
        val json = prefs.getString("presets", null)
        return if (json != null && json.isNotEmpty()) json else null
    }


    @JavascriptInterface
    fun savePresets(json: String) {
        if (!hrAllowed()) return
        prefs.edit().putString("presets", json).apply()
    }

    @JavascriptInterface
    fun getUserAgent(): String {
        if (!hrAllowed()) return ""
        return prefs.getString("web_ua", "") ?: ""
    }

    @JavascriptInterface
    fun setUserAgent(ua: String) {
        if (!hrAllowed()) return
        prefs.edit().putString("web_ua", ua).apply()
        onUaChanged?.invoke(ua)
    }

    @JavascriptInterface
    fun toast(msg: String) {
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    @JavascriptInterface
    fun startRealLocation() {
        if (!hrAllowed()) return
        locationHelper?.start(null)
    }

    @JavascriptInterface
    fun stopRealLocation() {
        if (!hrAllowed()) return
        locationHelper?.stop()
    }

    /** App 原生持久化后端地址：不随页面 http/https 不同源切换而丢失（autoexam 面板用）。 */
    @JavascriptInterface
    fun getApiUrl(): String? {
        if (!examAllowed()) return null
        return prefs.getString("backend_api_url", null)
    }

    @JavascriptInterface
    fun setApiUrl(url: String) {
        if (!examAllowed()) return
        prefs.edit().putString("backend_api_url", (url ?: "").trim()).apply()
    }

    /** 本地引导页调用：切换到 'hr' / 'exam' / 'home' / 'xuanlun' / 'xuanlun-settings'。 */
    @JavascriptInterface
    fun openSite(site: String) {
        if (!localAllowed()) return
        onOpenSite?.invoke(site)
    }

    // ==================== 镟轮数据：本机持久化 ====================

    /** 镟轮数据：作业与填表数据（JSON 字符串）。 */
    @JavascriptInterface
    fun getXuanlunData(): String? {
        if (!localAllowed()) return null
        return XuanlunJobStore.load(context)
    }

    @JavascriptInterface
    fun setXuanlunData(json: String) {
        if (!localAllowed()) return
        XuanlunJobStore.save(context, json ?: "")
    }

    /** 镟轮数据：模型配置（服务商 / 模型库 / 当前与备选模型，JSON 字符串）。 */
    @JavascriptInterface
    fun getXuanlunModels(): String? {
        if (!localAllowed()) return null
        return prefs.getString("xuanlun_models", null)
    }

    @JavascriptInterface
    fun setXuanlunModels(json: String) {
        if (!localAllowed()) return
        prefs.edit().putString("xuanlun_models", (json ?: "")).apply()
    }

    /**
     * 镟轮数据：OpenAI 兼容协议请求（Authorization: Bearer），原生发起以绕过浏览器 CORS。
     * 供「获取模型 / 测试连接 / 图片识别」使用。
     * @return JSON 字符串 {"ok":bool,"status":int,"text":"响应文本"}
     */
    @JavascriptInterface
    fun llmRequest(url: String, method: String, body: String, apiKey: String): String {
        if (!localAllowed()) return forbiddenJson
        return llmRequestInternal(url, method, body, apiKey)
    }

    /** 异步版本：结果通过 window.__llmResult(callbackId, json) 回调，避免阻塞网页。 */
    @JavascriptInterface
    fun llmRequestAsync(url: String, method: String, body: String, apiKey: String, callbackId: String) {
        if (!localAllowed()) return
        Thread {
            val res = llmRequestInternal(url, method, body, apiKey)
            onLlmResult?.invoke(callbackId, res)
        }.start()
    }

    private fun llmRequestInternal(url: String, method: String, body: String, apiKey: String): String {
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = if (method.isBlank()) "GET" else method.uppercase()
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            if (!apiKey.isNullOrBlank()) {
                // MiMo 官方 curl 使用 api-key；同时保留 Bearer，兼容 OpenAI SDK 与其它服务商
                if (url.contains("xiaomimimo.com", ignoreCase = true)) {
                    conn.setRequestProperty("api-key", apiKey.trim())
                }
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim())
            }
            val payload = body ?: ""
            if (payload.isNotEmpty()) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            JSONObject().put("ok", code in 200..299).put("status", code).put("text", text).toString()
        } catch (e: Exception) {
            try { JSONObject().put("ok", false).put("status", 0).put("text", e.message ?: "network error").toString() }
            catch (e2: Exception) { """{"ok":false,"status":0,"text":"network error"}""" }
        }
    }

    // ==================== 镟轮数据：拍照 / 相册 / 图片读取 ====================

    /**
     * 镟轮数据：拍照或相册选择一张照片。
     * requestJson: {"jobId","section","axle","source":"camera"|"gallery"}
     * 结果异步回调到网页 window.__xuanlunImagePicked({ok,path,dataUrl,...})
     */
    @JavascriptInterface
    fun xuanlunPickImage(requestJson: String) {
        if (!localAllowed()) return
        onPickImage?.invoke(requestJson)
    }

    /**
     * 镟轮数据：识别轴照片（多模态模型；主模型失败自动回退备选模型）。
     * requestJson: {"jobId","section","axle","imagePath"}
     * 结果异步回调到网页 window.__xuanlunRecognized({ok,data,model,error})
     */
    @JavascriptInterface
    fun xuanlunRecognize(requestJson: String) {
        if (!localAllowed()) return
        onRecognize?.invoke(requestJson)
    }

    /** 读取已保存的图片为 dataUrl（供编辑页预览）。 */
    @JavascriptInterface
    fun xuanlunImageData(path: String): String {
        if (!localAllowed()) return forbiddenJson
        if (!isUnderAppStorage(path)) return "{\"ok\":false,\"error\":\"path forbidden\"}"
        return try {
            val f = java.io.File(path)
            if (!f.exists()) {
                JSONObject().put("ok", false).put("dataUrl", "").toString()
            } else {
                val b64 = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                JSONObject().put("ok", true).put("dataUrl", "data:image/jpeg;base64," + b64).toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("dataUrl", "").put("error", e.message ?: "").toString()
        }
    }

    /** 读取空白 xlsx 模板（base64），供网页用 ExcelJS 填表。 */
    @JavascriptInterface
    fun xuanlunTemplate(): String {
        if (!localAllowed()) return ""
        return try {
            val bytes = context.assets.open("xuanlun/template.xlsx").readBytes()
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            ""
        }
    }

    /** 保存导出 xlsx（base64 内容）到缓存目录，返回文件路径。 */
    @JavascriptInterface
    fun xuanlunSaveXlsx(base64: String, fileName: String): String {
        if (!localAllowed()) return forbiddenJson
        return try {
            val clean = base64.substringAfter(",", base64)
            val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
            val dir = StoragePaths.xuanlunExport(context)
            dir.mkdirs()
            val safe = (if (fileName.isBlank()) "xuanlun.xlsx" else fileName).replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val f = java.io.File(dir, safe)
            f.writeBytes(bytes)
            JSONObject().put("ok", true).put("path", f.absolutePath).put("size", f.length()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "").toString()
        }
    }

    /** 通过系统分享/另存为打开导出的文件。优先用 MediaStore Downloads URI（接收方能读到大小，避免 0B）。 */
    @JavascriptInterface
    fun xuanlunShareFile(path: String): String {
        if (!localAllowed()) return forbiddenJson
        if (!isUnderAppStorage(path)) return "{\"ok\":false,\"error\":\"path forbidden\"}"
        return try {
            val f = java.io.File(path)
            if (!f.exists()) {
                JSONObject().put("ok", false).put("error", "文件不存在").toString()
            } else {
                val mime = mimeForName(f.name)
                val reason = StringBuilder()
                val activity = context as? android.app.Activity
                val mediaUri = if (activity != null)
                    com.workcam.maintenance.util.ShareExport.shareFromDownloads(
                        activity, f, f.name, mime, reason
                    )
                else
                    shareToDownloads(f, mime)
                val uri = mediaUri ?: androidx.core.content.FileProvider.getUriForFile(
                    context, context.packageName + ".fileprovider", f
                )
                if (mediaUri == null) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            context,
                            "已使用文件通道分享；若对方显示 0B，请检查存储权限或改用系统「文件」应用发送" +
                                (if (reason.isNotEmpty()) "（${com.workcam.maintenance.util.ShareExport.reasonText(reason)}）" else ""),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
                val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, f.name)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    context.startActivity(android.content.Intent.createChooser(i, "保存/分享 " + f.name))
                }
                if (mediaUri != null) f.delete()
                JSONObject().put("ok", true)
                    .put("channel", if (mediaUri != null) "MediaStoreDownloads" else "FileProvider")
                    .put("size", f.length())
                    .toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "").toString()
        }
    }

    private fun mimeForName(name: String): String {
        val n = name.lowercase()
        return when {
            n.endsWith(".xlsx") -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            n.endsWith(".xls") -> "application/vnd.ms-excel"
            n.endsWith(".zip") -> "application/zip"
            n.endsWith(".pdf") -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    /**
     * 把文件写入系统 Download 并登记 MediaStore，返回 content://media/... URI。
     * Android 10+ 走 Downloads + IS_PENDING；Android 9 及以下直写 Download 并手工登记 _data。
     * 失败返回 null（调用方回退 FileProvider）。
     */
    private fun shareToDownloads(f: java.io.File, mime: String): android.net.Uri? {
        val resolver = context.contentResolver
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, f.name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val collection = android.provider.MediaStore.Downloads.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
                val uri = resolver.insert(collection, values) ?: return null
                val ok = resolver.openOutputStream(uri)?.use { out ->
                    f.inputStream().use { input ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    true
                } ?: false
                if (!ok) {
                    resolver.delete(uri, null, null)
                    return null
                }
                val done = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                uri
            } else {
                val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!granted) return null
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                dir.mkdirs()
                val dest = java.io.File(dir, f.name)
                f.inputStream().use { input -> dest.outputStream().use { out -> input.copyTo(out) } }
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Files.FileColumns.DATA, dest.absolutePath)
                    put(android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME, dest.name)
                    put(android.provider.MediaStore.Files.FileColumns.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Files.FileColumns.SIZE, dest.length())
                }
                resolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
            }
        } catch (e: Exception) {
            android.util.Log.w("XuanlunShare", "MediaStore 分享失败: " + e.message)
            null
        }
    }

    /**
     * App 原生网络桥：用 Android 原生发 HTTP 请求，绕过浏览器 CORS 直连后端，
     * 供 WebView 版 autoexam.js 连接公网后端（如 https://www.ep2w.fun）使用。
     * 注：addJavascriptInterface 方法运行在非 UI 线程，可安全做网络阻塞调用。
     * @param url     完整请求地址（CFG.api + path）
     * @param method  GET / POST
     * @param body    请求体 JSON 字符串（可为空）
     * @param apiKey  后端 X-API-Key（可为空）
     * @return JSON 字符串 {"ok":bool,"status":int,"text":"响应文本"}
     */
    @JavascriptInterface
    fun nativeApi(url: String, method: String, body: String, apiKey: String): String {
        if (!examAllowed()) return forbiddenJson
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = if (method.isBlank()) "GET" else method.uppercase()
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true   // http -> https 跟随 301/308
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            if (!apiKey.isNullOrBlank()) conn.setRequestProperty("X-API-Key", apiKey)
            val payload = body ?: ""
            if (payload.isNotEmpty()) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            JSONObject()
                .put("ok", code in 200..299)
                .put("status", code)
                .put("text", text)
                .toString()
        } catch (e: Exception) {
            try { JSONObject().put("ok", false).put("status", 0).put("text", e.message ?: "network error").toString() }
            catch (e2: Exception) { """{"ok":false,"status":0,"text":"network error"}""" }
        }
    }

    // ==================== 隐藏功能（人力资源 / 员工培训） ====================

    @JavascriptInterface
    fun isHiddenEnabled(): Boolean {
        if (!localAllowed()) return false
        return hiddenChecked && hiddenValue && prefs.getBoolean("hidden_enabled", false)
    }

    /** 启动/回到引导页时调用：每个进程只请求一次 kq_config。
     *  未校验完成前返回 false；失败/断网/404/enabled=false 都关闭；切换页面不再重复联网。 */
    @JavascriptInterface
    fun refreshHidden() {
        if (!localAllowed()) return
        if (hiddenChecked) {
            onHiddenResult?.invoke(hiddenValue)
            return
        }
        if (hiddenChecking) return
        if (!prefs.getBoolean("hidden_enabled", false)) {
            hiddenChecked = true
            hiddenValue = false
            onHiddenResult?.invoke(false)
            return
        }
        hiddenChecking = true
        Thread {
            val on = checkHiddenConfig() == true
            hiddenValue = on
            hiddenChecked = true
            hiddenChecking = false
            prefs.edit().putBoolean("hidden_enabled", on).apply()
            onHiddenResult?.invoke(on)
        }.start()
    }

    /** 设置页输入 csdt/csdt/1 时调用：只有远端明确 enabled=true 才开启；失败会清除旧授权。 */
    @JavascriptInterface
    fun activateHidden() {
        if (!localAllowed()) return
        Thread {
            val on = checkHiddenConfig() == true
            hiddenValue = on
            hiddenChecked = true
            prefs.edit().putBoolean("hidden_enabled", on).apply()
            onActivateHidden?.invoke(on, if (on) "校验通过，隐藏功能已开启" else "校验失败：配置未开启或无法访问，隐藏功能已关闭")
        }.start()
    }

    /** 设置页「关闭隐藏功能」：清除本地授权，恢复未添加 csdt 的状态。 */
    @JavascriptInterface
    fun clearHidden(): Boolean {
        if (!localAllowed()) return false
        hiddenChecked = true
        hiddenValue = false
        prefs.edit().putBoolean("hidden_enabled", false).apply()
        return true
    }

    /**
     * true = 明确开启；false = 明确关闭（enabled=false 或配置不存在）；
     * null = 网络失败/超时，无法判断（调用方应保持原状态）。
     */
    private fun checkHiddenConfig(): Boolean? {
        val urls = listOf(
            "https://gitee.com/cmosvocf/kq_config/raw/master/config.json",
            "https://gitee.com/cmosvocf/kq_config/raw/main/config.json"
        )
        var sawExplicitMissing = false
        for (u in urls) {
            try {
                val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "KQAssistant")
                val code = conn.responseCode
                if (code == 404) { sawExplicitMissing = true; conn.disconnect(); continue }
                if (code !in 200..299) { conn.disconnect(); continue }
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                val t = text.replace("\uFEFF", "").trim()
                if (t == "1" || t.equals("true", true)) return true
                return try {
                    org.json.JSONObject(t).optBoolean("enabled", false)
                } catch (e: Exception) {
                    t.contains("\"enabled\"") && t.contains("true")
                }
            } catch (e: Exception) {
                /* 网络异常：继续试下一个地址，最终返回 null */
            }
        }
        return if (sawExplicitMissing) false else null
    }

    // ==================== 镟轮数据：删除作业 / 清理无用数据 ====================

    /** 删除某个作业的照片目录，返回回收字节数。 */
    @JavascriptInterface
    fun xuanlunDeleteJob(jobId: String): String {
        if (!localAllowed()) return forbiddenJson
        if (!Regex("^[A-Za-z0-9_-]+$").matches(jobId)) return "{\"ok\":false,\"error\":\"bad jobId\"}"
        return try {
            val dir = StoragePaths.xuanlunJobPhotos(context, jobId)
            val freed = dirSize(dir)
            if (dir.exists() && !dir.deleteRecursively()) {
                return JSONObject().put("ok", false).put("error", "部分文件删除失败").toString()
            }
            XuanlunJobStore.delete(context, jobId)
            JSONObject().put("ok", true).put("freed", freed).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "").toString()
        }
    }

    /** 清理：孤儿图片目录 + 导出临时文件 + 过期的相机缓存。 */
    @JavascriptInterface
    fun xuanlunSweep(validIdsJson: String): String {
        if (!localAllowed()) return forbiddenJson
        return try {
            val valid = HashSet<String>()
            try {
                val arr = org.json.JSONArray(validIdsJson)
                for (i in 0 until arr.length()) valid.add(arr.optString(i))
            } catch (e: Exception) { /* ignore */ }
            var freed = 0L
            // 没有任何现存作业时，照片目录都属于无主数据，可以清除；
            // 网页端会在列表为空时弹二次确认，提醒可能包含历史/丢失作业的照片。
            val base = StoragePaths.xuanlunRoot(context)
            base.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name != "jobs" && !valid.contains(f.name)) {
                    freed += dirSize(f)
                    if (!f.deleteRecursively()) { /* ignore */ }
                }
            }
            val export = StoragePaths.xuanlunExport(context)
            export.listFiles()?.forEach { f ->
                freed += f.length()
                if (!f.delete()) { /* ignore */ }
            }
            // 相机/图片插件临时文件：只清 30 分钟前的，避免删掉正在使用的
            val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
            val pics = java.io.File(context.cacheDir, "pictures")
            pics.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    freed += f.length()
                    if (!f.delete()) { /* ignore */ }
                }
            }
            JSONObject().put("ok", true).put("freed", freed).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "").toString()
        }
    }

    /** 识别队列快照：网页加载/收到更新时同步任务状态与结果。 */
    @JavascriptInterface
    fun xuanlunQueueSnapshot(): String {
        if (!localAllowed()) return forbiddenJson
        return XuanlunQueue.snapshot()
    }

    @JavascriptInterface
    fun xuanlunQueueResume() {
        if (!localAllowed()) return
        XuanlunQueue.resume()
    }

    @JavascriptInterface
    fun xuanlunQueueRetry(jobId: String, section: String, axle: String) {
        if (!localAllowed()) return
        XuanlunQueue.retry(jobId, section, axle)
    }

    @JavascriptInterface
    fun xuanlunQueueRemoveJob(jobId: String) {
        if (!localAllowed()) return
        XuanlunQueue.removeJob(jobId)
    }

    private fun dirSize(d: java.io.File): Long {
        var sum = 0L
        try {
            if (d.isFile) return d.length()
            d.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        } catch (e: Exception) { /* ignore */ }
        return sum
    }
}
