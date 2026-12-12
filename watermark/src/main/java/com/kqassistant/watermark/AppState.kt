package com.kqassistant.watermark

import android.content.Context
import android.content.Intent
import android.icu.text.BreakIterator
import com.kqassistant.watermark.render.WatermarkField
import com.kqassistant.watermark.render.WatermarkFieldKeys
import com.kqassistant.watermark.render.WatermarkModel
import com.kqassistant.watermark.render.WatermarkTemplates
import com.kqassistant.watermark.ui.LocationProvider
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 常驻内存的水印状态源（DESIGN.md 5.2 第 2 条）：
 * overlay 实时预览与拍照烧录读同一个 WatermarkModel，改字只是字段赋值 + invalidate，
 * onResume 不重建模型、不重新解析任何东西。
 */
object AppState {

    /** 当前水印数据（captureTime 由 currentModel() 渲染时实时刷新） */
    @Volatile
    var model: WatermarkModel = WatermarkModel(
        templateId = WatermarkTemplates.ID_PROJECT,
        title = WatermarkCamera.DEFAULT_TITLE,
        workArea = "",
        workContent = "",
        location = "",
        remark = ""
    )

    /** 当前定位文本（Geocoder 反查地址 / 经纬度 / 占位） */
    @Volatile
    var locationText: String = ""

    // ---------------- B8a 动态字段（值与启用状态都持久化） ----------------

    /** 工程记录「施工负责人」值（老模型无此字段，单独存 + 进 fields） */
    @Volatile
    private var personText: String = ""

    /** 启用状态：按模板各一份，下标对齐 WatermarkFieldKeys.PROJECT / CLASSIC，默认全开 */
    @Volatile
    private var projectOn: BooleanArray = BooleanArray(WatermarkFieldKeys.PROJECT.size) { true }
    @Volatile
    private var classicOn: BooleanArray = BooleanArray(WatermarkFieldKeys.CLASSIC.size) { true }

    /** 渲染用字段表缓存：按 model 实例身份命中（任何字段/地点/启用状态变化都会换新 model 实例），
     *  避免 overlay.onDraw 反复 new（DESIGN 5.2 第 3 条） */
    @Volatile
    private var fieldsCache: List<WatermarkField>? = null
    @Volatile
    private var fieldsFor: WatermarkModel? = null

    // B15/B16：检修场景用语 + 「作业项目」独立成行（原"施工区域/施工内容/施工负责人"）。
    // 字间距由渲染器 drawLabel 疏排自动对齐（LABEL_W/列宽不动），这里只改文字；classicLabels（经典模板）一律不动。
    // 下标必须与 WatermarkFieldKeys.PROJECT 一一对齐。
    private val projectLabels = arrayOf(
        "标题", "图标", "时间", "作业区域", "作业内容", "设备编号", "作业项目", "作业人", "地点", "备注"
    )
    private val classicLabels = arrayOf("时间", "日期", "星期", "地点")

    /**
     * B15 标签改名的历史包袱：老版本编辑页会把"当时的默认标签"整表写进 SP(PREF_LABELS_PROJECT)，
     * 恢复时这些旧默认名会遮蔽新默认名（水印上还是"施工区域"）。
     * 这里把仍等于旧默认名的条目丢掉 = 用新默认名；用户真正自定义过的标签照旧保留。
     * （B16 追加：上一版把 workContent 临时叫过"作业项目"，同样丢弃，给新的 itemName 行让位）
     */
    private val legacyProjectLabels = mapOf(
        WatermarkFieldKeys.WORK_AREA to setOf("施工区域"),
        WatermarkFieldKeys.WORK_CONTENT to setOf("施工内容", "作业项目"),
        WatermarkFieldKeys.PERSON to setOf("施工负责人")
    )

    private fun migrateProjectLabels(map: Map<String, String>): Map<String, String> {
        if (map.isEmpty()) return map
        val out = LinkedHashMap<String, String>(map.size)
        for ((key, value) in map) {
            if (legacyProjectLabels[key]?.contains(value) == true) continue // 等于旧默认名 → 回落新默认名
            out[key] = value
        }
        return out
    }

    /** B9 自定义标签：按模板各一份（key → 用户改过的标签；缺 key / 空串 → 用默认标签） */
    @Volatile
    private var projectLabelMap: Map<String, String> = emptyMap()
    @Volatile
    private var classicLabelMap: Map<String, String> = emptyMap()

    /**
     * B10 自定义行（编辑页「＋ 新增行」追加，排在默认表体行之后，按数组顺序渲染）。
     * B12：新增稳定 id（拖动排序时用来标识同一行，与渲染顺序解耦）。
     * 持久化：按模板各一份 org.json 数组 `[{id,label,value,enabled}]`，key = wm_custom_project / wm_custom_classic。
     */
    data class CustomRow(
        val label: String,
        val value: String,
        val enabled: Boolean,
        val id: String = ""
    )

    /** 自定义行 key 前缀（fields 里唯一标识，不与默认字段 key 冲突） */
    const val CUSTOM_KEY_PREFIX = "custom_"

    /** 自定义行上限（渲染器 MAX_ROWS = 默认 5 表体行 + 8 自定义行） */
    const val CUSTOM_MAX = 8
    /** 新增行默认标签 */
    const val DEFAULT_CUSTOM_LABEL = "新行"

    @Volatile
    private var projectCustom: List<CustomRow> = emptyList()
    @Volatile
    private var classicCustom: List<CustomRow> = emptyList()

    /** B11b 图标：编辑页「默认」项文案（渲染走菱形贴图）；自定义时存 emoji 字符本身 */
    const val ICON_DEFAULT_TEXT = "默认"

    /** B11b 不可删除的默认行：工程记录标题/图标/时间固定在蓝头；经典模板时间不可删。
     *  B12：地点行也纳入不可删（工程记录 = 标题/图标/时间/地点，经典 = 时间/地点） */
    private val projectUndeletable = setOf(
        WatermarkFieldKeys.TITLE,
        WatermarkFieldKeys.ICON,
        WatermarkFieldKeys.TIME,
        WatermarkFieldKeys.LOCATION
    )
    private val classicUndeletable = setOf(WatermarkFieldKeys.TIME, WatermarkFieldKeys.LOCATION)

    /** B11b 图标 emoji："" = 默认菱形贴图，非空 = 自定义 emoji（仅工程记录） */
    @Volatile
    private var projectIcon: String = ""

    /** B11b 被删除的默认行 key（按模板各一份，buildFields 里过滤，编辑页也不再显示） */
    @Volatile
    private var projectDeleted: Set<String> = emptySet()
    @Volatile
    private var classicDeleted: Set<String> = emptySet()

    /** B12 行顺序（按模板各一份；空表 = 没排过序，buildFields 退回字段表原顺序） */
    @Volatile
    private var projectOrder: List<String> = emptyList()
    @Volatile
    private var classicOrder: List<String> = emptyList()

    /** 地址显示级别（B4b）缓存值：检测地点选择页"修改"后的变化 */
    @Volatile
    var locLevel = 1
        private set

    /** 调用方显式给定（或设置页存过）的地点：非空则锁死，不被实时定位覆盖 */
    @Volatile
    private var lockedLocation: String? = null

    @Volatile
    private var editable: Boolean = true

    @Volatile
    var requireLocation: Boolean = true

    @Volatile
    private var templateFromIntent: Boolean = false

    /** editable=false 时（后续阶段）隐藏编辑入口，参数锁死 */
    fun isEditable(): Boolean = editable

    /**
     * 解析调起参数：Intent extras > SharedPreferences("wm_prefs") > 兜底。
     * 只在 onCreate（含 savedInstanceState==null）调用一次。
     */
    fun configure(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
        locLevel = LocationProvider.level(context)

        val intentTemplate = intent?.getStringExtra(WatermarkCamera.EXTRA_TEMPLATE)
            ?.takeIf { WatermarkTemplates.isKnown(it) }
        // 调起方显式指定模板时，本次会话固定用该模板；onResume 不能被“上次记住的模板”覆盖
        templateFromIntent = intentTemplate != null
        val template = intentTemplate
            ?: prefs.getString(WatermarkCamera.PREF_TEMPLATE, null)
                ?.takeIf { WatermarkTemplates.isKnown(it) }
            ?: WatermarkTemplates.ID_PROJECT

        val title = intent?.stringOr(WatermarkCamera.EXTRA_TITLE)
            ?: prefs.getString(WatermarkCamera.PREF_TITLE, null)
            ?: WatermarkCamera.DEFAULT_TITLE
        val workArea = intent?.stringOr(WatermarkCamera.EXTRA_WORK_AREA)
            ?: prefs.getString(WatermarkCamera.PREF_WORK_AREA, "") ?: ""
        val workContent = intent?.stringOr(WatermarkCamera.EXTRA_WORK_CONTENT)
            ?: prefs.getString(WatermarkCamera.PREF_WORK_CONTENT, "") ?: ""
        val remark = intent?.stringOr(WatermarkCamera.EXTRA_REMARK)
            ?: prefs.getString(WatermarkCamera.PREF_REMARK, "") ?: ""
        // B15：「作业人」调起方 extras 优先级最高：非空（含非空白）即用它，空串/纯空白/非 String 类型都归一处理；
        // 缺省才回落 prefs。B14 旧写法只走 getStringExtra，调起方塞空串或 CharSequence 时取不到值 → 水印显示占位。
        val personArg = intent?.nonBlankExtra(WatermarkCamera.EXTRA_PERSON)
        // B16：「作业项目」优先级与 person 一致：extras 非空即显示，缺省回落上次记住的值
        val itemNameArg = intent?.nonBlankExtra(WatermarkCamera.EXTRA_ITEM_NAME)
        val itemName = itemNameArg ?: (prefs.getString(WatermarkCamera.PREF_ITEM_NAME, "") ?: "")
        // 「设备编号」：宿主 app extras 传入；没传回落 prefs（通常为空 → buildFields 不生成该行，水印无此排）
        val deviceNo = intent?.stringOr(WatermarkCamera.EXTRA_DEVICE_NO)
            ?: prefs.getString(WatermarkCamera.PREF_DEVICE_NO, "") ?: ""
        val locArg = intent?.stringOr(WatermarkCamera.EXTRA_LOCATION)
            ?: prefs.getString(WatermarkCamera.PREF_LOCATION, "") ?: ""

        lockedLocation = locArg.ifEmpty { null }

        editable = if (intent != null && intent.hasExtra(WatermarkCamera.EXTRA_EDITABLE)) {
            intent.getBooleanExtra(WatermarkCamera.EXTRA_EDITABLE, true)
        } else {
            prefs.getBoolean(WatermarkCamera.PREF_EDITABLE, true)
        }
        requireLocation = if (intent != null && intent.hasExtra(WatermarkCamera.EXTRA_REQUIRE_LOCATION)) {
            intent.getBooleanExtra(WatermarkCamera.EXTRA_REQUIRE_LOCATION, true)
        } else {
            prefs.getBoolean(WatermarkCamera.PREF_REQUIRE_LOCATION, true)
        }

        val showWeek = prefs.getBoolean(WatermarkCamera.PREF_SHOW_WEEK, true)
        val show24h = prefs.getBoolean(WatermarkCamera.PREF_TIME_FORMAT_24H, true)
        // B8a：字段值与启用状态持久化恢复（重启后保留）；B14：负责人优先取调起方传入值
        personText = personArg ?: (prefs.getString(WatermarkCamera.PREF_PERSON, "") ?: "")
        // B15：extras 传进来的作业人同时写回 prefs —— 进程被回收后 Activity 重建（savedInstanceState != null）
        // 内存态清零，没有这份持久化就再也拿不回调起方的值（现已一律重解析 intent，这里是双保险）
        if (personArg != null) prefs.edit().putString(WatermarkCamera.PREF_PERSON, personArg).apply()
        // B16：作业项目同理写回 prefs（双保险，进程重建后也能恢复）
        if (itemNameArg != null) prefs.edit().putString(WatermarkCamera.PREF_ITEM_NAME, itemNameArg).apply()
        projectOn = parseEnabled(prefs.getString(WatermarkCamera.PREF_FIELDS_PROJECT, null), WatermarkFieldKeys.PROJECT)
        classicOn = parseEnabled(prefs.getString(WatermarkCamera.PREF_FIELDS_CLASSIC, null), WatermarkFieldKeys.CLASSIC)
        // B9：自定义标签恢复（JSON，缺省/损坏回落空表=全用默认标签）
        projectLabelMap = migrateProjectLabels(parseLabels(prefs.getString(WatermarkCamera.PREF_LABELS_PROJECT, null)))
        classicLabelMap = parseLabels(prefs.getString(WatermarkCamera.PREF_LABELS_CLASSIC, null))
        // B10：自定义行恢复（JSON 数组，缺省/损坏回落空表）
        projectCustom = parseCustom(prefs.getString(WatermarkCamera.PREF_CUSTOM_PROJECT, null))
        classicCustom = parseCustom(prefs.getString(WatermarkCamera.PREF_CUSTOM_CLASSIC, null))
        // B11b：被删默认行 + 图标 emoji 恢复
        // B12：加载时按最新可删白名单过滤（地点已改为不可删，老数据里被删的地点行自动恢复显示）
        projectDeleted = parseDeleted(prefs.getString(WatermarkCamera.PREF_DELETED_PROJECT, null))
            .filterTo(LinkedHashSet()) { isDeletable(WatermarkTemplates.ID_PROJECT, it) }
        classicDeleted = parseDeleted(prefs.getString(WatermarkCamera.PREF_DELETED_CLASSIC, null))
            .filterTo(LinkedHashSet()) { isDeletable(WatermarkTemplates.ID_CLASSIC, it) }
        projectIcon = prefs.getString(WatermarkCamera.PREF_ICON_PROJECT, "") ?: ""
        // B12：行顺序恢复（JSON 字符串数组，缺省/损坏回落空表 = 字段表原顺序）
        projectOrder = parseOrder(prefs.getString(WatermarkCamera.PREF_ORDER_PROJECT, null))
        classicOrder = parseOrder(prefs.getString(WatermarkCamera.PREF_ORDER_CLASSIC, null))
        model = WatermarkModel(
            templateId = template,
            title = title,
            workArea = workArea,
            workContent = workContent,
            location = locationForRender(),
            remark = remark,
            itemName = itemName,
            deviceNo = deviceNo,
            showWeek = showWeek,
            show24h = show24h
        )
        // B15：调起参数一律重算字段表缓存。personText 不在 WatermarkModel 里，
        // 只靠"换 model 实例"隐式失效缓存；显式清一次杜绝任何旧字段表把 extras 的值遮蔽成占位符。
        fieldsCache = null
        fieldsFor = null
    }

    /**
     * 从设置页返回时同步"设置页专属"项（默认模板 / 星期 / 24h / 定位开关）。
     * 不覆盖 Intent 传入的字段值；值真变了才 copy 模型（DESIGN 5.2 第 2 条：不重建、不重解析）。
     */
    fun reloadPrefs(context: Context) {
        val prefs = context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
        val template = if (templateFromIntent) {
            model.templateId
        } else {
            prefs.getString(WatermarkCamera.PREF_TEMPLATE, null)
                ?.takeIf { WatermarkTemplates.isKnown(it) } ?: model.templateId
        }
        val showWeek = prefs.getBoolean(WatermarkCamera.PREF_SHOW_WEEK, true)
        val show24h = prefs.getBoolean(WatermarkCamera.PREF_TIME_FORMAT_24H, true)
        val locOn = prefs.getBoolean(WatermarkCamera.PREF_REQUIRE_LOCATION, true)
        // B4b：地点选择页改了地址级别 → 用缓存逆地理按新级别重组自动地点（不重新定位）
        val level = LocationProvider.level(context)
        var locChanged = false
        if (level != locLevel) {
            locLevel = level
            if (lockedLocation == null) {
                val recomposed = LocationProvider.recomposeLast(context)
                if (recomposed != null && recomposed != locationText) {
                    locationText = recomposed
                    locChanged = true
                }
            }
        }
        if (template != model.templateId || showWeek != model.showWeek ||
            show24h != model.show24h || locOn != requireLocation || locChanged
        ) {
            requireLocation = locOn
            model = model.copy(
                templateId = template,
                showWeek = showWeek,
                show24h = show24h,
                location = locationForRender()
            )
        } else {
            requireLocation = locOn
        }
    }

    private fun Intent.stringOr(key: String): String? = getStringExtra(key)?.ifEmpty { null }

    /**
     * B15 extras 宽松取值：Bundle 里存的不是 String（CharSequence / 其它可 toString 的类型）时
     * getStringExtra 会返回 null，导致调起方明明传了值却被丢弃；这里统一转字符串并把空串/纯空白当作"没传"。
     */
    private fun Intent.nonBlankExtra(key: String): String? {
        if (!hasExtra(key)) return null
        val raw = when (val v = extras?.get(key)) {
            null -> return null
            is String -> v
            is CharSequence -> v.toString()
            else -> v.toString()
        }
        return raw.trim().takeIf { it.isNotEmpty() }
    }

    /** 定位文本更新（后台线程回调后在主线程调用），同步进模型 */
    fun updateLocation(text: String?) {
        locationText = text ?: ""
        model = model.copy(location = locationForRender())
    }

    /**
     * B4b 地点选择页"采用"：锁定地点文本（语义同 B3 编辑对话框：非空不被 GPS 覆盖）
     * 并持久化 wm_prefs.location。与编辑对话框兼容：谁后写谁生效。
     */
    fun lockLocation(context: Context, text: String) {
        lockedLocation = text
        model = model.copy(location = locationForRender())
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_LOCATION, text)
            .apply()
    }

    /** 编辑对话框"地点"输入框预填值：只显示调用方/用户显式锁定的地点（实时定位不回填） */
    fun editLocation(): String = lockedLocation ?: ""

    /** B8b 整页编辑页：该模板该字段是否启用（未持久化过则默认 true，与 buildFields 一致） */
    fun isFieldEnabled(templateId: String, key: String): Boolean {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val keys = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val idx = keys.indexOf(key)
        if (idx < 0) return false
        return (if (classic) classicOn else projectOn)[idx]
    }

    /** B8b 整页编辑页：「施工负责人」当前值（老模型无此字段，单独存） */
    fun person(): String = personText

    /** B9：地点是否被用户手选/自定义锁定（true 时自动定位不再覆盖） */
    fun isLocationLocked(): Boolean = lockedLocation != null

    /** B9 编辑页：该模板该字段的**默认**标签（未自定义时的展示/回落值） */
    fun defaultLabel(templateId: String, key: String): String {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val keys = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val idx = keys.indexOf(key)
        val labels = if (classic) classicLabels else projectLabels
        return if (idx in labels.indices) labels[idx] else key
    }

    /** B9 编辑页：该模板该字段的当前标签（自定义优先，空/缺省回落默认） */
    fun label(templateId: String, key: String): String {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val map = if (classic) classicLabelMap else projectLabelMap
        val v = map[key]
        return if (v.isNullOrEmpty()) defaultLabel(templateId, key) else v
    }

    /**
     * B9 编辑页保存：整表自定义标签落盘（按模板各一份 org.json）。
     * 只存「与默认不同且非空」的项：清空/回填默认 ⇒ 该 key 不落盘，渲染时回落默认标签。
     */
    fun setLabels(context: Context, templateId: String, labels: Map<String, String>) {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val keys = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val defaults = if (classic) classicLabels else projectLabels
        val jo = JSONObject()
        try {
            for (i in keys.indices) {
                val v = labels[keys[i]]?.trim().orEmpty()
                if (v.isNotEmpty() && v != defaults[i]) jo.put(keys[i], v)
            }
        } catch (t: Throwable) {
            /* ignore：极端字符导致 put 失败时保留原表 */
            return
        }
        val json = jo.toString()
        if (classic) classicLabelMap = parseLabels(json) else projectLabelMap = parseLabels(json)
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(if (classic) WatermarkCamera.PREF_LABELS_CLASSIC else WatermarkCamera.PREF_LABELS_PROJECT, json)
            .apply()
        model = model.copy() // 换实例 ⇒ 字段表缓存失效
    }

    /** B9：标签 JSON 解析（损坏/空 ⇒ 空表，全部回落默认标签） */
    private fun parseLabels(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            val jo = JSONObject(raw)
            val out = HashMap<String, String>(jo.length())
            val it = jo.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = jo.optString(k, "")
                if (v.isNotEmpty()) out[k] = v
            }
            out
        } catch (t: Throwable) {
            emptyMap()
        }
    }

    // ---------------- B10 自定义行（增删 + 持久化） ----------------

    /** 编辑页读：该模板当前自定义行（不可变副本语义，改要走 setCustomRows） */
    fun customRows(templateId: String): List<CustomRow> =
        if (templateId == WatermarkTemplates.ID_CLASSIC) classicCustom else projectCustom

    /**
     * B10 编辑页写：整表覆盖某模板的自定义行并持久化（org.json 数组，空表写 "[]" 清空）。
     * 换 model 实例 ⇒ 字段表缓存失效，overlay 立刻重绘。
     */
    fun setCustomRows(context: Context, templateId: String, rows: List<CustomRow>) {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val cut = if (rows.size > CUSTOM_MAX) rows.subList(0, CUSTOM_MAX).toList() else rows.toList()
        // B12：缺 id 的行按位置补 c<下标>（老数据/外部构造的行也能拿到稳定 id）
        val norm = ArrayList<CustomRow>(cut.size)
        val seen = HashSet<String>()
        for (i in cut.indices) {
            val r = cut[i]
            var id = r.id.trim()
            if (id.isEmpty() || !seen.add(id)) {
                var n = i
                id = "c$n"
                while (!seen.add(id)) id = "c" + (++n)
            }
            norm.add(if (id == r.id) r else r.copy(id = id))
        }
        if (classic) classicCustom = norm else projectCustom = norm
        val arr = JSONArray()
        for (r in norm) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("label", r.label)
                    .put("value", r.value)
                    .put("enabled", r.enabled)
            )
        }
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(
                if (classic) WatermarkCamera.PREF_CUSTOM_CLASSIC else WatermarkCamera.PREF_CUSTOM_PROJECT,
                arr.toString()
            )
            .apply()
        model = model.copy()
    }

    /** B10/B12 自定义行 JSON 解析（损坏/空 ⇒ 空表；最多取 CUSTOM_MAX 条；缺 id 的老数据按索引补 c0/c1/…） */
    private fun parseCustom(raw: String?): List<CustomRow> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<CustomRow>(arr.length().coerceAtMost(CUSTOM_MAX))
            for (i in 0 until arr.length()) {
                if (out.size >= CUSTOM_MAX) break
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim().ifEmpty { "c" + out.size }
                out.add(
                    CustomRow(
                        o.optString("label", ""),
                        o.optString("value", ""),
                        o.optBoolean("enabled", true),
                        id
                    )
                )
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }

    // ---------------- B12 行顺序（拖动排序 + 持久化） ----------------

    /** 编辑页读：该模板当前行顺序（默认行字段 key / 自定义行 custom_<id>；空表 = 未排过序） */
    fun orderIds(templateId: String): List<String> =
        if (templateId == WatermarkTemplates.ID_CLASSIC) classicOrder else projectOrder

    /**
     * 编辑页写：整表覆盖某模板的行顺序并持久化（org.json 字符串数组）。
     * 标题/图标/时间强制排最前且固定 title→icon→time（蓝头三行，拖动不允许跨过它们）。
     */
    fun setOrder(context: Context, templateId: String, ids: List<String>) {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val head = if (classic) arrayOf(WatermarkFieldKeys.TIME) else arrayOf(
            WatermarkFieldKeys.TITLE, WatermarkFieldKeys.ICON, WatermarkFieldKeys.TIME
        )
        val out = ArrayList<String>(ids.size + head.size)
        for (k in head) if (k in ids) out.add(k)
        for (k in ids) if (k.isNotEmpty() && k !in out) out.add(k)
        if (classic) classicOrder = out else projectOrder = out
        val arr = JSONArray()
        for (k in out) arr.put(k)
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(
                if (classic) WatermarkCamera.PREF_ORDER_CLASSIC else WatermarkCamera.PREF_ORDER_PROJECT,
                arr.toString()
            )
            .apply()
        model = model.copy() // 换实例 ⇒ 字段表缓存失效
    }

    /** B12 顺序 JSON 解析（损坏/空 ⇒ 空表 = 退回字段表原顺序） */
    private fun parseOrder(raw: String?): List<String> {
        if (raw.isNullOrEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val k = arr.optString(i, "")
                if (k.isNotEmpty() && seen.add(k)) out.add(k)
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }

    // ---------------- B11b 删除默认行 + 图标 emoji ----------------

    /** 该模板该字段是否允许删除（标题/图标/时间不可删；经典模板时间不可删） */
    fun isDeletable(templateId: String, key: String): Boolean {
        if (key.isEmpty()) return true // 自定义行永远可删
        val ban = if (templateId == WatermarkTemplates.ID_CLASSIC) classicUndeletable else projectUndeletable
        return key !in ban
    }

    /** 编辑页读：该模板已被删除的默认行 key 集合 */
    fun deletedKeys(templateId: String): Set<String> =
        if (templateId == WatermarkTemplates.ID_CLASSIC) classicDeleted else projectDeleted

    /**
     * B11b 编辑页写：整表覆盖被删除的默认行并持久化（org.json 字符串数组，空表写 "[]" 清空）。
     * 只保留合法且可删的 key，防止把标题/时间误存成"已删"。
     */
    fun setDeletedKeys(context: Context, templateId: String, keys: Collection<String>) {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val valid = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val out = LinkedHashSet<String>()
        for (k in keys) if (k.isNotEmpty() && k in valid && isDeletable(templateId, k)) out.add(k)
        if (classic) classicDeleted = out else projectDeleted = out
        val arr = JSONArray()
        for (k in out) arr.put(k)
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(
                if (classic) WatermarkCamera.PREF_DELETED_CLASSIC else WatermarkCamera.PREF_DELETED_PROJECT,
                arr.toString()
            )
            .apply()
        model = model.copy() // 换实例 ⇒ 字段表缓存失效
    }

    /** B11b 删除行 JSON 解析（损坏/空 ⇒ 空表） */
    private fun parseDeleted(raw: String?): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        return try {
            val arr = JSONArray(raw)
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val k = arr.optString(i, "")
                if (k.isNotEmpty()) out.add(k)
            }
            out
        } catch (t: Throwable) {
            emptySet()
        }
    }

    /** B11b 图标 emoji："" = 默认菱形贴图 */
    fun iconEmoji(): String = projectIcon

    /** B11b/B12 编辑页保存图标：空串 = 默认菱形；否则存 emoji（按 grapheme cluster 取第 1 个，支持 ZWJ 组合序列） */
    fun setIconEmoji(context: Context, value: String) {
        val v = value.trim()
        val cut = if (v.isEmpty() || graphemeCount(v) <= 1) v else firstGrapheme(v)
        projectIcon = cut
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_ICON_PROJECT, cut)
            .apply()
        model = model.copy() // 换实例 ⇒ 字段表缓存失效
    }

    /** B12 文本的 grapheme cluster 数（API 24+ 的 ICU BreakIterator；异常时退化为 char 长度） */
    fun graphemeCount(s: String): Int {
        if (s.isEmpty()) return 0
        return try {
            val bi = BreakIterator.getCharacterInstance(Locale.ROOT)
            bi.setText(s)
            var n = 0
            var p = bi.first()
            while (p != BreakIterator.DONE) {
                val q = bi.next()
                if (q == BreakIterator.DONE) break
                n++
                p = q
            }
            n
        } catch (t: Throwable) {
            s.length
        }
    }

    /** B12 取第 1 个 grapheme cluster（🏳️‍🌈 这类 ZWJ 序列整体保留）；异常时退化为第 1 个 code point */
    fun firstGrapheme(s: String): String {
        if (s.isEmpty()) return s
        return try {
            val bi = BreakIterator.getCharacterInstance(Locale.ROOT)
            bi.setText(s)
            val a = bi.first()
            val b = bi.next()
            if (a == BreakIterator.DONE || b == BreakIterator.DONE) s else s.substring(a, b)
        } catch (t: Throwable) {
            if (s.codePointCount(0, s.length) > 1) s.substring(0, s.offsetByCodePoints(0, 1)) else s
        }
    }

    /**
     * B8b 首启：把「离当前定位最近的地点名称」作为**自动**地点写入（不锁定，后续 GPS 仍可刷新）。
     * 用户已手选/自定义过地点（lockedLocation 非空）时不覆盖，返回 false。
     */
    fun applyNearestLocation(context: Context, name: String): Boolean {
        if (name.isEmpty() || lockedLocation != null) return false
        updateLocation(name)
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_NEAREST_NAME, name)
            .apply()
        return true
    }

    /** 切换模板（下阶段模板抽屉用） */
    fun setTemplate(templateId: String) {
        if (WatermarkTemplates.isKnown(templateId)) {
            model = model.copy(templateId = templateId)
        }
    }

    /** 切换模板并持久化（B3 抽屉点击）：同时写"默认模板"与"最近使用" */
    fun setTemplate(context: Context, templateId: String) {
        if (!WatermarkTemplates.isKnown(templateId)) return
        setTemplate(templateId)
        // 用户在取景页里主动换过模板，后续 onResume 以最新选择/设置为准
        templateFromIntent = false
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_TEMPLATE, templateId)
            .putString(WatermarkCamera.PREF_LAST_TEMPLATE, templateId)
            .apply()
    }

    /** 抽屉"最近"tab 置顶用 */
    fun lastTemplate(context: Context): String =
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(WatermarkCamera.PREF_LAST_TEMPLATE, WatermarkTemplates.ID_PROJECT)
            ?: WatermarkTemplates.ID_PROJECT

    /** 编辑对话框保存后用（下阶段） */
    fun updateFields(title: String, workArea: String, workContent: String, remark: String) {
        model = model.copy(title = title, workArea = workArea, workContent = workContent, remark = remark)
    }

    /**
     * B3 编辑对话框"确定"：改字段 + 写 wm_prefs 作默认值 + overlay 立刻刷新。
     * location=null 表示不改动地点；"" 表示解锁（恢复实时定位）；非空则锁死该文本。
     */
    fun updateFields(
        context: Context,
        title: String,
        workArea: String,
        workContent: String,
        location: String?,
        remark: String
    ) {
        if (location != null) lockedLocation = location.ifEmpty { null }
        model = model.copy(
            title = title,
            workArea = workArea,
            workContent = workContent,
            remark = remark,
            location = locationForRender()
        )
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_TITLE, title)
            .putString(WatermarkCamera.PREF_WORK_AREA, workArea)
            .putString(WatermarkCamera.PREF_WORK_CONTENT, workContent)
            .putString(WatermarkCamera.PREF_REMARK, remark)
            .putString(WatermarkCamera.PREF_LOCATION, location ?: "")
            .apply()
    }

    /** 渲染用地点：显式地点优先，其次实时定位，最后占位文案；定位开关关闭固定占位 */
    private fun locationForRender(): String =
        lockedLocation
            ?: if (requireLocation) locationText.ifEmpty { WatermarkCamera.PLACEHOLDER_LOCATION }
            else WatermarkCamera.PLACEHOLDER_LOCATION

    /**
     * 渲染/出参用快照：刷新 captureTime、地点与动态字段表。
     * fields 顺序即渲染顺序（自上而下），只含当前模板的字段（带 enabled 状态）。
     */
    fun currentModel(): WatermarkModel {
        val loc = locationForRender()
        val src = model
        val cached = fieldsCache
        val fields = if (cached != null && fieldsFor === src) cached else buildFields(src, loc).also {
            fieldsCache = it
            fieldsFor = src
        }
        return src.copy(location = loc, captureTime = System.currentTimeMillis(), fields = fields)
    }

    /**
     * 按当前模板构造字段表（顺序=渲染顺序；time/date/week 的显示值由渲染器按 captureTime 生成，value 留空）。
     * B12：先建 key→field 映射（默认行去掉已删的、自定义行 key=custom_<id>），再按 orderIds 依次取；
     * orderIds 里不存在/已删的 id 跳过，映射里存在但 orderIds 未列出的追加到末尾（默认行保持字段表原顺序）；
     * 没有 orderIds（老数据）时直接按映射顺序输出，即原「字段表顺序 + 自定义行追加」。
     */
    private fun buildFields(src: WatermarkModel, loc: String): List<WatermarkField> {
        val classic = src.templateId == WatermarkTemplates.ID_CLASSIC
        val keys = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val labels = if (classic) classicLabels else projectLabels
        val on = if (classic) classicOn else projectOn
        val deleted = if (classic) classicDeleted else projectDeleted
        val map = LinkedHashMap<String, WatermarkField>(keys.size + CUSTOM_MAX)
        for (i in keys.indices) {
            val key = keys[i]
            if (key in deleted) continue // B11b：编辑页删掉的行不参与渲染
            val value = when (key) {
                WatermarkFieldKeys.WORK_AREA -> src.workArea
                WatermarkFieldKeys.WORK_CONTENT -> src.workContent
                WatermarkFieldKeys.DEVICE_NO -> src.deviceNo
                WatermarkFieldKeys.ITEM_NAME -> src.itemName
                WatermarkFieldKeys.PERSON -> personText
                WatermarkFieldKeys.LOCATION -> loc
                WatermarkFieldKeys.REMARK -> src.remark
                WatermarkFieldKeys.TITLE -> src.title.ifEmpty { WatermarkCamera.DEFAULT_TITLE }
                // B11b：空串 = 默认菱形贴图；非空 = 自定义 emoji（是否显示只看 enabled）
                WatermarkFieldKeys.ICON -> projectIcon
                else -> "" // time / date / week
            }
            // 「设备编号」：app 没传编号（值为空）→ 整行不生成，水印里完全不出现
            if (key == WatermarkFieldKeys.DEVICE_NO && value.isEmpty()) continue
            map[key] = WatermarkField(key, labelOf(classic, key, labels[i]), value, on[i])
        }
        // B10/B12：自定义行按稳定 id 生成 key，顺序由 orderIds 决定（渲染器只按 fields 顺序画）
        val cs = if (classic) classicCustom else projectCustom
        for (i in cs.indices) {
            val r = cs[i]
            val id = r.id.ifEmpty { "c$i" }
            val key = CUSTOM_KEY_PREFIX + id
            map[key] = WatermarkField(
                key,
                r.label.ifEmpty { DEFAULT_CUSTOM_LABEL },
                r.value,
                r.enabled
            )
        }
        val order = if (classic) classicOrder else projectOrder
        if (order.isEmpty()) return ArrayList(map.values)
        val out = ArrayList<WatermarkField>(map.size)
        val used = HashSet<String>(map.size)
        for (k in order) {
            val f = map[k] ?: continue // 已删/不存在的 id 跳过
            if (used.add(k)) out.add(f)
        }
        for (e in map.entries) if (e.key !in used) out.add(e.value) // 老数据/新增行追加末尾
        return out
    }

    /** B9：渲染用标签 = 自定义标签（非空）否则默认标签 */
    private fun labelOf(classic: Boolean, key: String, default: String): String {
        val map = if (classic) classicLabelMap else projectLabelMap
        val v = map[key]
        return if (v.isNullOrEmpty()) default else v
    }

    /** B8a 编辑页用：切换某模板某字段的启用状态并持久化（工程记录/经典各存一份，重启保留） */
    fun setFieldEnabled(context: Context, templateId: String, key: String, enabled: Boolean) {
        val classic = templateId == WatermarkTemplates.ID_CLASSIC
        val keys = if (classic) WatermarkFieldKeys.CLASSIC else WatermarkFieldKeys.PROJECT
        val idx = keys.indexOf(key)
        if (idx < 0) return
        val on = (if (classic) classicOn else projectOn).copyOf()
        on[idx] = enabled
        if (classic) classicOn = on else projectOn = on
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(
                if (classic) WatermarkCamera.PREF_FIELDS_CLASSIC else WatermarkCamera.PREF_FIELDS_PROJECT,
                encodeEnabled(keys, on)
            )
            .apply()
        model = model.copy() // 换实例 ⇒ 字段表缓存失效
    }

    /** B8a「施工负责人」值：持久化 + 立刻刷新渲染（老模型无此字段，单独存） */
    fun setPerson(context: Context, value: String) {
        personText = value
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_PERSON, value)
            .apply()
        model = model.copy()
    }

    /** B16「作业项目」当前值（编辑页用） */
    fun itemName(): String = model.itemName

    /** 「设备编号」当前值（只读：宿主 app 传入，编辑页不提供手动输入行） */
    fun deviceNo(): String = model.deviceNo

    /** B16「作业项目」值：持久化 + 换模型实例让字段表缓存失效 */
    fun setItemName(context: Context, value: String) {
        model = model.copy(itemName = value)
        context.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(WatermarkCamera.PREF_ITEM_NAME, value)
            .apply()
    }

    /** 启用状态编码 "key=1;key=0;..."：只存 key 与开关，不含中文/空格值，无需转义 */
    private fun encodeEnabled(keys: Array<String>, on: BooleanArray): String {
        val sb = StringBuilder()
        for (i in keys.indices) {
            if (i > 0) sb.append(';')
            sb.append(keys[i]).append('=').append(if (on[i]) '1' else '0')
        }
        return sb.toString()
    }

    /** 启用状态解析：缺 key 的项回落 true（后续新增字段对老用户默认开启） */
    private fun parseEnabled(raw: String?, keys: Array<String>): BooleanArray {
        val out = BooleanArray(keys.size) { true }
        if (raw.isNullOrEmpty()) return out
        for (i in keys.indices) {
            val token = keys[i] + "="
            val at = raw.indexOf(token)
            if (at >= 0) {
                val v = at + token.length
                out[i] = v < raw.length && raw[v] == '1'
            }
        }
        return out
    }
}
