package com.kqassistant.watermark

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.PointF
import android.media.ExifInterface
import android.media.MediaActionSound
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.hardware.SensorManager
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.kqassistant.watermark.databinding.ActivityCaptureBinding
import com.kqassistant.watermark.render.WatermarkRenderer
import com.kqassistant.watermark.render.WatermarkTemplates
import com.kqassistant.watermark.ui.LocationPickerActivity
import com.kqassistant.watermark.ui.LocationProvider
import com.kqassistant.watermark.ui.TemplateDrawerSheet
import com.kqassistant.watermark.ui.WatermarkEditActivity
import com.kqassistant.watermark.ui.WatermarkOverlayView
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln

/**
 * 取景页（DESIGN.md 4.1 + 5.2 性能红线）。
 *
 * 主线程纪律：快门只做"反馈 + takePicture 发起"（<50ms）；
 * 落盘 / 解码 / EXIF 旋正 / 烧录 / 重压缩 全在 ioThread 单线程后台，完成才回主线程 setResult+finish。
 *
 * B4a 变更：全局崩溃日志器、权限一次性前移、快门 cameraReady 门控、闪光灯三态、
 * 按真实镜头循环的变焦、去掉取景框与"滤镜/相册"入口。
 */
class CaptureActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCaptureBinding

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null

    /** B11a 预览用例引用：旋转时 Preview 与 ImageCapture 的 targetRotation 必须同步改 */
    private var previewUseCase: Preview? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK

    /** 只在 bindToLifecycle 成功后置 true：未就绪点快门直接忽略（P0 闪退门控） */
    private var cameraReady = false
    private var cameraPermission = false
    private var cameraStartRequested = false
    private var hasFlashUnit = false

    /** 闪光灯三态：0=关 1=开（拍照闪光） 2=常亮（torch） */
    private var flashState = FLASH_OFF

    /** 拍照后处理超时看门狗（个别 HAL 静默不回传，processing 会永久卡住） */
    private val captureWatchdog = Runnable {
        if (processing) {
            processing = false
            toastRes(R.string.wm_capture_failed)
        }
    }

    /** 单线程后台：拍照后处理串行执行，主线程零 IO/解码/压缩 */
    private val ioThread: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var shutterSound: MediaActionSound? = null

    /** 防重入标记（不阻塞快门：takePicture 发起后立即返回） */
    @Volatile
    private var processing = false

    // ---- 倒计时：0/3/5/10 循环，主线程 Handler ----
    private val countdownSteps = intArrayOf(0, 3, 5, 10)
    private var countdownIndex = 0
    private var countdownRemaining = 0
    private var counting = false

    // ---- 镜头与变焦（B5：目标倍率表 + setZoomRatio，不用 linear 等分推档） ----
    private val TAG_ZOOM = "WmZoom" // adb logcat -s WmZoom
    private val TAG_SHUTTER = "WmShutter" // adb logcat -s WmShutter
    private var mainSelector: CameraSelector? = null // DEFAULT_BACK 选中的主摄
    private var wideSelector: CameraSelector? = null // minZoom<1 的广角候选（能力未知时用到再验货）
    private var teleSelector: CameraSelector? = null // maxZoom>=4 的长焦候选
    private var boundSelector: CameraSelector? = null
    private var wideRejected = false // 验货失败：那颗后摄其实不比主摄广 → 永久去掉 0.6X 档
    private var pendingRatioAfterRebind: Float? = null
    private val zoomSteps = ArrayList<Float>(4) // 点击循环的目标倍率表（0.6/1/2/4 子集）
    private var zoomStepIndex = 0
    private var minRatio = 1f
    private var maxRatio = 1f
    private var currentRatio = 1f
    private var mainMaxRatio = 1f // 主摄实测 max：2X/4X 走数码还是要切独立长焦
    private var bestBackMaxRatio = 1f // 所有后摄里最大的 max：决定 2X/4X 是否入表
    private var frontMaxRatio = 1f
    /** 能力表原文：长按变焦胶囊弹窗全文回传（长期诊断入口） */
    private val capabilityReport = StringBuilder(320)
    /** 捏合出来的连续值，松手 2s 归整到表内最近档位 */

    /**
     * B5-A 连拍模式：桌面图标点开（ACTION_MAIN / 无 action）= 连拍，拍完不 finish；
     * 被 ACTION_TAKE_WATERMARK_PHOTO 契约调起 = 拍一张 setResult+finish（契约不变）。
     */
    private val burstMode: Boolean by lazy {
        val a = try {
            intent?.action
        } catch (t: Throwable) {
            null
        }
        a == null || a == Intent.ACTION_MAIN
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 最先装崩溃日志器：之后任何线程抛异常都能落盘 + 弹窗（用户可截图回传）
        CrashLogger.install(this)

        // 模板素材一次解码常驻（DESIGN 5.2 第 6 条），之后 draw/烧录复用同一批 Bitmap
        WatermarkRenderer.preload(applicationContext)

        binding = ActivityCaptureBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 原版是全幅裁切预览（无大黑边）：FILL_CENTER + 预览铺满整屏
        try {
            // B6 定案：FILL_CENTER 铺满预览区（像系统相机那样画面放大铺满，无黑边/无遮罩）
            binding.preview.setScaleType(PreviewView.ScaleType.FILL_CENTER)

        } catch (t: Throwable) {
            /* ignore */
        }

        // B15：**每次** onCreate 都重新解析调起参数（旧代码只在 savedInstanceState == null 时做一次）。
        // AppState 是进程单例，personText 这类"不进模型"的内存态在进程被回收后清零；
        // 系统恢复 Activity（savedInstanceState != null）时不再读 extras，调起方传的"作业人"就丢了，
        // 字段回落 prefs 空值 → 水印显示"点击编辑本条内容"占位。configure 是幂等的（extras > prefs > 兜底）。
        AppState.configure(this, intent)
        // B14：调用方自定义标识（表单行 id 等），拍照成功后原样回传
        requestTag = intent?.getStringExtra(WatermarkCamera.EXTRA_REQUEST_TAG)

        // B8b 独立 App 首启一次性初始化：默认经典时间地点 + 4:3（只发生一次，写标志位）
        val firstLaunch = applyFirstLaunchDefaults()

        val prefs = getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
        countdownIndex = countdownSteps.indexOf(
            prefs.getInt(WatermarkCamera.PREF_COUNTDOWN, 0)
        ).coerceAtLeast(0)

        shutterSound = try {
            MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
        } catch (t: Throwable) {
            null
        }

        binding.settingsItem.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.countdownItem.setOnClickListener { cycleCountdown() }
        binding.flashItem.setOnClickListener { cycleFlash() }
        binding.flipItem.setOnClickListener { flipCamera() }
        binding.locationItem.setOnClickListener {
            // B4b：进地点选择页（附近 POI 列表 + 自定义位置），替代旧 toast；返回后 onResume 自动刷新 overlay
            startActivity(Intent(this, LocationPickerActivity::class.java))
        }
        binding.watermarkItem.setOnClickListener { openTemplateDrawer() }
        binding.watermarkItem.setOnLongClickListener {
            openEditDialogOrToast(); true
        }
        binding.shutterButton.setOnClickListener { onShutter() }
        binding.zoomCapsule.setOnClickListener { cycleZoom() }
        // 长期诊断入口：长按胶囊弹出这台机器的变焦能力表（用户可直接截图回传）
        binding.zoomCapsule.setOnLongClickListener {
            showZoomCapabilityDialog()
            true
        }
        // B13：页面永远竖屏锁定，比例/画框一律按竖屏算（横持只有成片变横，界面不动）
        // B6 比例胶囊：点击在 4:3 ↔ 16:9 之间切换，即时生效 + 持久化
        aspectTag = WatermarkCamera.sanitizeAspect(
            prefs.getString(WatermarkCamera.PREF_ASPECT, WatermarkCamera.ASPECT_4_3)
        )
        refreshAspectRatio()
        binding.aspectCapsule.text = aspectTag
        binding.aspectCapsule.setOnClickListener { cycleAspect() }
        if (firstLaunch) {
            // 首启显式同步比例（防御 prefs 读写顺序变化）：标签/比例/胶囊/画框一次到位
            aspectTag = WatermarkCamera.ASPECT_4_3
            refreshAspectRatio()
            binding.aspectCapsule.text = aspectTag
            applyPreviewBox() // root 未量完时内部直接返回，onCreate 末尾的 post 会补一次
        }
        updateCountdownBadge()
        updateFlashUi()

        binding.overlay.pinchListener =
            WatermarkOverlayView.PinchListener { detector -> onPinch(detector) }
        binding.overlay.tapListener = WatermarkOverlayView.TapListener { x, y, double, hot ->
            onPreviewTap(x, y, double, hot)
        }

        rebuildZoomSteps()

        // 权限前移：进取景页一次性批量弹齐（相机 + 定位 + API<=28 的写外部存储）
        requestPermissionsBatch()

        cameraPermission = hasCameraPermission()
        if (cameraPermission) startCamera() else showNoCameraUi()

        // 定位：只检查已授权才用（申请已在上面批量完成，此处不再单独弹窗）
        // B9：不论首启与否都取「离当前定位最近的地点名称」（未锁定才覆盖）；onResume 会再跑一次（带 in-flight 去重）
        if (AppState.requireLocation && LocationProvider.hasPermission(this)) {
            refreshLocationAuto()
        } else {
            binding.overlay.refreshAndInvalidate() // 未授权/开关关闭：地点固定"我在这里"，不阻塞拍照
        }

        // B7：布局完成后按 root 尺寸 + 当前比例算预览画框（宽高比 = 成片比例）
        binding.root.post { applyPreviewBox() }
        // 兜底：首次 post 时 root 可能还没量完（宽高为 0），布局落地后补算一次，避免画框 0dp 看不见
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (binding.previewBox.height <= 0) applyPreviewBox()
        }
    }

    /**
     * 当前照片比例标签（"4:3" / "16:9"）与宽高比。
     * 比例口径统一为**竖屏：宽/高，竖图 < 1**（4:3 → 0.75，16:9 → 0.5625）。
     * 取景画框（applyPreviewBox）与成片裁剪（cropToFrame）共用这一个值，杜绝两处口径漂移。
     */
    private var aspectTag = WatermarkCamera.ASPECT_4_3
    private var aspectRatio = 3f / 4f

    /** B14 调用方自定义标识（如表单行 id）：拍照成功后原样回传到 RESULT_REQUEST_TAG */
    private var requestTag: String? = null

    /**
     * B13 设备物理方向（Surface.ROTATION_0 / 90 / 270），与**屏幕布局方向解耦**：
     * 页面永远竖屏锁定（Manifest portrait），布局/画框一律不动；
     * 这个值只由 OrientationEventListener 提供，用于两件事：
     * 1) 成片 `ImageCapture.targetRotation` → 输出横图（换算见 [CaptureRotation]，B14 已修正 90/270 反了的问题）；
     * 2) 水印叠加层在屏幕上的旋转角度（只有水印变方向，和原版一致）。
     * 180°（竖屏倒置）归并为 0，不处理。
     */
    private var deviceRotation = 0

    /** 传感器方向监听：落在某个正方向的 ±40° 窗口内才切换，避免手持抖动来回跳 */
    private val orientationListener: OrientationEventListener by lazy {
        object : OrientationEventListener(this, SensorManager.SENSOR_DELAY_UI) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation < 0) return // 无传感器：保持 0
                // B14：档位换算抽成纯函数 CaptureRotation.quadrantOf（阈值与原来完全一致）
                val deg = CaptureRotation.quadrantOf(orientation)
                if (deg == deviceRotation) return
                deviceRotation = deg
                applyTargetRotation()
                binding.overlay.rotationDeg = deg
                binding.overlay.refreshAndInvalidate()
                Log.d(
                    TAG_BURN,
                    "设备方向 deg=$deg 比例=$aspectTag 照片比例=${photoAspectRatio()} " +
                        "画框=${binding.previewBox.width}x${binding.previewBox.height}"
                )
            }
        }
    }

    /** 方向名（只用于日志）：界面恒竖屏，这里报的是成片方向 */
    private fun dirName(): String = if (deviceRotation == 0) "竖" else "横"

    /**
     * 成片宽/高比：屏幕恒竖，故竖持 = 3/4(4:3)、9/16(16:9)；
     * 横持（deviceRotation 90/270）时取倒数 → 4/3、16/9，照片就是横的。
     * 公式仍在 WatermarkCamera.aspectRatioFor 里，杜绝两处各写一套。
     */
    private fun photoAspectRatio(): Float =
        WatermarkCamera.aspectRatioFor(aspectTag, deviceRotation == 0)

    /** 预览/画框用的竖屏比例（界面恒竖屏） */
    private fun refreshAspectRatio() {
        aspectRatio = WatermarkCamera.aspectRatioFor(aspectTag, true)
    }

    /**
     * 成片方向：只有 ImageCapture 跟随设备物理方向（0/90/270），
     * 横持时 JPEG 就是 4000x3000 横图；**Preview 永远 0**（界面与预览画面都不动，和原版一致）。
     * 绑定用例与设备方向变化时都调用；失败静默（旧机型不支持运行时改，绑定时已设默认值）。
     */
    /**
     * 成片方向：只有 ImageCapture 跟随设备物理方向（0/90/270），
     * 横持时 JPEG 就是 4000x3000 横图；**Preview 永远 ROTATION_0**（界面与预览画面都不动，和原版一致）。
     * 绑定用例与设备方向变化时都调用；失败静默（旧机型不支持运行时改，绑定时已设默认值）。
     */
    private fun applyTargetRotation() {
        try {
            previewUseCase?.targetRotation = Surface.ROTATION_0
        } catch (t: Throwable) {
            /* ignore */
        }
        try {
            // B14：targetRotation 要的是 Surface.ROTATION_* 常量，且必须等于「屏幕若自动旋转时
            // Display.getRotation() 的值」。档位 90（左边朝上）→ ROTATION_270，270（右边朝上）→ ROTATION_90。
            // 旧代码把两个常量写反（90→ROTATION_90 / 270→ROTATION_270），CameraX 写进 JPEG/EXIF 的
            // 转正角度差 180，decodeAndUpright 忠实照转 ⇒ 横屏成片上下颠倒（竖屏不受影响）。
            imageCapture?.targetRotation = CaptureRotation.targetRotationOf(deviceRotation)
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    /**
     * 预览画框：让 previewBox 的宽高比 == aspectRatio（**恒为竖屏宽/高**，界面永不旋转）。
     * 4:3 → 竖的 3:4 画框，上下留黑边；16:9 → 9:16 画框，几乎铺满屏幕。
     * 黑边来自根布局黑色背景，**不画任何遮罩/边框**。
     * PreviewView 保持 FILL_CENTER：画框与成片同比例 → 4:3 不裁切、16:9 只裁左右，
     * 与 cropToFrame() 的裁剪方向完全一致，这是「所见即所得」的关键。
     * 只在布局完成/切比例后调用，不在 onDraw 里调用（红线 5.2）。
     * B13：横持手机时**这里什么都不变**（画框形状、位置、gravity 都恒为竖屏那套），
     * 只有水印叠加层自己转 90°、成片自己变横 —— 和原版一致。
     */

    /**
     * B8b 独立 App 首次启动（仅桌面图标启动 burstMode、且 wm_first_launch_done 未写）：
     * 模板置为经典时间地点、比例强制 4:3（写 PREF_ASPECT，后续 aspectTag/aspectRatio/胶囊/画框同步），
     * 写标志位保证**只发生一次**；返回 true 表示本次还要触发「最近地点名称」定位。
     * 后续启动一律沿用用户上次的模板/比例/地点。
     */
    private fun applyFirstLaunchDefaults(): Boolean {
        if (!burstMode) return false
        val prefs = getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(WatermarkCamera.PREF_FIRST_LAUNCH_DONE, false)) return false
        // 首次启动默认经典模板；但调起方显式传了模板（作业详情 → 工程记录）时必须尊重，不能覆盖
        if (intent?.hasExtra(WatermarkCamera.EXTRA_TEMPLATE) != true) {
            AppState.setTemplate(this, WatermarkTemplates.ID_CLASSIC)
        }
        prefs.edit()
            .putString(WatermarkCamera.PREF_ASPECT, WatermarkCamera.ASPECT_4_3)
            .putBoolean(WatermarkCamera.PREF_FIRST_LAUNCH_DONE, true)
            .apply()
        return true
    }

    private fun applyPreviewBox() {
        try {
            val areaW = binding.root.width
            val areaH = binding.root.height
            if (areaW <= 0 || areaH <= 0) return
            val r = if (aspectRatio > 0.01f) aspectRatio else (3f / 4f)
            var bw = areaW
            var bh = (areaW / r).toInt()
            if (bh > areaH) { // 极端矮屏：按高度收缩，宽度等比
                bh = areaH
                bw = (bh * r).toInt()
            }
            // 画框贴顶栏下沿（上方不留大黑区），剩余空间留到底部；
            // B13：**恒为竖屏这一套**，横持手机时也不改布局，水印叠加层自己旋转。
            val topInset = binding.topBar.height
            val topMargin = if (bh + topInset <= areaH) topInset else 0
            val gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            val lp = android.widget.FrameLayout.LayoutParams(bw, bh, gravity)
            lp.topMargin = topMargin
            binding.previewBox.layoutParams = lp
            binding.overlay.refreshAndInvalidate()
            // 布局落地后 overlay 尺寸才更新：再刷一次，保证水印按新画框（新短边基准）重排
            binding.previewBox.post { binding.overlay.refreshAndInvalidate() }
            Log.d(
                TAG_BURN,
                "取景画框 方向=${dirName()} 比例=$aspectTag ratio=$aspectRatio " +
                    "屏=${areaW}x$areaH 画框=${bw}x$bh top=$topMargin"
            )
        } catch (t: Throwable) {
            /* ignore：取不到尺寸时保持上一次画框 */
        }
    }

    /** 点击比例胶囊：4:3 ↔ 16:9（只有这两档），即时生效 + 持久化 + toast */
    private fun cycleAspect() {
        aspectTag = if (aspectTag == WatermarkCamera.ASPECT_16_9) {
            WatermarkCamera.ASPECT_4_3
        } else {
            WatermarkCamera.ASPECT_16_9
        }
        persistAspect()
        applyPreviewBox()
        binding.overlay.refreshAndInvalidate()
        toast(getString(R.string.wm_aspect_changed, aspectTag))
    }

    /** 写 prefs + 刷新胶囊文本（比例标签来源单一，取景页/设置页共用同一个 key） */
    private fun persistAspect() {
        refreshAspectRatio() // 界面恒竖屏
        try {
            getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(WatermarkCamera.PREF_ASPECT, aspectTag).apply()
        } catch (t: Throwable) {
            /* ignore */
        }
        try {
            binding.aspectCapsule.text = aspectTag
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    // ---------------------------------------------------------------- 权限（一次弹齐）

    private fun hasCameraPermission(): Boolean =
        try {
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }

    /** CAMERA + FINE/COARSE_LOCATION（API<=28 追加 WRITE_EXTERNAL_STORAGE），未授予的一次性弹齐 */
    private fun requestPermissionsBatch() {
        val wanted = ArrayList<String>(4)
        wanted.add(Manifest.permission.CAMERA)
        wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = ArrayList<String>(wanted.size)
        for (p in wanted) {
            val granted = try {
                ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
            } catch (t: Throwable) {
                false
            }
            if (!granted) missing.add(p)
        }
        if (missing.isEmpty()) return
        try {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        } catch (t: Throwable) {
            /* 弹窗失败（部分 ROM 限制）：页面照常运行，相机走无权限 UI */
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        // 授权/拒绝都不阻塞页面：只刷新相机可用性与定位刷新
        cameraPermission = hasCameraPermission()
        if (cameraPermission) {
            if (camera == null && !cameraStartRequested) startCamera()
        } else {
            showNoCameraUi()
            toastRes(R.string.wm_no_camera_permission)
        }
        if (AppState.requireLocation && LocationProvider.hasPermission(this)) {
            refreshLocation()
        } else {
            binding.overlay.refreshAndInvalidate()
        }
    }

    // ---------------------------------------------------------------- 顶栏

    private fun cycleCountdown() {
        cancelCountdown()
        countdownIndex = (countdownIndex + 1) % countdownSteps.size
        updateCountdownBadge()
    }

    private fun updateCountdownBadge() {
        val seconds = countdownSteps[countdownIndex]
        if (seconds == 0) {
            binding.countdownBadge.visibility = View.GONE
        } else {
            binding.countdownBadge.visibility = View.VISIBLE
            binding.countdownBadge.text = seconds.toString()
        }
    }

    /** 闪光灯：关 → 开 → 常亮 → 关（三态，图形/徽章同步） */
    private fun cycleFlash() {
        if (camera == null || !hasFlashUnit) {
            flashState = FLASH_OFF // 无闪光灯设备：只有"关"
            updateFlashUi()
            return
        }
        flashState = (flashState + 1) % 3
        applyFlash()
    }

    private fun applyFlash() {
        val capture = imageCapture ?: run {
            flashState = FLASH_OFF
            updateFlashUi()
            return
        }
        val cam = camera ?: run {
            flashState = FLASH_OFF
            updateFlashUi()
            return
        }
        if (!hasFlashUnit) {
            flashState = FLASH_OFF
            updateFlashUi()
            return
        }
        try {
            when (flashState) {
                FLASH_ON -> {
                    capture.setFlashMode(ImageCapture.FLASH_MODE_ON)
                    cam.cameraControl.enableTorch(false)
                }
                FLASH_TORCH -> {
                    // 预览常亮靠 torch；拍照本身不再补一次闪光
                    capture.setFlashMode(ImageCapture.FLASH_MODE_OFF)
                    cam.cameraControl.enableTorch(true)
                }
                else -> {
                    capture.setFlashMode(ImageCapture.FLASH_MODE_OFF)
                    cam.cameraControl.enableTorch(false)
                }
            }
        } catch (t: Throwable) {
            // 无声学/无闪光灯机型：setFlashMode / enableTorch 会抛 IllegalStateException → 回落"关"
            try {
                capture.setFlashMode(ImageCapture.FLASH_MODE_OFF)
            } catch (t2: Throwable) {
                /* ignore */
            }
            flashState = FLASH_OFF
        }
        updateFlashUi()
    }

    private fun updateFlashUi() {
        val icon: Int
        val badge: Int
        when (flashState) {
            FLASH_ON -> {
                icon = R.drawable.ic_wm_flash
                badge = R.string.wm_flash_on_badge
            }
            FLASH_TORCH -> {
                icon = R.drawable.ic_wm_flash_torch
                badge = R.string.wm_flash_torch_badge
            }
            else -> {
                icon = R.drawable.ic_wm_flash_off
                badge = R.string.wm_flash_off_badge
            }
        }
        try {
            binding.flashIcon.setImageResource(icon)
            binding.flashBadge.text = getString(badge)
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun flipCamera() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        flashState = FLASH_OFF // 切摄像头后闪光灯重置为关
        updateFlashUi()
        currentRatio = 1f // 切前后摄回到 1.0X
        pendingRatioAfterRebind = null
        rebuildZoomSteps()
        val provider = cameraProvider ?: return // 相机还没起来：只切标志，权限/启动流程再绑
        bindUseCases(selectorForCurrentLens())
    }

    private fun selectorForCurrentLens(): CameraSelector = when {
        lensFacing == CameraSelector.LENS_FACING_FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
        mainSelector != null -> mainSelector!!
        else -> CameraSelector.DEFAULT_BACK_CAMERA
    }

    // ---------------------------------------------------------------- 相机

    private fun showNoCameraUi() {
        cameraReady = false
        try {
            binding.noCameraText.visibility = View.VISIBLE
            binding.shutterButton.isEnabled = false
            binding.shutterButton.alpha = 0.4f
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun hideNoCameraUi() {
        try {
            binding.noCameraText.visibility = View.GONE
            binding.shutterButton.isEnabled = true
            binding.shutterButton.alpha = 1f
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun startCamera() {
        cameraStartRequested = true
        val future = try {
            ProcessCameraProvider.getInstance(this)
        } catch (t: Throwable) {
            cameraStartRequested = false
            showNoCameraUi()
            return
        }
        try {
            future.addListener({
                val provider = try {
                    future.get()
                } catch (t: Throwable) {
                    null
                }
                if (provider == null) {
                    cameraStartRequested = false
                    showNoCameraUi()
                    toastRes(R.string.wm_capture_failed)
                    return@addListener
                }
                cameraProvider = provider
                enumerateLenses(provider)
                bindUseCases(selectorForCurrentLens())
            }, ContextCompat.getMainExecutor(this))
        } catch (t: Throwable) {
            cameraStartRequested = false
            showNoCameraUi()
        }
    }

    /**
     * 枚举所有 camera 建变焦能力表（B5）：
     * 主摄 = DEFAULT_BACK.filter 选中的第一台；广角候选 = minZoomRatio<1；长焦候选 = maxZoomRatio>=4。
     * zoomState 未就绪（读不到值）的后摄仍留作广角候选，真点到 0.6X 绑定时再验货。
     * 全过程写进 capabilityReport（长按胶囊弹窗可见）+ logcat WmZoom。
     */
    private fun enumerateLenses(provider: ProcessCameraProvider) {
        mainSelector = null
        wideSelector = null
        teleSelector = null
        mainMaxRatio = 1f
        bestBackMaxRatio = 1f
        frontMaxRatio = 1f
        capabilityReport.setLength(0)
        try {
            val infos: List<CameraInfo> = provider.availableCameraInfos
            capabilityReport.append("camera 总数=").append(infos.size).append("（Android ")
                .append(Build.VERSION.SDK_INT).append("）\n")
            val defaultPicked = try {
                CameraSelector.DEFAULT_BACK_CAMERA.filter(infos)
            } catch (t: Throwable) {
                null
            }
            val backs = ArrayList<CameraInfo>(4)
            if (defaultPicked != null && defaultPicked.isNotEmpty()) backs.add(defaultPicked[0])
            for (info in infos) {
                if (backs.contains(info)) continue
                val facing = try {
                    selectorOf(info)?.lensFacing
                } catch (t: Throwable) {
                    null
                }
                if (facing == CameraSelector.LENS_FACING_BACK) {
                    backs.add(info)
                } else if (facing == CameraSelector.LENS_FACING_FRONT) {
                    val r = rangeOf(info)
                    frontMaxRatio = maxOf(frontMaxRatio, r.second)
                    reportCamera(info, "前摄", r)
                }
            }
            capabilityReport.append("后摄数量=").append(backs.size).append('\n')
            for (i in backs.indices) {
                val info = backs[i]
                val selector = selectorOf(info)
                val r = rangeOf(info)
                reportCamera(info, if (i == 0) "后摄#0(主摄)" else "后摄#$i", r)
                if (i == 0) {
                    mainSelector = selector
                    mainMaxRatio = if (r.second > 1f) r.second else 1f
                    if (r.second > bestBackMaxRatio) bestBackMaxRatio = r.second
                    continue
                }
                if (r.first >= 0f && r.first < 1f && wideSelector == null) {
                    wideSelector = selector
                    capabilityReport.append("  → 定为广角候选\n")
                } else if (r.second >= 4f && teleSelector == null) {
                    teleSelector = selector
                    capabilityReport.append("  → 定为长焦候选\n")
                } else if (r.first < 0f && wideSelector == null) {
                    wideSelector = selector // 能力未知：先用后验（绑定时 zoomState 验货）
                    capabilityReport.append("  → zoom 能力未知，先作广角候选（点到 0.6X 验货）\n")
                }
                if (r.second > bestBackMaxRatio) bestBackMaxRatio = r.second
            }
        } catch (t: Throwable) {
            wideSelector = null
            teleSelector = null
            capabilityReport.append("枚举失败：").append(t.javaClass.name).append(' ')
                .append(t.message ?: "").append('\n')
        }
        Log.d(TAG_ZOOM, capabilityReport.toString())
        rebuildZoomSteps()
    }

    /** zoom 范围：读不到 zoomState 返回 (-1,-1)（能力未知） */
    private fun rangeOf(info: CameraInfo?): Pair<Float, Float> {
        val state = try {
            info?.zoomState?.value
        } catch (t: Throwable) {
            null
        } ?: return -1f to -1f
        return try {
            state.minZoomRatio to state.maxZoomRatio
        } catch (t: Throwable) {
            -1f to -1f
        }
    }

    private fun reportCamera(info: CameraInfo?, tag: String, r: Pair<Float, Float>) {
        capabilityReport.append(tag).append(' ').append(cameraLabel(info))
            .append(" zoom=[").append(fmtRatio(r.first)).append(',').append(fmtRatio(r.second))
            .append("]\n")
    }

    /** 机器可读的 camera 标识：cameraId（反射取，不依赖 camera2 interop）+ 闪光灯 */
    private fun cameraLabel(info: CameraInfo?): String {
        if (info == null) return "camera=null"
        val flash = try {
            if (info.hasFlashUnit()) "+flash" else ""
        } catch (t: Throwable) {
            ""
        }
        return describeId(info) + flash
    }

    /** getCameraId 在不同版本返回 int 或 String：反射取，拿不到退回对象哈希 */
    private fun describeId(info: CameraInfo): String {
        val fallback = "h" + Integer.toHexString(System.identityHashCode(info))
        return try {
            val m = info.javaClass.methods.firstOrNull {
                it.name == "getCameraId" && it.parameterTypes.isEmpty()
            } ?: return fallback
            when (val v = try {
                m.invoke(info)
            } catch (t: Throwable) {
                null
            }) {
                is Int -> "id=$v"
                is String -> "id=$v"
                else -> fallback
            }
        } catch (t: Throwable) {
            fallback
        }
    }

    private fun selectorOf(info: CameraInfo?): CameraSelector? =
        try {
            info?.cameraSelector
        } catch (t: Throwable) {
            null
        }

    /**
     * 目标倍率表（B6，仅点击胶囊时用）：后置 = [0.6X(有广角候选且未验货失败), 1.0X, 2.0X(后摄 max>=2), 4.0X(max>=4)]；
     * 10.0X **不进预设**（只由捏合自由缩放到达）；只有主摄且 max<2 的机器 → 退化成 [1.0X]；
     * 前置 = [1.0X] + (max>=2 时 2.0X)。全部 clamp 进当前镜头 [min,max]。
     */
    private fun rebuildZoomSteps() {
        val previous = if (zoomSteps.isEmpty()) 1f
        else zoomSteps[zoomStepIndex.coerceIn(0, zoomSteps.size - 1)]
        zoomSteps.clear()
        // B6：档位全部按**真实能力**生成并 clamp 进当前镜头的 [min,max]
        val lo = if (minRatio > 0f) minRatio else 1f
        val hi = if (maxRatio >= lo) maxRatio else lo
        fun add(v: Float) {
            val c = v.coerceIn(lo, hi)
            if (zoomSteps.none { abs(it - c) < 0.01f }) zoomSteps.add(c)
        }
        if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            add(1f)
            val cap = maxOf(frontMaxRatio, maxRatio)
            if (cap >= 2f) add(2f)
            if (cap >= 4f) add(4f)
        } else {
            // 0.6X 只有真的存在广角镜头才入表（本机没有 → 永不出现）
            if (wideSelector != null && !wideRejected) add(0.6f)
            add(1f)
            val cap = maxOf(bestBackMaxRatio, maxRatio)
            if (cap >= 2f) add(2f)
            if (cap >= 4f) add(4f)
        }
        if (zoomSteps.isEmpty()) zoomSteps.add(1f)
        zoomStepIndex = nearestStepIndex(previous)
        Log.d(
            TAG_ZOOM,
            "重建目标表=" + tableText() + " 当前镜头=" + lensName() +
                " 范围=[" + fmtRatio(lo) + "," + fmtRatio(hi) + "]" +
                " mainMax=" + fmtRatio(mainMaxRatio) + " bestBackMax=" + fmtRatio(bestBackMaxRatio) +
                " frontMax=" + fmtRatio(frontMaxRatio) +
                " wide=" + selName(wideSelector) + " tele=" + selName(teleSelector) +
                " wideRejected=" + wideRejected + " 索引=" + zoomStepIndex
        )
    }

    private fun bindUseCases(selector: CameraSelector) {
        val provider = cameraProvider ?: return
        cameraReady = false
        val preview = Preview.Builder()
            .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_4_3)
            .build()

        try {
            preview.setSurfaceProvider(binding.preview.surfaceProvider)
        } catch (t: Throwable) {
            /* ignore */
        }
        val mode = if (fallbackCaptureMode) {
            ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        } else {
            ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
        }
        val capture = try {
            ImageCapture.Builder()
                .setCaptureMode(mode)
                .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_4_3)
                .setJpegQuality(JPEG_QUALITY)
                .build()
        } catch (t: Throwable) {
            ImageCapture.Builder().build()
        }
        imageCapture = capture
        previewUseCase = preview
        applyTargetRotation()
        try {
            provider.unbindAll()
            val cam = provider.bindToLifecycle(this, selector, preview, capture)
            onCameraBound(cam, selector)
        } catch (t: Throwable) {
            // 目标镜头绑不上：先退主摄，主摄也失败才算无可用相机
            val main = mainSelector
            val fallback = if (selector !== main && main != null) main else null
            val retry = fallback?.let {
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(this, it, preview, capture)
                } catch (t2: Throwable) {
                    null
                }
            }
            if (retry != null) {
                onCameraBound(retry, fallback!!)
            } else {
                camera = null
                imageCapture = null
                previewUseCase = null
                cameraStartRequested = false
                showNoCameraUi()
                toastRes(R.string.wm_capture_failed)
            }
        }
    }

    private fun onCameraBound(cam: Camera, selector: CameraSelector) {
        camera = cam
        boundSelector = selector
        hasFlashUnit = try {
            cam.cameraInfo.hasFlashUnit()
        } catch (t: Throwable) {
            false
        }
        cameraReady = true
        cameraStartRequested = false
        hideNoCameraUi()
        Log.d(
            TAG_ZOOM,
            "bind 成功 镜头=" + selName(selector) + " " + cameraLabel(
                try {
                    cam.cameraInfo
                } catch (t: Throwable) {
                    null
                }
            )
        )
        observeZoom(cam)
        applyFlash() // 重新绑定后按当前三态恢复（含 torch 常亮）
    }

    private fun observeZoom(cam: Camera) {
        try {
            cam.cameraInfo.zoomState?.value?.let {
                applyZoomState(it.minZoomRatio, it.maxZoomRatio, it.zoomRatio)
            }
            cam.cameraInfo.zoomState?.observe(this) { state ->
                if (state != null) {
                    applyZoomState(state.minZoomRatio, state.maxZoomRatio, state.zoomRatio)
                }
            }
        } catch (t: Throwable) {
            minRatio = 1f
            maxRatio = 1f
        }
    }

    private fun applyZoomState(min: Float, max: Float, ratio: Float) {
        minRatio = min
        maxRatio = if (max > min) max else min + 1f
        currentRatio = ratio
        // 胶囊显示**实际生效**倍率（来自 zoomState，不是请求值）
        try {
            binding.zoomCapsule.text = String.format(Locale.CHINA, "%.1fX", ratio)
        } catch (t: Throwable) {
            /* ignore */
        }
        val capChanged = refreshCapabilities(min, max, ratio)
        // 广角候选验货：绑定后实际最小倍率仍 >=1 → 它不是广角（景深/微摄），永久去掉 0.6X 档并回主摄
        if (!wideRejected && wideSelector != null && boundSelector === wideSelector && min >= 1f) {
            wideRejected = true
            pendingRatioAfterRebind = null
            Log.d(TAG_ZOOM, "广角验货失败：${selName(wideSelector)} 实际 min=${fmtRatio(min)} → 去掉 0.6X 档")
            rebuildZoomSteps()
            val main = mainSelector
            if (main != null && boundSelector !== main) {
                bindUseCases(main)
                return
            }
        }
        val pending = pendingRatioAfterRebind
        if (pending != null) {
            pendingRatioAfterRebind = null
            setRatio(pending)
            return
        }
        // 能力变大（如主摄 max 原来未知、绑定后才报到 6X）→ 目标表要重算
        if (capChanged) rebuildZoomSteps() else syncZoomStepIndex()
    }

    /** 绑定后实测范围回填能力表；跨越 2X/4X 入表阈值时返回 true（调用方重建目标表） */
    private fun refreshCapabilities(min: Float, max: Float, ratio: Float): Boolean {
        Log.d(
            TAG_ZOOM,
            "zoomState ${selName(boundSelector)} min=${fmtRatio(min)} max=${fmtRatio(max)} ratio=${fmtRatio(ratio)}"
        )
        return try {
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                val old = frontMaxRatio
                if (max > frontMaxRatio) frontMaxRatio = max
                thresholdCrossed(old, frontMaxRatio)
            } else {
                val old = bestBackMaxRatio
                if (max > bestBackMaxRatio) bestBackMaxRatio = max
                if (boundSelector === mainSelector && max > mainMaxRatio) mainMaxRatio = max
                thresholdCrossed(old, bestBackMaxRatio)
            }
        } catch (t: Throwable) {
            false
        }
    }

    private fun thresholdCrossed(oldMax: Float, newMax: Float): Boolean =
        (oldMax >= 2f) != (newMax >= 2f) || (oldMax >= 4f) != (newMax >= 4f)

    private fun syncZoomStepIndex() {
        for (i in zoomSteps.indices) {
            if (abs(zoomSteps[i] - currentRatio) < 0.12f) {
                zoomStepIndex = i
                return
            }
        }
    }

    /** 点击胶囊：按**目标倍率表**循环（不再用 linear 等分推档），跨镜头必要时 rebind */
    private fun cycleZoom() {
        val cam = camera ?: return
        if (zoomSteps.size <= 1) {
            // B6：单档机器（前置 max=1.00 / 后置只有主摄）点击不再静默，给明确提示
            Log.d(TAG_ZOOM, "这台机器只有 1 档 ${tableText()}，点击忽略")
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                toast(getString(R.string.wm_zoom_front_unsupported))
            } else {
                toast(getString(R.string.wm_zoom_single_step, tableText()))
            }
            return
        }
        zoomStepIndex = (zoomStepIndex + 1) % zoomSteps.size
        val target = zoomSteps[zoomStepIndex]
        Log.d(TAG_ZOOM, "点击切档 索引=$zoomStepIndex 目标=${fmtRatio(target)}X 当前=${fmtRatio(currentRatio)}X")
        applyTargetRatio(target)
    }

    private fun applyTargetRatio(target: Float) {
        val cam = camera ?: return
        val main = mainSelector
        if (target < 1f) {
            // 0.6X 只能由广角独立镜头提供：不在广角上就 rebind
            val wide = wideSelector
            if (wide != null && boundSelector !== wide) {
                rebindTo(wide, target, "目标 <1X 走广角")
                return
            }
        } else if (main != null && boundSelector !== main) {
            // 挂在广角/长焦上但目标是 1X 及以上：能回主摄就回主摄（数码变焦比副摄放大清晰）
            val tele = teleSelector
            if (target > mainMaxRatio && tele != null && boundSelector !== tele) {
                rebindTo(tele, target, "目标超主摄 max=${fmtRatio(mainMaxRatio)} 走长焦")
            } else {
                rebindTo(main, target, "回主摄做数码变焦")
            }
            return
        }
        if (target > maxRatio) {
            val tele = teleSelector
            if (tele != null && boundSelector !== tele) {
                rebindTo(tele, target, "目标超当前镜头 max=${fmtRatio(maxRatio)} 走长焦")
                return
            }
            Log.d(
                TAG_ZOOM,
                "目标 ${fmtRatio(target)}X 超 ${selName(boundSelector)} 上限 ${fmtRatio(maxRatio)}，无长焦候选 → clamp 到上限"
            )
        }
        setRatio(target)
    }

    /** rebind 到指定镜头，目标倍率在 zoomState 到位后由 applyZoomState 落地 */
    private fun rebindTo(selector: CameraSelector, target: Float, why: String) {
        Log.d(TAG_ZOOM, "$why：rebind → ${selName(selector)}，随后 setZoomRatio(${fmtRatio(target)})")
        pendingRatioAfterRebind = target
        bindUseCases(selector)
    }

    /** 直接 setZoomRatio（真机表现：setLinearZoom 会落到 1.4X/2.2X 这种非常规值） */
    private fun setRatio(ratio: Float) {
        val cam = camera ?: return
        val target = ratio.coerceIn(minRatio, maxRatio) // 越界会 IllegalArgumentException，先 clamp
        try {
            cam.cameraControl.setZoomRatio(target)
            Log.d(
                TAG_ZOOM,
                "setZoomRatio 请求=${fmtRatio(ratio)} clamp=${fmtRatio(target)} 镜头=${selName(boundSelector)}"
            )
        } catch (t: Throwable) {
            // 个别 HAL 不支持 ratio 接口：退回 linear 试一次（结果仍回显在 zoomState 上）
            try {
                val l = ratioToLinear(target)
                cam.cameraControl.setLinearZoom(l)
                Log.d(TAG_ZOOM, "setZoomRatio 失败(${t.javaClass.simpleName}) 退回 linear=${"%.3f".format(l)}")
            } catch (t2: Throwable) {
                Log.w(TAG_ZOOM, "该镜头不可变焦：${t2.javaClass.simpleName}")
            }
        }
    }

    private fun onPinch(detector: ScaleGestureDetector) {
        val cam = camera ?: return
        // B6：捏合自由缩放，上限取 cameraInfo.zoomState.maxZoomRatio（本机 10.0）；松手保持当前倍率，不归整预设档
        val target = (currentRatio * detector.scaleFactor).coerceIn(minRatio, maxRatio)
        try {
            cam.cameraControl.setZoomRatio(target)
        } catch (t: Throwable) {
            /* 不支持变焦 */
        }
    }

    private fun nearestStepIndex(ratio: Float): Int {
        var best = 0
        var bestDiff = Float.MAX_VALUE
        for (i in zoomSteps.indices) {
            val d = abs(zoomSteps[i] - ratio)
            if (d < bestDiff) {
                bestDiff = d
                best = i
            }
        }
        return best
    }

    private fun tableText(): String = zoomSteps.joinToString("/") { fmtRatio(it) } + "X"

    private fun fmtRatio(v: Float): String =
        if (v < 0f) "?" else String.format(Locale.CHINA, "%.2f", v)

    private fun lensName(): String =
        if (lensFacing == CameraSelector.LENS_FACING_FRONT) "前置" else "后置"

    private fun selName(sel: CameraSelector?): String {
        if (sel == null) return "null"
        val role = when {
            sel === boundSelector -> "当前镜头"
            sel === mainSelector -> "主摄"
            sel === wideSelector -> "广角候选"
            sel === teleSelector -> "长焦候选"
            else -> "其他"
        }
        val facing = try {
            sel.lensFacing
        } catch (t: Throwable) {
            -1
        }
        return "$role(${if (facing == CameraSelector.LENS_FACING_FRONT) "前" else "后"} #" +
            Integer.toHexString(System.identityHashCode(sel)) + ")"
    }

    /** 长按变焦胶囊：把能力表全文弹窗显示，用户截图即可回传诊断（长期保留） */
    private fun showZoomCapabilityDialog() {
        val text = buildCapabilityReport()
        Log.d(TAG_ZOOM, "能力表弹窗：\n" + text)
        try {
            AlertDialog.Builder(this)
                .setTitle("这台机器的变焦能力表")
                .setMessage(text)
                .setCancelable(true)
                .setPositiveButton(R.string.wm_ok) { d, _ -> d.dismiss() }
                .show()
        } catch (t: Throwable) {
            toastRes(R.string.wm_capture_failed)
        }
    }

    private fun buildCapabilityReport(): String = buildString {
        append(capabilityReport)
        append("--- 运行时 ---\n")
        append("当前绑定=").append(selName(boundSelector)).append('\n')
        append("当前范围=[").append(fmtRatio(minRatio)).append(',').append(fmtRatio(maxRatio))
        append("] 实际生效=").append(fmtRatio(currentRatio)).append('\n')
        append("点击档位表=").append(tableText()).append(" 索引=").append(zoomStepIndex).append('\n')
        append("主摄max=").append(fmtRatio(mainMaxRatio))
        append(" 后摄最大max=").append(fmtRatio(bestBackMaxRatio))
        append(" 前摄max=").append(fmtRatio(frontMaxRatio)).append('\n')
        append("广角候选=").append(selName(wideSelector))
        append(" 长焦候选=").append(selName(teleSelector))
        append(" 广角验货失败=").append(wideRejected).append('\n')
        append("说明：本机仅开放 1 颗后摄时，4X 以上由系统 HAL 决定是否启用长焦。\n")
        append(if (burstMode) "拍照模式=连拍（桌面图标打开）" else "拍照模式=单张回传（契约调起）")
    }

    /** CameraX 的 linear 是 zoomRatio 的对数归一化，这里同公式反解 */
    private fun ratioToLinear(ratio: Float): Float {
        val min = minRatio
        val max = maxRatio
        if (max <= min) return 0f
        val r = ratio.coerceIn(min, max)
        if (r <= min) return 0f
        if (r >= max) return 1f
        return ((ln(r) - ln(min)) / (ln(max) - ln(min))).toFloat().coerceIn(0f, 1f)
    }

    // ---------------------------------------------------------------- 拍照流水线

    private fun onShutter() {
        if (counting) {
            cancelCountdown() // 倒计时中再点快门 = 取消
            return
        }
        if (processing) {
            toastRes(R.string.wm_camera_busy)
            return
        }
        // 相机未绑定完成（provider/使用例还没就绪）：直接忽略这次点击，不进拍照路径
        if (!cameraReady || camera == null || imageCapture == null) {
            toastRes(
                if (cameraPermission) R.string.wm_camera_busy else R.string.wm_no_camera_permission
            )
            return
        }
        Log.d(
            TAG_SHUTTER,
            "按下快门 mode=${if (burstMode) "连拍" else "单张"} ready=$cameraReady ratio=${fmtRatio(currentRatio)} zoomTable=${tableText()}"
        )
        playShutterFeedback()
        if (countdownSteps[countdownIndex] > 0) {
            startCountdown()
        } else {
            launchCapture()
        }
    }

    private fun playShutterFeedback() {
        try {
            shutterSound?.play(MediaActionSound.SHUTTER_CLICK)
        } catch (t: Throwable) {
            /* 无声反馈也可 */
        }
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            try {
                countdownRemaining -= 1
                if (countdownRemaining <= 0) {
                    counting = false
                    binding.countdownText.visibility = View.GONE
                    launchCapture()
                } else {
                    binding.countdownText.text = countdownRemaining.toString()
                    mainHandler.postDelayed(this, 1000L)
                }
            } catch (t: Throwable) {
                counting = false
                try {
                    binding.countdownText.visibility = View.GONE
                } catch (t2: Throwable) {
                    /* ignore */
                }
            }
        }
    }

    private fun startCountdown() {
        counting = true
        countdownRemaining = countdownSteps[countdownIndex]
        binding.countdownText.text = countdownRemaining.toString()
        binding.countdownText.visibility = View.VISIBLE
        mainHandler.postDelayed(countdownTick, 1000L)
    }

    private fun cancelCountdown() {
        if (!counting) return
        counting = false
        mainHandler.removeCallbacks(countdownTick)
        binding.countdownText.visibility = View.GONE
    }

    /** 主线程只做到这一步：拿文件对象 + takePicture 发起（<50ms），随后立即返回可再按 */
    private fun launchCapture() {
        val capture = imageCapture
        if (capture == null || !cameraReady) {
            toastRes(R.string.wm_no_camera_permission)
            return
        }
        processing = true
        val file = try {
            buildOutputFile()
        } catch (t: Throwable) {
            processing = false
            toastRes(R.string.wm_capture_failed)
            return
        }
        Log.d(TAG_SHUTTER, "发起 takePicture 临时文件=${file.name} mode=${if (burstMode) "连拍" else "单张"}")
        try {
            capture.takePicture(
                ioThread,
                object : ImageCapture.OnImageCapturedCallback() {
                    // 整个回调整块兜 try：异常逃出去会直接崩在 CameraX/后台线程上
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            val degrees = try {
                                image.imageInfo?.rotationDegrees ?: 0
                            } catch (t: Throwable) {
                                0
                            }
                            handleCaptured(image, file, degrees)
                        } catch (t: Throwable) {
                            try {
                                image.close()
                            } catch (t2: Throwable) {
                                /* already closed */
                            }
                            captureDoneFailure()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        captureDoneFailure()
                    }
                }
            )
            mainHandler.postDelayed(captureWatchdog, CAPTURE_WATCHDOG_MS)
        } catch (t: Throwable) {
            processing = false
            toastRes(R.string.wm_capture_failed)
        }
    }

    /**
     * 拍照失败统一出口：首次失败时换一种 capture mode 重新绑定再给一次机会
     * （MINIMIZE_LATENCY 与 MAXIMIZE_QUALITY 在部分 API<=28 机型上一个能用一个走不通）。
     */
    private fun captureDoneFailure() {
        mainHandler.removeCallbacks(captureWatchdog)
        processing = false
        mainHandler.post {
            if (!fallbackCaptureMode) {
                fallbackCaptureMode = true
                if (cameraReady && cameraProvider != null) {
                    bindUseCases(boundSelector ?: selectorForCurrentLens())
                    return@post
                }
            }
            toastRes(R.string.wm_capture_failed)
        }
    }

    /** 运行在 ioThread：写盘 → 解码 → EXIF 旋正 → 烧录 → 重压缩 q85 → 回主线程 */
    private fun handleCaptured(image: ImageProxy, file: File, rotationDegrees: Int) {
        try {
            val bytes = jpegBytes(image)
            Log.d(TAG_SHUTTER, "回调到达 bytes=${bytes.size} rotate=$rotationDegrees mode=${if (burstMode) "连拍" else "单张"}")
            try {
                image.close()
            } catch (t: Throwable) {
                /* already closed */
            }
            try {
                file.parentFile?.mkdirs()
            } catch (t: Throwable) {
                /* ignore */
            }
            FileOutputStream(file).use { it.write(bytes) }
            Log.d(TAG_SHUTTER, "原始 JPEG 落盘 ${file.absolutePath}")

            burnAndReplace(file, rotationDegrees)
            Log.d(TAG_SHUTTER, "解码+旋正+烧录+重压缩完成 ${file.absolutePath}")

            val saved = publishPhoto(file)
            Log.d(TAG_SHUTTER, "入库完成 path=${saved.path} uri=${saved.uri}")

            mainHandler.removeCallbacks(captureWatchdog)
            mainHandler.post {
                try {
                    if (saved.needsScan) scanQuiet(saved.path)
                    if (burstMode) {
                        // B5-A 连拍：已存相册，不 finish，快门恢复可继续拍（返回键退出）
                        processing = false
                        toastSaved(saved)
                    } else {
                        finishWithPhoto(saved)
                    }
                } catch (t: Throwable) {
                    processing = false
                    toastRes(R.string.wm_capture_failed)
                }
            }
        } catch (b: BurnException) {
            // B6：烧录失败带阶段名（decode/crop/draw/compress/replace），用户可直接报阶段
            processing = false
            Log.e(TAG_BURN_ERR, "烧录失败(阶段=${b.stage})：${b.message}")
            try {
                image.close()
            } catch (t2: Throwable) {
                /* already closed */
            }
            mainHandler.removeCallbacks(captureWatchdog)
            val title = getString(R.string.wm_burn_failed_stage, b.stage)
            mainHandler.post { showBurnErrorDialog(title, b) }
        } catch (t: Throwable) {
            processing = false
            Log.w(TAG_SHUTTER, "拍照后处理失败：${t.javaClass.name} ${t.message}")
            try {
                image.close()
            } catch (t2: Throwable) {
                /* already closed */
            }
            mainHandler.removeCallbacks(captureWatchdog)
            mainHandler.post { toastRes(R.string.wm_capture_failed) }
        }
    }

    /** 烧录失败：带阶段名 + 可复制全文（用户截图/粘贴即可定位） */
    private class BurnException(val stage: String, val detail: String, cause: Throwable) :
        Exception("$stage: ${cause.javaClass.simpleName}: ${cause.message}", cause)

    /** 裁框结果：bmp=成品画布（保证可变）；drawW/drawH=成品尺寸（水印按它做设计画布映射） */
    private class BurnFrame(val bmp: Bitmap, val drawW: Int, val drawH: Int)

    /**
     * 后台线程共用收尾：解码 + EXIF 旋正 → 烧录当前水印 → 重压缩 q85 覆盖临时文件。
     * B6 加固：分阶段（decode/crop/draw/compress/replace）打日志；任何失败都
     * **删除未加水印的 scratch 文件**（绝不留残片），并抛带阶段名的 BurnException。
     */
    private fun burnAndReplace(file: File, rotationDegrees: Int, oomRetried: Boolean = false) {
        val started = System.currentTimeMillis()
        var stage = "decode"
        var snapshot = ""
        var bitmap: Bitmap? = null
        try {
            stage = "decode"
            var work = decodeAndUpright(file, rotationDegrees, if (oomRetried) 2 else 1)
            bitmap = work
            var imgW = work.width
            var imgH = work.height
            snapshot = ("方向=" + dirName() + " 比例=" + aspectTag + " ratio=" + photoAspectRatio() +
                " rotate=" + rotationDegrees + " img=" + imgW + "x" + imgH +
                " oomRetried=" + oomRetried)
            Log.d(TAG_BURN, "阶段=decode 完成 $snapshot")

            // ---- 裁框：只按所选比例裁图像自身（与屏幕无关），永远不同时裁两边 ----
            stage = "crop"
            var frame: BurnFrame? = null
            try {
                frame = cropToFrame(work)
            } catch (oom: OutOfMemoryError) {
                throw oom // 交给外层 OOM 兜底：放大采样率重试一次
            } catch (t: Throwable) {
                Log.w(TAG_BURN, "裁框异常(${t.javaClass.simpleName}: ${t.message}) → 回退整帧烧录")
                frame = null
            }
            if (frame != null) {
                val old = work
                work = frame.bmp
                bitmap = work
                if (old !== work) old.recycle()
                imgW = work.width
                imgH = work.height
                Log.d(TAG_BURN, "阶段=crop 完成 成品=${imgW}x${imgH}")
            } else {
                Log.d(TAG_BURN, "阶段=crop 跳过（回退整帧等比烧录）")
            }

            stage = "draw"
            // 成片画布 = 裁剪后的照片整幅；水印按「照片宽/高百分比」锚定（scale=imgW/320），
            // 旧的 translate(crop)+scale(1/s) 屏幕矩阵已彻底删除。
            val canvas = Canvas(work) // 位图必须可变：crop 用新建位图，decode 走 inMutable
            canvas.save()
            val drawW = work.width
            val drawH = work.height
            WatermarkRenderer.enterFrameBox()
            try {
                WatermarkRenderer.draw(canvas, drawW, drawH, AppState.currentModel())
            } finally {
                WatermarkRenderer.exitFrameBox()
            }
            canvas.restore()
            Log.d(
                TAG_BURN,
                ("阶段=draw 完成 比例=%s 画布=%dx%d 水印锚点(px) 工程:左=%.1f 底距=%.1f / 经典:底距=%.1f").format(
                    aspectTag, drawW, drawH,
                    drawW * 10f / 320f, drawH * 70f / 480f, drawH * 57f / 480f
                )
            )

            stage = "compress"
            // 用户要求：公共相册 Pictures/WatermarkCamera 保留全尺寸（不降分辨率）；
            // 质量统一 JPEG_QUALITY=q85（用户 2026-12-03 拍板：不需要 q92 那么高）。
            val tmp = File(file.parentFile, file.name + ".tmp")
            val ok = try {
                FileOutputStream(tmp).use { fos -> work.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos) }
            } catch (t: Throwable) {
                try {
                    tmp.delete()
                } catch (t2: Throwable) {
                    /* ignore */
                }
                throw t
            }
            if (!ok) {
                try {
                    tmp.delete()
                } catch (t2: Throwable) {
                    /* ignore */
                }
                error("Bitmap.compress 返回 false")
            }
            work.recycle()
            bitmap = null
            Log.d(TAG_BURN, "阶段=compress 完成 size=${tmp.length()}")

            stage = "replace"
            if (!file.delete()) error("删除原始临时文件失败")
            if (!tmp.renameTo(file)) error("重命名失败")
            Log.d(
                TAG_BURN,
                "烧录成功 ${file.name} size=${file.length()} 用时=${System.currentTimeMillis() - started}ms $snapshot"
            )
        } catch (t: Throwable) {
            try {
                bitmap?.recycle()
            } catch (t2: Throwable) {
                /* ignore */
            }
            if (t is OutOfMemoryError && !oomRetried) {
                Log.w(TAG_BURN, "烧录 OOM(阶段=$stage) → 放大采样率整帧重试一次")
                burnAndReplace(file, rotationDegrees, true)
                return
            }
            // 绝不留未加水印的残片
            try {
                if (file.exists() && !file.delete()) Log.w(TAG_BURN, "删除残片失败 ${file.absolutePath}")
            } catch (t2: Throwable) {
                /* ignore */
            }
            val detail = recordBurnError(stage, t, snapshot, file)
            throw BurnException(stage, detail, t)
        }
    }

    /**
     * 按取景画框裁出成片矩形（B6 加固）。
     * 预览 FILL_CENTER ⇒ s = max(viewW/imgW, viewH/imgH)，cropX/Y = (img*s - view)/2，u = (v+crop)/s；
     * 所有矩形参数 int clamp 到 [0,img-1]，宽高至少 1，任何越界都返回 null（调用方回退整帧）。
     * 关键：不用 Bitmap.createBitmap(src,x,y,w,h) —— 它在部分 ROM/API 上返回**不可变**位图，
     * 随后 Canvas(bmp) 抛 IllegalStateException: Immutable bitmap passed to Canvas constructor
     * （B6 真机"拍照失败"的根因）。这里改成「新建可变位图 + drawBitmap(区域)」。
     */
    /**
     * B6 定案：成片只按「所选比例」裁图像自身（与屏幕几何无关），**永远不同时裁两边**：
     * 4:3 → 全幅不裁；16:9 → 只裁宽（高×0.5625，水平居中）。
     * 关键：不用 Bitmap.createBitmap(src,x,y,w,h) —— 它在部分 ROM/API 上返回**不可变**位图，
     * 随后 Canvas(bmp) 抛 IllegalStateException（B6 真机"拍照失败"的根因），改用新建可变位图 + drawBitmap。
     */
    private fun cropToFrame(src: Bitmap): BurnFrame? {
        val imgW = src.width
        val imgH = src.height
        if (imgW <= 0 || imgH <= 0) return null
        val r = photoAspectRatio() // 竖持=3/4 或 9/16；横持=4/3 或 16/9（成片是横的）
        val imgAspect = imgW.toFloat() / imgH
        var w = imgW
        var h = imgH
        if (r < imgAspect - 0.0001f) { // 更窄（16:9）：只裁宽，保持全高
            w = (imgH * r + 0.5f).toInt()
        } else if (r > imgAspect + 0.0001f) { // 图像本身比所选比例更宽（少见）：只裁高，保持全宽
            h = (imgW / r + 0.5f).toInt()
        }
        w = w.coerceIn(1, imgW)
        h = h.coerceIn(1, imgH)
        if (w == imgW && h == imgH) {
            Log.d(
                TAG_BURN,
                "裁框 方向=${dirName()} 比例=$aspectTag ratio=${photoAspectRatio()} img=${imgW}x${imgH} cropRect=(0,0,$imgW,$imgH) " +
                    "成品=${imgW}x${imgH}（全幅不裁）"
            )
            return BurnFrame(src, imgW, imgH)
        }
        val x0 = ((imgW - w) / 2f + 0.5f).toInt().coerceIn(0, imgW - 1)
        val y0 = ((imgH - h) / 2f + 0.5f).toInt().coerceIn(0, imgH - 1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) // 新位图必为可变
        try {
            Canvas(out).drawBitmap(
                src,
                android.graphics.Rect(x0, y0, x0 + w, y0 + h),
                android.graphics.Rect(0, 0, w, h),
                android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            )
        } catch (t: Throwable) {
            try {
                out.recycle()
            } catch (t2: Throwable) {
                /* ignore */
            }
            throw t
        }
        Log.d(
            TAG_BURN,
            ("裁框 方向=" + dirName() + " 比例=" + aspectTag + " ratio=" + photoAspectRatio() + " img=%dx%d cropRect=(%d,%d,%d,%d)" +
                " 成品=%dx%d 成品比例=%.4f").format(
                imgW, imgH, x0, y0, w, h, w, h, w.toFloat() / h
            )
        )
        return BurnFrame(out, w, h)
    }

    /** 覆盖写 burn_error.txt（最新一次失败）：阶段 + 异常类 + message + 完整堆栈 + 当时参数 */
    private fun recordBurnError(stage: String, t: Throwable, snapshot: String, file: File): String {
        val text = buildString {
            append("时间=")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA).format(Date()))
            append('\n')
            append("阶段=").append(stage).append('\n')
            append("异常=").append(t.javaClass.name).append(": ").append(t.message).append('\n')
            append("参数=").append(snapshot).append('\n')
            append("临时文件=").append(file.absolutePath).append('\n')
            append("堆栈=\n")
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            append(sw.toString())
        }
        val f = File(getExternalFilesDir(null) ?: filesDir, "burn_error.txt")
        try {
            FileOutputStream(f).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (t2: Throwable) {
            Log.e(TAG_BURN_ERR, "burn_error.txt 写入失败(${t2.javaClass.simpleName})")
        }
        Log.e(TAG_BURN_ERR, "烧录失败(阶段=$stage) 日志=${f.absolutePath}\n$text")
        return text
    }

    /** 烧录失败：toast 带阶段名 + 可复制全文的对话框（用户直接粘贴回传） */
    private fun showBurnErrorDialog(title: String, b: BurnException) {
        val detail = buildString {
            append(title).append('\n')
            append(getString(R.string.wm_burn_error_note)).append('\n')
            append("日志：").append(File(getExternalFilesDir(null) ?: filesDir, "burn_error.txt").absolutePath)
            append("\n\n")
            append(b.detail)
        }
        try {
            Toast.makeText(this, title, Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            /* ignore */
        }
        try {
            AlertDialog.Builder(this)
                .setTitle(R.string.wm_burn_error_title)
                .setMessage(detail)
                .setCancelable(true)
                .setPositiveButton(R.string.wm_copy) { d, _ ->
                    copyText(detail)
                    d.dismiss()
                }
                .setNegativeButton(R.string.wm_cancel) { d, _ -> d.dismiss() }
                .show()
        } catch (t: Throwable) {
            /* 弹窗失败：日志已落盘 */
        }
    }

    private fun copyText(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("burn_error", text))
            toast(getString(R.string.wm_copy) + " OK")
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun jpegBytes(image: ImageProxy): ByteArray {
        val planes = image.planes
        if (planes.isEmpty()) return ByteArray(0)
        val buffer = planes[0].buffer.duplicate()
        buffer.clear()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    /** 流水线临时文件：解码/烧录都在它上面做，成品再由 publishPhoto 放进相册目录 */
    private fun buildOutputFile(): File = File(defaultScratchDir(), "IMG_" + stampName() + ".jpg")

    private fun defaultOutputDir(): File = defaultScratchDir()

    private fun defaultScratchDir(): File =
        File(getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir, SUB_DIR)

    /** 公共相册目录（API<=28 直接写这里，权限首屏已申请） */
    private fun publicPicturesDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), SUB_DIR)

    /** 毫秒级时间戳：连拍模式连续按也不会互相覆盖文件名 */
    private fun stampName(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.CHINA).format(Date())

    /** 成品位置：path=文件绝对路径（MediaStore 分支 DATA 列为 null 时给 uri 字符串） */
    private class Saved(val path: String, val uri: android.net.Uri?, val needsScan: Boolean)

    /**
     * 入库（在后台线程跑）：
     * API29+ → MediaStore.Images 插入（RELATIVE_PATH=Pictures/WatermarkCamera），OutputStream 写烧录结果，
     * 回传 MediaStore uri；API<=28 → 直接写公共 Pictures/WatermarkCamera，
     * 任何一步失败都回落到应用外部目录（B2 原路径），产物绝不丢。
     */
    private fun publishPhoto(scratch: File): Saved {
        val name = scratch.name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val viaStore = publishToMediaStore(scratch, name)
            if (viaStore != null) {
                try {
                    scratch.delete()
                } catch (t: Throwable) {
                    /* ignore */
                }
                return viaStore
            }
            Log.w(TAG_SHUTTER, "MediaStore 入库失败 → 回退文件路径 ${scratch.absolutePath}")
            return savedAsFile(scratch)
        }
        val public = File(publicPicturesDir(), name)
        return try {
            public.parentFile?.mkdirs()
            scratch.inputStream().use { src ->
                FileOutputStream(public).use { dst -> src.copyTo(dst, 8192) }
            }
            try {
                scratch.delete()
            } catch (t: Throwable) {
                /* ignore */
            }
            Log.d(TAG_SHUTTER, "写入公共相册 ${public.absolutePath} size=${public.length()}")
            savedAsFile(public)
        } catch (t: Throwable) {
            Log.w(
                TAG_SHUTTER,
                "公共 Pictures 写入失败(${t.javaClass.simpleName}: ${t.message}) → 回落 ${scratch.absolutePath}"
            )
            savedAsFile(scratch)
        }
    }

    private fun savedAsFile(file: File): Saved {
        val uri = try {
            FileProvider.getUriForFile(this, packageName + WatermarkCamera.FILEPROVIDER_SUFFIX, file)
        } catch (t: Throwable) {
            null
        }
        return Saved(file.absolutePath, uri, true)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun publishToMediaStore(scratch: File, name: String): Saved? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + SUB_DIR)
                put(MediaStore.Images.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                Log.w(TAG_SHUTTER, "MediaStore insert 返回 null")
                return null
            }
            try {
                val stream = resolver.openOutputStream(uri)
                if (stream == null) {
                    resolver.delete(uri, null, null)
                    return null
                }
                stream.use { out -> scratch.inputStream().use { src -> src.copyTo(out, 8192) } }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                Log.w(TAG_SHUTTER, "MediaStore 写流失败(${t.javaClass.simpleName}: ${t.message})")
                try {
                    resolver.delete(uri, null, null)
                } catch (t2: Throwable) {
                    /* ignore */
                }
                return null
            }
            Log.d(TAG_SHUTTER, "MediaStore 入库 $uri")
            Saved(queryDataPath(uri) ?: uri.toString(), uri, false)
        } catch (t: Throwable) {
            Log.w(TAG_SHUTTER, "MediaStore 入库异常(${t.javaClass.simpleName}: ${t.message})")
            null
        }
    }

    private fun queryDataPath(uri: android.net.Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DATA), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(MediaStore.Images.Media.DATA)
                if (idx < 0 || !c.moveToFirst()) null else c.getString(idx)
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun scanQuiet(path: String) {
        try {
            MediaScannerConnection.scanFile(this, arrayOf(path), arrayOf("image/jpeg"), null)
            Log.d(TAG_SHUTTER, "MediaScanner 曝光 $path")
        } catch (t: Throwable) {
            /* 曝光失败不影响产物 */
        }
    }

    /** 连拍模式：Toast 回显文件名，快门恢复可继续拍 */
    private fun toastSaved(saved: Saved) {
        val name = try {
            java.io.File(saved.path).name
        } catch (t: Throwable) {
            saved.path
        }
        try {
            Toast.makeText(this, getString(R.string.wm_saved, name), Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun decodeAndUpright(file: File, rotationDegrees: Int, extraSample: Int = 1): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeFile(file.absolutePath, bounds)
        } catch (t: Throwable) {
            /* 拿不到尺寸：按 sampleSize=1 直接解 */
        }

        val baseSample = sampleSizeFor(bounds.outWidth, bounds.outHeight) *
            (if (extraSample > 1) extraSample else 1)
        var bitmap = decodeMutableWithRetry(file, baseSample)

        var degrees = 0
        var flipH = false
        var flipV = false
        var orientation = ExifInterface.ORIENTATION_NORMAL
        try {
            orientation = ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (t: Throwable) {
            /* 无 EXIF：用 imageInfo.rotationDegrees */
        }
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> degrees = 90
            ExifInterface.ORIENTATION_ROTATE_180 -> degrees = 180
            ExifInterface.ORIENTATION_ROTATE_270 -> degrees = 270
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> flipH = true
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> flipV = true
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                degrees = 90
                flipH = true
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                degrees = 270
                flipH = true
            }
            else -> degrees = 0
        }
        if ((orientation == ExifInterface.ORIENTATION_NORMAL ||
                orientation == ExifInterface.ORIENTATION_UNDEFINED) && rotationDegrees != 0
        ) {
            degrees = ((rotationDegrees % 360) + 360) % 360
        }

        if (degrees != 0 || flipH || flipV) {
            try {
                val matrix = Matrix()
                if (degrees != 0) matrix.postRotate(degrees.toFloat())
                if (flipH || flipV) {
                    matrix.postScale(if (flipH) -1f else 1f, if (flipV) -1f else 1f)
                }
                // B6：用「新建可变位图 + drawBitmap(matrix)」而不是 createBitmap(src,...,matrix,true)——
                // 后者在部分 ROM/API 上返回不可变位图，烧录阶段 Canvas(bmp) 会直接抛异常。
                val rect = android.graphics.RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
                matrix.mapRect(rect)
                val nw = abs(rect.width().toInt()).coerceAtLeast(1)
                val nh = abs(rect.height().toInt()).coerceAtLeast(1)
                val dst = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
                val c = Canvas(dst)
                c.translate(-rect.left, -rect.top)
                c.drawBitmap(bitmap, matrix, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                bitmap.recycle()
                bitmap = dst
            } catch (oom: OutOfMemoryError) {
                // 老机小堆：旋正副本放不下就不再旋转（照片可能侧向，但不闪退）
            }
        }
        // 兜底：烧录要在这张图上直接 Canvas 绘制，不可变位图必须先转可变
        if (!bitmap.isMutable) {
            try {
                val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                if (copy != null && copy !== bitmap) {
                    bitmap.recycle()
                    bitmap = copy
                }
            } catch (t: Throwable) {
                /* ignore */
            }
        }
        return bitmap
    }

    /** 老机小堆友好：解码 OOM 时把 inSampleSize 翻倍再试，直到 8 */
    private fun decodeMutableWithRetry(file: File, baseSampleSize: Int): Bitmap {
        var sample = if (baseSampleSize < 1) 1 else baseSampleSize
        while (true) {
            val opts = BitmapFactory.Options()
            opts.inJustDecodeBounds = false
            opts.inMutable = true
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            opts.inSampleSize = sample
            val decoded = try {
                BitmapFactory.decodeFile(file.absolutePath, opts)
            } catch (oom: OutOfMemoryError) {
                null
            }
            if (decoded != null) return decoded
            if (sample >= 8) break
            sample *= 2
        }
        error("解码失败")
    }

    private fun sampleSizeFor(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var size = 1
        val longSide = maxOf(width, height)
        while (longSide / size > MAX_DIM) size *= 2
        return size.coerceAtLeast(1)
    }

    // ---------------------------------------------------------------- 模板抽屉 / 编辑 / 点按对焦

    /** 底栏"水印"= 模板选择抽屉（DESIGN 4.2） */
    private fun openTemplateDrawer() {
        TemplateDrawerSheet(
            this, AppState.model.templateId, AppState.lastTemplate(this)
        ) { id ->
            AppState.setTemplate(this, id)
            binding.overlay.refreshAndInvalidate()
        }.show()
    }

    /** 编辑入口（overlay 面板热区单击 / 底栏"水印"长按）；editable=false 时提示参数被锁定 */
    private fun openEditDialogOrToast() {
        if (!AppState.isEditable()) {
            toastRes(R.string.wm_locked_by_caller)
            return
        }
        // B8b：整页水印编辑（替代旧弹窗）；保存后本页 onResume 会 refreshAndInvalidate
        startActivity(Intent(this, WatermarkEditActivity::class.java))
    }

    /** 点按对焦（无任何可见取景框）；双击 = 变焦复位 1x */
    private fun onPreviewTap(x: Float, y: Float, double: Boolean, hotEdit: Boolean) {
        if (hotEdit) {
            openEditDialogOrToast()
            return
        }
        if (double) resetZoom() else focusAt(x, y)
    }

    /** 单击对焦：CameraX startFocusAndMetering，4s 自动 cancel；失败静默不影响取景 */
    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        if (!cameraReady) return
        try {
            val vw = binding.overlay.width
            val vh = binding.overlay.height
            if (vw <= 0 || vh <= 0) return
            // 归一化坐标（相对整块取景 View）；camera-core 1.2.3 的 PreviewViewMeteringPointFactory
            // 是 package-private，只能自带简易 factory（FILL_CENTER 全幅裁切，映射比 FIT_CENTER 更贴近）
            val point = NormalizedMeteringFactory()
                .createPoint((x / vw).coerceIn(0f, 1f), (y / vh).coerceIn(0f, 1f))
            val action = FocusMeteringAction.Builder(
                point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).setAutoCancelDuration(4, TimeUnit.SECONDS).build()
            cam.cameraControl.startFocusAndMetering(action)
        } catch (t: Throwable) {
            /* 设备不支持点测光 */
        }
    }

    /** 双击 = 变焦复位 1x */
    private fun resetZoom() {
        val cam = camera ?: return
        pendingRatioAfterRebind = null
        for (i in zoomSteps.indices) {
            if (zoomSteps[i] >= 1f) {
                zoomStepIndex = i
                break
            }
        }
        setRatio(1f)
    }

    // ---------------------------------------------------------------- 出参

    /** 回主线程：曝光到相册 + 按契约回传 */
    /** 单张模式（被契约调起）出参：uri/path 都指向相册里的成品 */
    private fun finishWithPhoto(saved: Saved) {
        Log.d(TAG_SHUTTER, "单张回传 path=${saved.path} uri=${saved.uri}")
        if (saved.needsScan) scanQuiet(saved.path)

        val model = AppState.currentModel()
        val data = Intent()
            .putExtra(WatermarkCamera.RESULT_PHOTO_PATH, saved.path)
            .putExtra(WatermarkCamera.RESULT_WORK_AREA, model.workArea)
            .putExtra(WatermarkCamera.RESULT_WORK_CONTENT, model.workContent)
            .putExtra(WatermarkCamera.RESULT_ITEM_NAME, model.itemName)
            .putExtra(WatermarkCamera.RESULT_PERSON, AppState.person())
            .putExtra(WatermarkCamera.RESULT_LOCATION, model.location)
            .putExtra(WatermarkCamera.RESULT_REMARK, model.remark)
            .putExtra(WatermarkCamera.RESULT_TEMPLATE, model.templateId)
            .putExtra(
                WatermarkCamera.RESULT_TIME,
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(model.captureTime))
            )
        // B14：把调用方的 request_tag 原样回传，多行表单据此对号入座
        requestTag?.let { data.putExtra(WatermarkCamera.RESULT_REQUEST_TAG, it) }
        val uri = saved.uri
        if (uri != null) {
            data.putExtra(WatermarkCamera.RESULT_PHOTO_URI, uri)
            data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            setResult(RESULT_OK, data)
        } catch (t: Throwable) {
            /* ignore */
        }
        finish()
    }

    // ---------------------------------------------------------------- 生命周期

    /** 后台取定位 → 主线程写 AppState + overlay 刷新（不阻塞取景，DESIGN 5.2 第 2 条） */
    private fun refreshLocation() {
        try {
            LocationProvider.request(this) { text ->
                try {
                    AppState.updateLocation(text)
                    binding.overlay.refreshAndInvalidate()
                } catch (t: Throwable) {
                    /* ignore */
                }
            }
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    /** B9：最近地点名称请求是否在飞（onCreate 与 onResume 会连续触发，去重防叠跑） */
    private var nearestInFlight = false

    /**
     * B9 自动地点刷新（每次进取景页都跑）：地点未被用户手选/自定义锁定（lockedLocation==null）时，
     * 异步定位 + 取「离当前坐标最近的地点名称」（featureName → premises → 街道 → addressLine(0)，
     * 跳过区/市等行政区同名候选）覆盖水印地点，回来刷新 overlay。
     * 名称取不到时静默保留现有文本；只有当前还是占位"我在这里"才回落到 B4b 的完整地址合成。
     */
    private fun refreshLocationAuto() {
        if (AppState.isLocationLocked()) return
        if (nearestInFlight) return
        nearestInFlight = true
        try {
            LocationProvider.requestNearestName(this) { name ->
                nearestInFlight = false
                try {
                    if (!name.isNullOrEmpty() && AppState.applyNearestLocation(this, name)) {
                        binding.overlay.refreshAndInvalidate()
                    } else {
                        val cur = AppState.model.location
                        if (cur.isEmpty() || cur == WatermarkCamera.PLACEHOLDER_LOCATION) {
                            refreshLocation() // 名称取不到且仍无地点：回落完整地址合成，保证不空
                        }
                    }
                } catch (t: Throwable) {
                    /* ignore */
                }
            }
        } catch (t: Throwable) {
            nearestInFlight = false
        }
    }

    /**
     * B13：设备方向监听（页面锁定竖屏，故不走 onConfigurationChanged）。
     * 只影响两件事：成片 targetRotation → 输出横图；水印叠加层旋转 → 屏幕上水印换方向。
     */
    override fun onResume() {
        super.onResume()
        try {
            orientationListener.enable()
        } catch (t: Throwable) {
            /* ignore：部分机型无方向传感器，退化为竖屏（deviceRotation 恒 0） */
        }
        // DESIGN 5.2 第 2 条：不重建模型、不重解析；从设置页回来只同步"设置页专属"开关（内存读 prefs）
        AppState.reloadPrefs(this)
        // 设置页可能改过照片比例：回来同步胶囊标签并重量画框（画框是烧录与预览的唯一基准）
        val aspectFromPrefs = WatermarkCamera.sanitizeAspect(
            try {
                getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(WatermarkCamera.PREF_ASPECT, WatermarkCamera.ASPECT_4_3)
            } catch (t: Throwable) {
                null
            }
        )
        if (aspectFromPrefs != aspectTag) {
            aspectTag = aspectFromPrefs
            persistAspect()
            applyPreviewBox()
        }
        binding.overlay.refreshAndInvalidate()
        if (cameraPermission && camera == null && !cameraStartRequested) startCamera()
        if (AppState.requireLocation && LocationProvider.hasPermission(this)) refreshLocationAuto()
    }

    override fun onPause() {
        super.onPause()
        cancelCountdown()
        try {
            orientationListener.disable()
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        cancelCountdown()
        try {
            cameraProvider?.unbindAll()
        } catch (t: Throwable) {
            /* ignore */
        }
        ioThread.shutdown()
        try {
            shutterSound?.release()
        } catch (t: Throwable) {
            /* ignore */
        }
        shutterSound = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 小工具

    private fun locationText(): String =
        AppState.locationText.ifEmpty { WatermarkCamera.PLACEHOLDER_LOCATION }

    private fun toastRes(resId: Int) = toast(getString(resId))

    private fun toast(text: String) {
        try {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    companion object {
        private const val SUB_DIR = "WatermarkCamera"
        // 12MP 原图 3000x4000 不降采样（旧值 2560 会把长边砍到 2000 → 成片 1500x2000、水印巨大）。
        // OOM 兜底：decodeMutableWithRetry() 遇 OutOfMemoryError 逐级翻倍 inSampleSize 重试。
        private const val MAX_DIM = 4096
        // 出片 JPEG 质量（用户 2026-12-03 定：全分辨率存"原图"，质量 q85 够用，不用 q92）
        private const val JPEG_QUALITY = 85
        private const val REQ_PERMISSIONS = 100
        private const val CAPTURE_WATCHDOG_MS = 8000L
        private const val TAG_BURN = "WmWysiwyg" // 烧录映射参数核对用（adb logcat -s WmWysiwyg）
        private const val TAG_BURN_ERR = "WmBurn" // 烧录失败/裁框几何（adb logcat -s WmBurn）

        private const val FLASH_OFF = 0
        private const val FLASH_ON = 1
        private const val FLASH_TORCH = 2
    }

    /** 首次拍照失败后改用另一种 capture mode 重试（API<=28 机型兼容兜底） */
    private var fallbackCaptureMode = false
}

/** 归一化坐标(0..1) → MeteringPoint 的简易工厂（camera-core 公开 API 只留这一个抽象钩子） */
private class NormalizedMeteringFactory : MeteringPointFactory() {
    override fun convertPoint(x: Float, y: Float): PointF = PointF(x, y)
}
