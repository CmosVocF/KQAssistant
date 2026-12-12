package com.kqassistant.watermark

import android.content.Context
import android.content.Intent

/**
 * 对外调起契约（DESIGN.md 第 3 节）。
 * 入参缺省值优先级：Intent extras > SharedPreferences("wm_prefs") 默认值 > 内置兜底。
 */
object WatermarkCamera {

    /** 调起 Action（CaptureActivity exported intent-filter 已声明） */
    const val ACTION_TAKE_WATERMARK_PHOTO = "com.kqassistant.watermark.action.TAKE_WATERMARK_PHOTO"

    /**
     * 本模块的宿主包名。跨 App 调起时**必须**用它来寻址（`setPackage`），
     * 不能传调用方自己的包名（B14 修的 bug：旧版 buildIntent 用 context.packageName 寻址，
     * 在 KQAssistant 里调用会指向自己，抛 ActivityNotFoundException）。
     * 若把本模块以源码/AAR 内嵌进宿主，则包名变成宿主包名 —— 此时用 [buildIntentFor] 传宿主包名。
     */
    const val TARGET_PACKAGE = "com.kqassistant"

    /** FileProvider authority 后缀（完整 authority = packageName + FILEPROVIDER_SUFFIX） */
    const val FILEPROVIDER_SUFFIX = ".fileprovider"

    // ---- 模板 id（与 WatermarkTemplates 常量取值一致） ----
    const val TEMPLATE_CLASSIC_TIME_LOCATION = "classic_time_location"
    const val TEMPLATE_ENGINEERING_RECORD = "engineering_record"
    const val TEMPLATE_NONE = "none" // 禁选：取景与烧录都不画水印

    // ---- 入参 extras ----
    const val EXTRA_TEMPLATE = "template"                 // String，缺省用设置页记住的模板
    const val EXTRA_WORK_AREA = "work_area"               // 工程记录：施工区域
    const val EXTRA_WORK_CONTENT = "work_content"         // 工程记录：作业内容（原"施工内容"，如"起重机月检"）
    /** 工程记录：作业项目（B16 新增，紧跟"作业内容"下面一行，如"钢丝绳"） */
    const val EXTRA_ITEM_NAME = "item_name"
    const val EXTRA_PERSON = "person"                     // 工程记录：作业人（原"施工负责人"，B14 新增）
    const val EXTRA_LOCATION = "location"                 // 工程记录：地点（非空则锁死，不被实时定位覆盖）
    const val EXTRA_REMARK = "remark"                     // 工程记录：备注
    const val EXTRA_DEVICE_NO = "device_no"               // 工程记录：设备编号（宿主 app 传入，新增）
    const val EXTRA_TITLE = "title"                       // 水印标题，默认"工程记录"
    const val EXTRA_EDITABLE = "editable"                 // Boolean，默认 true
    const val EXTRA_REQUIRE_LOCATION = "require_location" // Boolean，默认 true
    /** 调用方自定义标识（如表单行 id）：原样回传，用于多行拍照时对号入座（B14 新增） */
    const val EXTRA_REQUEST_TAG = "request_tag"

    // ---- 出参 extras（RESULT_OK 时回传） ----
    const val RESULT_PHOTO_PATH = "photo_path" // 绝对路径
    const val RESULT_PHOTO_URI = "photo_uri"   // content://，FileProvider 授 GRANT_READ
    const val RESULT_WORK_AREA = "work_area"
    const val RESULT_WORK_CONTENT = "work_content"
    /** 作业项目（B16 新增，原样回传调起方传入的 item_name） */
    const val RESULT_ITEM_NAME = "item_name"
    const val RESULT_PERSON = "person"         // 作业人（B14 新增）
    const val RESULT_LOCATION = "location"
    const val RESULT_REMARK = "remark"
    const val RESULT_TEMPLATE = "template"
    const val RESULT_TIME = "time"             // yyyy-MM-dd HH:mm:ss（本地时间，烧录进水印的时刻）
    const val RESULT_REQUEST_TAG = "request_tag" // 原样回传入参 request_tag（B14 新增）

    // ---- SharedPreferences（设置页默认值，B3/B4 写入；本阶段只读取） ----
    const val PREFS_NAME = "wm_prefs"
    const val PREF_TEMPLATE = "template"
    const val PREF_WORK_AREA = "work_area"
    const val PREF_WORK_CONTENT = "work_content"
    const val PREF_LOCATION = "location"
    const val PREF_REMARK = "remark"
    const val PREF_PERSON = "person"               // 工程记录：作业人（B8a 动态行）
    const val PREF_ITEM_NAME = "item_name"         // 工程记录：作业项目（B16 新增，记住上一次）
    const val PREF_DEVICE_NO = "device_no"         // 工程记录：设备编号（新增，记住上一次）
    const val PREF_TITLE = "title"
    const val PREF_EDITABLE = "editable"
    const val PREF_REQUIRE_LOCATION = "require_location"
    const val PREF_SHOW_WEEK = "show_week"
    const val PREF_COUNTDOWN = "countdown"        // 0/3/5/10
    const val PREF_TIME_FORMAT_24H = "time_24h"
    const val PREF_LOCATION_ENABLED = "location_enabled"
    const val PREF_LAST_TEMPLATE = "last_template" // 抽屉"最近"tab 置顶（B3）
    const val PREF_LOC_LEVEL = "wm_loc_level"      // 地址显示级别 0省/1市(默认)/2区/3镇街道（B4b）
    const val PREF_ASPECT = "wm_aspect"            // 照片比例 "4:3"(默认) | "16:9"（B5-C/B6）
    // B8a 字段启用状态（按模板各存一份，值形如 "time=1;workArea=1;..."，重启保留）
    const val PREF_FIELDS_PROJECT = "wm_fields_project"
    const val PREF_FIELDS_CLASSIC = "wm_fields_classic"

    // B9 自定义标签（按模板各存一份 org.json：{"workArea":"施工区域",...}；值可能含中文/空格，不用裸分隔符拼串）
    const val PREF_LABELS_PROJECT = "wm_labels_project"
    const val PREF_LABELS_CLASSIC = "wm_labels_classic"

    // B10 自定义行（按模板各存一份 org.json 数组：[{label,value,enabled},...]；新增/删除行后重启保留）
    const val PREF_CUSTOM_PROJECT = "wm_custom_project"
    const val PREF_CUSTOM_CLASSIC = "wm_custom_classic"

    // B11b 删除的默认行（按模板各存一份 org.json 字符串数组：["workArea","remark"]；被删行不渲染）
    const val PREF_DELETED_PROJECT = "wm_deleted_project"
    const val PREF_DELETED_CLASSIC = "wm_deleted_classic"

    // B11b 图标 emoji（空串 = 默认菱形贴图；非空 = 自定义 emoji 字符）
    const val PREF_ICON_PROJECT = "wm_icon_project"

    // B12 行顺序（按模板各存一份 org.json 字符串数组：["title","icon","time","custom_c0"]；
    // 默认行用字段 key，自定义行用 custom_<id>。缺省 = 退回字段表原顺序，零迁移成本）
    const val PREF_ORDER_PROJECT = "wm_order_project"
    const val PREF_ORDER_CLASSIC = "wm_order_classic"

    // B8b 首启：一次性初始化标志 + 最近地点名称缓存（Geocoder 失败时的回落值，不锁定定位）
    const val PREF_FIRST_LAUNCH_DONE = "wm_first_launch_done"
    const val PREF_NEAREST_NAME = "wm_nearest_name"

    // ---- 照片比例（B6 定案：只有 4:3 与 16:9，不做 1:1） ----
    const val ASPECT_4_3 = "4:3"
    const val ASPECT_16_9 = "16:9"

    /**
     * 比例标签 → 宽高比（**竖屏取景口径：宽/高，竖图 < 1**）；未知标签（含历史遗留 "1:1"）一律回落 4:3。
     * 竖屏 4:3 成片是 3000x4000 → 3/4 = 0.75；竖屏 16:9 是 2250x4000 → 9/16 = 0.5625。
     * 唯一消费者是 CaptureActivity.cropToFrame() 与取景画框 applyPreviewBox()，两处都用同一口径。
     */
    fun aspectRatioOf(tag: String?): Float = aspectRatioFor(tag, true)

    /**
     * B11a 方向感知的宽高比（**宽/高**，唯一真源）：取景画框、成片裁剪、旋转重算都走这里。
     * 竖屏：4:3 → 0.75、16:9 → 0.5625；横屏（左/右转 90°）：4:3 → 4/3、16:9 → 16/9。
     * portrait 传 `resources.configuration.orientation == ORIENTATION_PORTRAIT`。
     */
    fun aspectRatioFor(tag: String?, portrait: Boolean): Float {
        val is169 = sanitizeAspect(tag) == ASPECT_16_9
        return if (portrait) {
            if (is169) 9f / 16f else 3f / 4f
        } else {
            if (is169) 16f / 9f else 4f / 3f
        }
    }

    /** 比例标签收敛：只认 16:9，其余（含旧版存下的 "1:1" 脏值）回落 4:3 */
    fun sanitizeAspect(tag: String?): String = if (tag == ASPECT_16_9) ASPECT_16_9 else ASPECT_4_3

    // ---- 兜底默认值 ----
    const val DEFAULT_TITLE = "工程记录"
    const val PLACEHOLDER_LOCATION = "我在这里"

    /**
     * 嵌入方（KQAssistant）直接调用：配合 registerForActivityResult 使用。
     * 传 null 的字段表示"不指定"，由取景页按 prefs / 兜底解析。
     * 默认寻址到独立安装的本模块 [TARGET_PACKAGE]；若以源码/AAR 内嵌进宿主，
     * 请改用 [buildIntentFor] 并把宿主包名传进来。
     */
    fun buildIntent(
        context: Context,
        template: String? = null,
        workArea: String? = null,
        workContent: String? = null,
        person: String? = null,
        location: String? = null,
        remark: String? = null,
        title: String? = null,
        editable: Boolean? = null,
        requireLocation: Boolean? = null,
        requestTag: String? = null,
        /** B16：「作业项目」（如"钢丝绳"）。放参数表末尾，老调用方位置参数不受影响。 */
        itemName: String? = null,
        /** 新增：「设备编号」。放参数表末尾，老调用方位置参数不受影响。 */
        deviceNo: String? = null
    ): Intent = buildIntentFor(
        context, TARGET_PACKAGE, template, workArea, workContent, person, location, remark, title,
        editable, requireLocation, requestTag, itemName, deviceNo
    )

    /**
     * 尝试把 Intent 显式指向本模块的 [CaptureActivity]（类在本进程 classpath 上即生效）。
     * 返回 false 表示类不可达（例如真正的跨 App 调起场景），调用方回退 setPackage 寻址。
     */
    private fun setClassNameQuietly(intent: Intent, context: Context): Boolean = try {
        intent.setClassName(context, CaptureActivity::class.java.name)
        true
    } catch (_: Throwable) {
        false
    }

    /** 同 [buildIntent]，但显式指定目标包名（内嵌宿主时传宿主自己的包名） */
    fun buildIntentFor(
        context: Context,
        targetPackage: String,
        template: String? = null,
        workArea: String? = null,
        workContent: String? = null,
        person: String? = null,
        location: String? = null,
        remark: String? = null,
        title: String? = null,
        editable: Boolean? = null,
        requireLocation: Boolean? = null,
        requestTag: String? = null,
        /** B16：「作业项目」（如"钢丝绳"）→ extras "item_name" */
        itemName: String? = null,
        /** 新增：「设备编号」→ extras "device_no" */
        deviceNo: String? = null
    ): Intent = Intent(ACTION_TAKE_WATERMARK_PHOTO)
        // 内嵌场景（本工程 :watermark 模块编进宿主 APK）：显式指向本模块自己的
        // CaptureActivity，不依赖包名解析——卸载任何外部独立"水印相机"App 也能拍照。
        // setClassName(context, ...) 用调用方所在进程的类加载器解析类，
        // 类存在即生效；targetPackage 仅作为兜底 component 的包名保留。
        .apply {
            if (!setClassNameQuietly(this, context)) {
                setPackage(targetPackage)
            }
        }
        .apply {
            template?.let { putExtra(EXTRA_TEMPLATE, it) }
            workArea?.let { putExtra(EXTRA_WORK_AREA, it) }
            workContent?.let { putExtra(EXTRA_WORK_CONTENT, it) }
            itemName?.let { putExtra(EXTRA_ITEM_NAME, it) }
            deviceNo?.let { putExtra(EXTRA_DEVICE_NO, it) }
            person?.let { putExtra(EXTRA_PERSON, it) }
            location?.let { putExtra(EXTRA_LOCATION, it) }
            remark?.let { putExtra(EXTRA_REMARK, it) }
            title?.let { putExtra(EXTRA_TITLE, it) }
            editable?.let { putExtra(EXTRA_EDITABLE, it) }
            requireLocation?.let { putExtra(EXTRA_REQUIRE_LOCATION, it) }
            requestTag?.let { putExtra(EXTRA_REQUEST_TAG, it) }
        }
}
