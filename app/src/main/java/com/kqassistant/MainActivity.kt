package com.kqassistant

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import androidx.appcompat.app.AppCompatActivity

@SuppressLint("SetJavaScriptEnabled")
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var imagePluginHandler: ImagePluginHandler
    private lateinit var locationHelper: LocationHelper

    // ============ 本地引导页 + 双系统（同一个 WebView、同一套 SSO Cookie） ============
    private val LAUNCHER_URL = "file:///android_asset/launcher.html"

    // 人力资源系统(KK 人力门户) -> 注入 assets/inject.js
    private val HR_HOST = "hr-mobile.hncsmtr.com"
    private val HR_URL =
        "https://hr-mobile.hncsmtr.com:7443/login?sso=customer_sso&next=/&j_lang=zh-CN"
    // 员工培训系统(wethink) -> 注入 assets/autoexam.js（需 PC 上跑 Autoexam 的 Python 后端）
    // 两个系统都走 SSO 登录，共用同一套 Cookie。
    private val EXAM_HOST = "hrt-mobile.hncsmtr.com"
    private val EXAM_URL = "https://hrt-mobile.hncsmtr.com:8085/mobile/ssoLogin?j_lang=zh-CN"

    // 食堂餐卡：同一套 WebView / UA，不注入任何 JS；页面固定竖屏
    private val CANTEEN_HOST = "stxf.hncsmtr.com"
    private val CANTEEN_URL = "https://stxf.hncsmtr.com:3443/h5/#/pages/index/index"

    // 镟轮数据：本地页面（作业管理 / 模型设置）
    private val XUANLUN_URL = "file:///android_asset/xuanlun.html"
    private val XUANLUN_SETTINGS_URL = "file:///android_asset/xuanlun-settings.html"
    // 镟轮数据：拍照 / 相册请求
    private val REQ_XL_PICK = 1001
    private val REQ_XL_CAMERA = 1002
    private val REQ_XL_CROP = 1003
    private val REQ_XL_CAM_PERM = 1004
    private val REQ_STARTUP_PERMS = 2002
    private var xlPickRequest: String? = null
    private var xlCameraUri: android.net.Uri? = null
    @Volatile private var currentPageUrl: String? = null
    private var startupPermsDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 仅 debug 包开启 WebView 远程调试，release 包不暴露
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)
        prefs = getSharedPreferences("kqassistant_config", Context.MODE_PRIVATE)

        // 先创建 locationHelper，setupWebView 需要把它注册给 JSBridge
        locationHelper = LocationHelper(this, webView)
        locationHelper.bindActivity(this)

        setupWebView()

        XuanlunQueue.init(
            this,
            processor = { req -> xuanlunRecognizeBlocking(req) },
            onUpdate = {
                runOnUiThread {
                    if (currentPageUrl?.contains("xuanlun-job.html") == true) {
                        webView.evaluateJavascript(
                            "window.__xuanlunQueueUpdate && window.__xuanlunQueueUpdate()", null
                        )
                    }
                }
            }
        )

        // 接受并持久化 Cookie：两个系统共用同一套 SSO 登录 Cookie，
        // 退出 App 再进入时尽量保持登录态。
        CookieManager.getInstance().setAcceptCookie(true)

        // 首次进入本地引导页，由用户选择进入哪个系统
        webView.loadUrl(LAUNCHER_URL)

        // 启动时一次性申请全部运行时权限，避免使用中逐项弹窗
        requestStartupPermissions()
    }

    /** 本 App 需要的运行时权限（按 Android 版本裁剪）。 */
    private fun startupPermissions(): Array<String> {
        val list = ArrayList<String>()
        list.add(android.Manifest.permission.CAMERA)
        list.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        list.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        if (android.os.Build.VERSION.SDK_INT <= 32) {
            list.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (android.os.Build.VERSION.SDK_INT <= 28) {
            list.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            list.add(android.Manifest.permission.READ_MEDIA_IMAGES)
        }
        return list.toTypedArray()
    }

    private fun requestStartupPermissions() {
        val missing = startupPermissions().filter {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            // 已有权限：直接开始定位，不再弹窗
            startupPermsDone = true
            locationHelper.start(this)
            return
        }
        androidx.core.app.ActivityCompat.requestPermissions(
            this, missing.toTypedArray(), REQ_STARTUP_PERMS
        )
    }

    private fun generateUA(): String {
        val androidVersion = android.os.Build.VERSION.RELEASE
        val model = android.os.Build.MODEL
        val buildId = android.os.Build.ID
        val sdkInt = android.os.Build.VERSION.SDK_INT
        val chromeMajor = when {
            sdkInt >= 34 -> (116..126).random()  // Android 14
            sdkInt >= 33 -> (106..116).random()  // Android 13
            sdkInt >= 32 -> (96..106).random()   // Android 12
            sdkInt >= 31 -> (90..100).random()   // Android 12L
            sdkInt >= 30 -> (80..90).random()    // Android 11
            sdkInt >= 29 -> (74..84).random()    // Android 10
            else -> (70..80).random()            // Android 9 及以下
        }
        val chromeMinor = (0..9).random()
        val chromePatch = (1000..5000).random()
        return "Mozilla/5.0 (Linux; Android $androidVersion; $model Build/$buildId; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/$chromeMajor.$chromeMinor.$chromePatch.0 Mobile Safari/537.36 kkPlus/v7.0.7.R.20220701,0 ekp-i-android-kk5"
    }

    private fun getSavedUA(): String {
        val saved = prefs.getString("web_ua", null)
        if (saved != null && saved.isNotEmpty()) return saved
        val generated = generateUA()
        prefs.edit().putString("web_ua", generated).apply()
        return generated
    }

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setGeolocationEnabled(true)
            allowFileAccess = true   // 本地页面需要加载同目录的 css/js 与模板资源
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // 说明: 打卡门户与考试门户都是 https, 但考试门户的 autoexam.js 需要
            //       fetch() 连 PC 上的后端 http://<局域网IP>:8765 (https 页面 -> http 请求为混合内容),
            //       因此这里放行混合内容; 后端明文流量由 network_security_config 放行。
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            userAgentString = getSavedUA()
        }

        webView.addJavascriptInterface(JSBridge(
            context = this,
            locationHelper = locationHelper,
            onUaChanged = { newUa ->
                runOnUiThread {
                    webView.settings.userAgentString = newUa
                    webView.loadUrl(webView.url ?: HR_URL)
                }
            },
            onOpenSite = { site -> runOnUiThread { openSite(site) } },
            onPickImage = { req -> runOnUiThread { startXuanlunPick(req) } },
            onRecognize = { req -> xuanlunRecognizeAsync(req) },
            onLlmResult = { id, json ->
                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.__llmResult(" + org.json.JSONObject.quote(id) + "," + json + ")", null
                    )
                }
            },
            onHiddenResult = { on ->
                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.__hiddenChanged && window.__hiddenChanged($on)", null
                    )
                }
            },
            onActivateHidden = { ok, msg ->
                runOnUiThread {
                    webView.evaluateJavascript(
                        "window.__activateHidden && window.__activateHidden($ok," +
                            org.json.JSONObject.quote(msg) + ")", null
                    )
                }
            },
            currentPageUrl = { currentPageUrl }
        ), "HRBridge")

        // 注册 KK 原生桥接 __js2java_proxy，处理 gps 定位插件和图片插件
        imagePluginHandler = ImagePluginHandler(this, webView)
        webView.addJavascriptInterface(Js2JavaProxyBridge(webView, imagePluginHandler), "__js2java_proxy")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                currentPageUrl = url
                applyOrientationFor(url)
                injectScript(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrEmpty()) currentPageUrl = url
                injectScript(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrEmpty()) currentPageUrl = url
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                return false
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress < 100) {
                    progressBar.visibility = android.view.View.VISIBLE
                    progressBar.progress = newProgress
                } else {
                    progressBar.visibility = android.view.View.GONE
                }
            }
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: android.webkit.GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, true, false)
            }
        }
    }

    /**
     * 按当前页面 host 选择注入哪份 JS（两份脚本保持独立，互不合并）：
     *  - 打卡门户 (hr-mobile.hncsmtr.com)  -> assets/inject.js   (HR 打卡助手)
     *  - 考试门户 (hrt-mobile.hncsmtr.com) -> assets/autoexam.js (自动答题助手)
     *  - 其它页面                            不注入(例如地图外链等)
     */
    private fun injectScript(url: String?) {
        val host = try {
            android.net.Uri.parse(url ?: webView.url ?: "").host ?: ""
        } catch (e: Exception) {
            ""
        }
        val scriptName = when (host) {
            EXAM_HOST -> "autoexam.js"   // 考试门户: 答题助手
            HR_HOST -> "inject.js"       // 打卡门户: HR 打卡助手
            else -> return               // 其它页面不注入
        }
        try {
            val script = assets.open(scriptName)
                .bufferedReader()
                .use { it.readText() }
            webView.evaluateJavascript(script, null)
        } catch (e: Exception) {
            android.util.Log.e("HRPunch", "注入脚本$scriptName 失败", e)
        }
    }

    override fun onBackPressed() {
        val url = webView.url ?: ""
        // 引导页 -> 退出应用；本地其他页面 -> 正常逐层返回
        if (url.startsWith("file:///android_asset/launcher.html")) {
            super.onBackPressed()
            return
        }
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            webView.loadUrl(LAUNCHER_URL)
        }
    }

    /** 引导页桥接：切换到指定系统。 */
    private fun openSite(site: String) {
        when (site) {
            "hr" -> webView.loadUrl(HR_URL)
            "exam" -> webView.loadUrl(EXAM_URL)
            "xuanlun" -> webView.loadUrl(XUANLUN_URL)
            "xuanlun-settings" -> webView.loadUrl(XUANLUN_SETTINGS_URL)
            "home" -> webView.loadUrl(LAUNCHER_URL)
            "canteen" -> {
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                webView.loadUrl(CANTEEN_URL)
            }
            "workcam" -> startActivity(
                Intent(this, com.workcam.maintenance.ui.MainActivity::class.java)
            )
            "watermark-camera" -> startActivity(
                Intent(this, com.kqassistant.watermark.CaptureActivity::class.java)
                    .putExtra(
                        com.kqassistant.watermark.WatermarkCamera.EXTRA_TEMPLATE,
                        com.kqassistant.watermark.WatermarkCamera.TEMPLATE_CLASSIC_TIME_LOCATION
                    )
            )
        }
    }

    /** 食堂餐卡固定竖屏；回到已知页面（本地页/HR/考试）后恢复跟随系统旋转。
     *  中间跳转的 SSO 等未知 host 不改方向，避免登录跳转过程中被解锁。 */
    private fun applyOrientationFor(url: String?) {
        val host = try {
            android.net.Uri.parse(url ?: "").host ?: ""
        } catch (e: Exception) {
            ""
        }
        when {
            host == CANTEEN_HOST -> requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            host.isEmpty() || host == HR_HOST || host == EXAM_HOST -> requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            (url ?: "").startsWith("file://") -> requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** 把当前 Cookie 强制写盘，避免进程被杀时登录态丢失。 */
    private fun flushCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (e: Exception) {
            android.util.Log.w("HRPunch", "Cookie flush 失败", e)
        }
    }

    override fun onPause() {
        super.onPause()
        flushCookies()
    }

    override fun onStop() {
        super.onStop()
        flushCookies()
    }

    override fun onDestroy() {
        flushCookies()
        super.onDestroy()
    }

    // ==================== 镟轮数据：拍照 / 相册 ====================

    private val XUANLUN_PROMPT = """
你是轨道交通轮对镟修数据识别助手。照片是 HEGENSCHEIDT 等设备打印的轮对镟修测量报告，表格结构固定。
只输出一个 JSON 对象，不要输出解释、不要用代码块。

表格结构（从上到下）：
1. 识别区：加工日期、轮对ID（形如 04B047-4）、车辆ID（6 位纯数字）、车辆方向（0=A-B，1=B-A）。
2. 加工前测量值：先三行单值（轮对内距、轨距、轮径差）；然后表头"左侧/右侧"，其下依次为：
   轮径、轴向窜动、径向跳动、轮缘高度、轮缘厚度、QR尺寸。
3. 额定值（不需要输出）。
4. 加工后测量值：与加工前完全相同的行顺序。

读取规则（最重要）：
- 逐行读取：先定位左侧标签所在的那一行，再读同一行右侧的数字；上一行的数字绝不能填到下一行。
- "轮径"行是 8xx.xx 的直径；"轴向窜动""径向跳动"是 0.xx 的小数；"轮缘高度"约 27–31；"轮缘厚度"约 27–30；"QR尺寸"约 8–11。
- 如果某个数字与所在行的量纲/范围明显不符（例如"直径"读到 0.08、"轮缘高度"读到 813.78），说明串行了，必须回到该行重新读取。
- 左轮取"左侧"列，右轮取"右侧"列；轮对内距/轨距/轮径差只有单值，不要拆成左右。

JSON 格式：
{
  "轮对ID": "如 04B047-4",
  "车辆ID": "如 047048",
  "车辆方向": "0 或 1（0=A-B，1=B-A）",
  "加工日期": "YYYY-MM-DD 或 null",
  "加工前": {
    "左轮": {"轮缘高度": 数值或null, "轮缘厚度": 数值或null, "直径": 数值或null, "径向跳动量": 数值或null},
    "右轮": {"轮缘高度": 数值或null, "轮缘厚度": 数值或null, "直径": 数值或null, "径向跳动量": 数值或null}
  },
  "加工后": {
    "左轮": {"轮缘高度": 数值或null, "轮缘厚度": 数值或null, "直径": 数值或null, "径向跳动量": 数值或null},
    "右轮": {"轮缘高度": 数值或null, "轮缘厚度": 数值或null, "直径": 数值或null, "径向跳动量": 数值或null}
  }
}

要求：
1. 逐位读取，注意区分 3/8、1/7、0/8、2/7；任何看不清或不确定的数字填 null，禁止猜测；
2. 加工前/加工后分别填写，不要互换；
3. 输出前自检：加工后直径应比加工前小 3–10 mm；加工后轮缘高度应比加工前小 1–3 mm；加工后轮缘厚度应比加工前大 0–1 mm；加工后径向跳动通常 ≤0.3。若不满足，重新核对对应行后再输出；
4. "轮对ID"含字母和横线；"车辆ID"是单独一行的 6 位纯数字，不要混淆；
5. 只输出 JSON。
""".trimIndent()

    private fun isUnderAppStorage(path: String): Boolean {
        return try {
            val f = java.io.File(path).canonicalFile
            val roots = StoragePaths.allowedRoots(this)
            roots.any { root ->
                f.path == root.path || f.path.startsWith(root.path + java.io.File.separator)
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun xuanlunRecognizeAsync(requestJson: String) {
        // 只入队，实际处理在 XuanlunQueue 的原生单线程里；页面切换/刷新不会丢任务
        XuanlunQueue.enqueue(this, requestJson)
    }

    /** 同步识别一条任务，供原生队列工作线程调用。 */
    private fun xuanlunRecognizeBlocking(requestJson: String): org.json.JSONObject {
        val out = org.json.JSONObject()
        try {
            val req = org.json.JSONObject(requestJson)
            val imagePath = req.optString("imagePath")
            if (!isUnderAppStorage(imagePath)) throw IllegalStateException("图片路径非法")
            out.put("axle", req.optString("axle"))
            out.put("section", req.optString("section"))
            out.put("jobId", req.optString("jobId"))

            val cfg = try {
                org.json.JSONObject(prefs.getString("xuanlun_models", "{}"))
            } catch (e: Exception) { org.json.JSONObject() }
            val candidates = buildXlCandidates(cfg)
            if (candidates.isEmpty()) throw IllegalStateException("未配置模型：请先在启动页 ⚙ 中添加服务商与可用模型")

            val file = java.io.File(imagePath)
            if (!file.exists()) throw IllegalStateException("图片不存在：" + imagePath)
            if (file.length() < 2048) throw IllegalStateException("图片文件异常（仅 " + file.length() + " 字节）")
            val b64 = android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
            val dataUrl = "data:image/jpeg;base64,$b64"

            var lastError = ""
            val started = System.currentTimeMillis()
            for (c in candidates) {
                val reasoning = normalizeReasoning(c.optString("reasoning"))
                val attempts = if (reasoning.isNotEmpty()) listOf(reasoning, "") else listOf("")
                for (r in attempts) {
                    var attemptNo = 0
                    while (true) {
                        attemptNo++
                        if (System.currentTimeMillis() - started > 180_000) {
                            lastError = "总耗时超过 180 秒，已停止重试"
                            break
                        }
                        try {
                            val parsed = xlChatOnce(c, dataUrl, r)
                            out.put("ok", true).put("data", parsed).put("model", c.optString("model"))
                            return out
                        } catch (e: Exception) {
                            val msg = e.message ?: "识别失败"
                            lastError = "[" + c.optString("model") + "] " + msg
                            // 空内容/限流/服务端 5xx/超时：同一模型重试一次，避免偶发空响应直接判失败
                            val retryable = msg.contains("返回空内容") ||
                                msg.contains("HTTP 429") || msg.contains("HTTP 5") ||
                                msg.contains("超时") || msg.contains("timeout", true) ||
                                msg.contains("Socket", true) || msg.contains("Connection", true) ||
                                msg.contains("timed out")
                            if (retryable && attemptNo < 2 &&
                                System.currentTimeMillis() - started < 170_000
                            ) {
                                try { Thread.sleep(1500) } catch (ie: InterruptedException) { }
                                continue
                            }
                            break
                        }
                    }
                }
                if (System.currentTimeMillis() - started > 180_000) break
            }
            out.put("ok", false).put("error", lastError +
                "\n图片 " + (file.length() / 1024) + "KB，耗时 " +
                ((System.currentTimeMillis() - started) / 1000) + " 秒" +
                "\n请检查网络/模型设置（当前/备选模型、Base URL、API Key）")
        } catch (t: Throwable) {
            try {
                out.put("ok", false).put("error", "识别异常：" + (t.message ?: t.javaClass.simpleName))
            } catch (e2: Exception) { }
        }
        return out
    }

    /** 统一思考档位：空/默认/off 都不在请求里定义；low/medium/high 才显式开启。 */
    private fun normalizeReasoning(value: String): String {
        return when (value.trim().lowercase()) {
            "", "off", "none", "default" -> ""
            "minimal" -> "low"
            "low", "medium", "high", "max", "xhigh", "ultra" -> value.trim().lowercase()
            else -> ""
        }
    }

    private fun inferProviderKind(p: org.json.JSONObject): String {
        val explicit = p.optString("kind").trim().lowercase()
        if (explicit == "mimo" || explicit == "deepseek") return explicit
        val base = p.optString("baseUrl").lowercase()
        // 即使配置里误存为 custom，官方域名也走官方适配器
        return when {
            base.contains("xiaomimimo.com") -> "mimo"
            base.contains("deepseek.com") -> "deepseek"
            else -> "custom"
        }
    }

    private fun xlChatOnce(c: org.json.JSONObject, dataUrl: String, reasoning: String): org.json.JSONObject {
        val kind = inferProviderKind(c)
        val level = normalizeReasoning(reasoning)
        val body = org.json.JSONObject()
        body.put("model", c.optString("model"))
        val content = org.json.JSONArray()
        content.put(org.json.JSONObject().put("type", "text").put("text", XUANLUN_PROMPT))
        content.put(org.json.JSONObject().put("type", "image_url")
            .put("image_url", org.json.JSONObject().put("url", dataUrl)))
        body.put("messages", org.json.JSONArray().put(
            org.json.JSONObject().put("role", "user").put("content", content)))
        // 不在请求里塞温度/top_p，统一使用模型默认值；思考档位默认也不定义。
        when (kind) {
            "mimo" -> {
                // 小米 MiMo Chat API：输出上限字段是 max_completion_tokens
                body.put("max_completion_tokens", 8192)
                if (level.isNotEmpty()) {
                    // MiMo Chat 只区分开/关，不区分 low/high；显式选择档位时保持开启
                    body.put("thinking", org.json.JSONObject().put("type", "enabled"))
                }
            }
            "deepseek" -> {
                body.put("max_tokens", 8192)
                if (level.isNotEmpty()) {
                    body.put("thinking", org.json.JSONObject().put("type", "enabled"))
                    body.put("reasoning_effort", level)
                }
            }
            else -> {
                // 自定义：严格 OpenAI 兼容的最小请求
                body.put("max_tokens", 8192)
                if (level.isNotEmpty()) body.put("reasoning_effort", level)
            }
        }
        val resp = xlPostJson(c.optString("base") + "/chat/completions", body.toString(), c.optString("key"), kind)
        val choice = resp.optJSONArray("choices")?.optJSONObject(0)
        val msg = choice?.optJSONObject("message")
        val txt = msg?.optString("content") ?: ""
        if (txt.isBlank()) {
            val fin = choice?.optString("finish_reason") ?: ""
            val reasoningLen = (msg?.optString("reasoning_content") ?: "").length
            val apiErr = resp.optJSONObject("error")?.optString("message") ?: ""
            val hint = if (fin == "length" && reasoningLen > 0)
                "；思考占用输出预算，可把思考等级设为 low" else ""
            throw IllegalStateException(
                "模型返回空内容（finish_reason=" + fin.ifEmpty { "?" } +
                    "，reasoning=" + reasoningLen + "字" + hint +
                    (if (apiErr.isNotEmpty()) "，error=" + apiErr.take(80) else "") + "）"
            )
        }
        return parseJsonLoose(txt)
    }

    private fun buildXlCandidates(cfg: org.json.JSONObject): List<org.json.JSONObject> {
        val lib = cfg.optJSONArray("library") ?: return emptyList()
        val provs = cfg.optJSONArray("providers") ?: return emptyList()
        fun findById(arr: org.json.JSONArray, id: String?): org.json.JSONObject? {
            if (id.isNullOrEmpty()) return null
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                if (o.optString("id") == id) return o
            }
            return null
        }
        val out = ArrayList<org.json.JSONObject>()
        for (id in listOf(cfg.optString("current"), cfg.optString("fallback"))) {
            val l = findById(lib, id) ?: continue
            val p = findById(provs, l.optString("providerId")) ?: continue
            out.add(org.json.JSONObject()
                .put("model", l.optString("modelId"))
                .put("base", p.optString("baseUrl").trimEnd('/'))
                .put("key", p.optString("apiKey"))
                .put("kind", inferProviderKind(p))
                .put("reasoning", l.optString("reasoning")))
        }
        return out
    }

    private fun xlPostJson(url: String, body: String, apiKey: String, kind: String): org.json.JSONObject {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        if (apiKey.isNotBlank()) {
            // MiMo 官方文档使用 api-key；同时保留 Bearer 以兼容 OpenAI SDK 风格
            if (kind == "mimo") conn.setRequestProperty("api-key", apiKey.trim())
            conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim())
        }
        conn.doOutput = true

        // HttpURLConnection 没有写超时：图片 base64 上行卡住时会一直阻塞在 outputStream.write。
        // 用看门狗在 90 秒后主动断开连接，保证队列不会无限“识别中”。
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val fired = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                Thread.sleep(90_000)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (finished.compareAndSet(false, true)) {
                fired.set(true)
                try { conn.disconnect() } catch (e: Exception) { /* ignore */ }
            }
        }
        watchdog.isDaemon = true
        watchdog.start()

        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IllegalStateException("HTTP " + code + "：" + text.take(300))
            return org.json.JSONObject(text)
        } catch (t: Throwable) {
            if (fired.get()) {
                throw IllegalStateException("请求超时（90 秒未完成，可能是图片上传/网络卡住）", t)
            }
            throw t
        } finally {
            finished.set(true)
            watchdog.interrupt()
            try { conn.disconnect() } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun parseJsonLoose(text: String): org.json.JSONObject {
        var s = text.trim()
        if (s.startsWith("```")) {
            s = s.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }
        val i = s.indexOf('{')
        val j = s.lastIndexOf('}')
        if (i >= 0 && j > i) s = s.substring(i, j + 1)
        return org.json.JSONObject(s)
    }

    private fun deliverXuanlunRecognized(json: org.json.JSONObject) {
        runOnUiThread {
            webView.evaluateJavascript("window.__xuanlunRecognized(" + json.toString() + ")", null)
        }
    }

    private fun startXuanlunPick(requestJson: String) {
        xlPickRequest = requestJson
        android.app.AlertDialog.Builder(this)
            .setTitle("选择照片")
            .setItems(arrayOf("拍照", "从相册选择")) { _, which ->
                when (which) {
                    0 -> openXuanlunCamera()
                    1 -> openXuanlunGallery()
                }
            }
            .show()
    }

    private fun openXuanlunCamera() {
        val dir = java.io.File(cacheDir, "pictures")
        dir.mkdirs()
        val f = java.io.File(dir, "cap_" + System.currentTimeMillis() + ".jpg")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        xlCameraUri = uri
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) startXuanlunCameraIntent(uri) else requestXuanlunCameraPermission()
    }

    private fun startXuanlunCameraIntent(uri: android.net.Uri) {
        val i = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        try {
            startActivityForResult(i, REQ_XL_CAMERA)
        } catch (e: Exception) {
            deliverXuanlunImage(null, "无法打开相机：" + (e.message ?: ""))
        }
    }

    private fun requestXuanlunCameraPermission() {
        if (startupPermsDone) {
            android.app.AlertDialog.Builder(this)
                .setTitle("需要相机权限")
                .setMessage("相机权限未开启，请到系统设置中允许「KQ助手」使用相机。")
                .setPositiveButton("去设置") { _, _ ->
                    try {
                        startActivity(android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:$packageName")
                        ))
                    } catch (e: Exception) { /* ignore */ }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        androidx.core.app.ActivityCompat.requestPermissions(
            this, arrayOf(android.Manifest.permission.CAMERA), REQ_XL_CAM_PERM
        )
    }

    private fun openXuanlunGallery() {
        val i = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        try {
            startActivityForResult(i, REQ_XL_PICK)
        } catch (e: Exception) {
            deliverXuanlunImage(null, "无法打开相册：" + (e.message ?: ""))
        }
    }

    private fun decodeSampled(uri: android.net.Uri, maxSize: Int): Bitmap {
        // 先读 EXIF 方向：相机横向拍摄时像素常是横的、靠 EXIF 标记旋转
        val orientation = try {
            contentResolver.openInputStream(uri)?.use { input ->
                android.media.ExifInterface(input).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL
                )
            } ?: android.media.ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            android.media.ExifInterface.ORIENTATION_NORMAL
        }
        val opts = android.graphics.BitmapFactory.Options()
        opts.inJustDecodeBounds = true
        contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
        val maxDim = kotlin.math.max(opts.outWidth, opts.outHeight)
        var sample = 1
        // 解码结果不超过 4000px（控制内存），随后统一缩放到 maxSize
        while (maxDim / sample > 4000) sample *= 2
        val o2 = android.graphics.BitmapFactory.Options()
        o2.inSampleSize = sample
        var bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o2) }
            ?: throw IllegalStateException("无法解码图片")
        val maxSide = kotlin.math.max(bmp.width, bmp.height)
        if (maxSide > maxSize) {
            val scale = maxSize.toFloat() / maxSide
            val w = kotlin.math.max(1, (bmp.width * scale).toInt())
            val h = kotlin.math.max(1, (bmp.height * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }
        return applyExifOrientation(bmp, orientation)
    }

    /** 按 EXIF 方向把位图转正（相机横向拍摄必需）。 */
    private fun applyExifOrientation(bmp: Bitmap, orientation: Int): Bitmap {
        val m = android.graphics.Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            else -> return bmp
        }
        return try {
            val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (out !== bmp) bmp.recycle()
            out
        } catch (e: Exception) {
            bmp
        }
    }

    private fun xuanlunHandleResult(uri: android.net.Uri?) {
        if (uri == null) { deliverXuanlunImage(null, "未获取到照片"); return }
        try {
            val req = try { org.json.JSONObject(xlPickRequest ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
            val jobId = req.optString("jobId")
            val section = req.optString("section")
            val axle = req.optString("axle")
            val imgMax = try {
                val c = org.json.JSONObject(prefs.getString("xuanlun_models", "{}"))
                c.optInt("imgMax", 2600).coerceIn(1600, 3200)
            } catch (e: Exception) { 2600 }
            val bmp = decodeSampled(uri, imgMax)
            val dir = java.io.File(StoragePaths.xuanlunJobPhotos(this, jobId), section)
            dir.mkdirs()
            val orig = java.io.File(dir, "${axle}_orig.jpg")
            java.io.FileOutputStream(orig).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            bmp.recycle()
            val out = java.io.File(dir, "$axle.jpg")
            // 进入透视校正页（拖动四角确认）
            val i = Intent(this, XuanlunCropActivity::class.java)
            i.putExtra(XuanlunCropActivity.EXTRA_IN, orig.absolutePath)
            i.putExtra(XuanlunCropActivity.EXTRA_OUT, out.absolutePath)
            startActivityForResult(i, REQ_XL_CROP)
        } catch (e: Exception) {
            deliverXuanlunImage(null, "处理图片失败：" + (e.message ?: ""))
        }
    }

    private fun deliverXuanlunImage(path: String?, error: String?, dataUrl: String? = null, origPath: String? = null) {
        val json = org.json.JSONObject()
        json.put("ok", path != null)
        if (path != null) json.put("path", path)
        if (origPath != null) json.put("origPath", origPath)
        if (dataUrl != null) json.put("dataUrl", dataUrl)
        if (error != null) json.put("error", error)
        try { json.put("request", org.json.JSONObject(xlPickRequest ?: "{}")) } catch (e: Exception) { }
        runOnUiThread {
            webView.evaluateJavascript("window.__xuanlunImagePicked(" + json.toString() + ")", null)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_XL_CROP) {
            if (resultCode != RESULT_OK) { deliverXuanlunImage(null, "已取消校正"); return }
            val p = data?.getStringExtra("out") ?: ""
            val f = java.io.File(p)
            if (!f.exists()) { deliverXuanlunImage(null, "校正结果不存在"); return }
            try {
                val b64 = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                val req = try { org.json.JSONObject(xlPickRequest ?: "{}") } catch (e: Exception) { org.json.JSONObject() }
                val orig = java.io.File(
                    java.io.File(
                        StoragePaths.xuanlunJobPhotos(this, req.optString("jobId")),
                        req.optString("section")
                    ),
                    req.optString("axle") + "_orig.jpg"
                )
                deliverXuanlunImage(f.absolutePath, null, "data:image/jpeg;base64,$b64", orig.absolutePath)
            } catch (e: Exception) {
                deliverXuanlunImage(null, "读取校正结果失败：" + (e.message ?: ""))
            }
            return
        }
        if (requestCode == REQ_XL_PICK || requestCode == REQ_XL_CAMERA) {
            if (resultCode != RESULT_OK) {
                xlCameraUri = null
                deliverXuanlunImage(null, "已取消")
                return
            }
            val uri = if (requestCode == REQ_XL_CAMERA) xlCameraUri else data?.data
            xlCameraUri = null
            xuanlunHandleResult(uri)
            return
        }
        if (::imagePluginHandler.isInitialized) {
            imagePluginHandler.handleActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STARTUP_PERMS) {
            startupPermsDone = true
            val fine = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (fine) {
                locationHelper.start(this)
            } else {
                android.widget.Toast.makeText(
                    this, "未授予定位权限，水印地点与打卡定位可能不可用", android.widget.Toast.LENGTH_LONG
                ).show()
            }
            val camera = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.CAMERA
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!camera) {
                android.widget.Toast.makeText(
                    this, "未授予相机权限，拍照功能需到系统设置开启", android.widget.Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        if (requestCode == REQ_XL_CAM_PERM) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                xlCameraUri?.let { startXuanlunCameraIntent(it) } ?: deliverXuanlunImage(null, "相机地址丢失")
            } else {
                android.widget.Toast.makeText(this, "未授予相机权限，请从相册选择", android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (::imagePluginHandler.isInitialized) {
            imagePluginHandler.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
        if (::locationHelper.isInitialized) {
            locationHelper.onRequestPermissionsResult(requestCode, grantResults)
        }
    }
}
