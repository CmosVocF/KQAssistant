package com.kqassistant.watermark.ui

import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.kqassistant.watermark.AppState
import com.kqassistant.watermark.R
import com.kqassistant.watermark.WatermarkCamera
import com.kqassistant.watermark.render.WatermarkFieldKeys
import com.kqassistant.watermark.render.WatermarkTemplates
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 水印编辑**整页**（B8b 建立，B9 重排，B10 换下划线样式，**B11b 统一行高 + 全行可删 + 图标 emoji**）。
 *
 * 每行 = [标签 EditText 110dp，同样只有一条底部细线] [值 EditText，weight=1，底部细线]
 *        [勾选 28dp] [「×」删除 24dp（仅可删行）]，
 * **行高统一 56dp**，行内控件全部垂直居中，行间**不加分隔线**，页面左右 padding 16dp。
 * 值输入框一律单行（maxLines=1/singleLine，长文本横向滚动），不再有多行行。
 *
 * 行序（严格自上而下 = 渲染顺序）：
 *  - 工程记录默认 8 行：标题 / 图标 / 时间(只读) / 施工区域 / 施工内容 / 施工负责人 / 地点 / 备注
 *  - 经典时间地点 4 行：时间(只读) / 日期(只读) / 星期(只读) / 地点
 *  - 自定义行（仅工程记录）：追加在默认行之后，最多 [AppState.CUSTOM_MAX] 行
 *
 * 删除：除「标题 / 图标 / 时间 / 地点」（经典模板为「时间 / 地点」）外全可删；默认行删除写 wm_deleted_*，
 * 自定义行删除走 wm_custom_* 数组移除。全删空时水印只剩蓝头，渲染器自然收缩到最小高。
 *
 * B12 拖动排序（仅工程记录）：每行左侧 24dp「≡」手柄，标题/图标/时间不可拖（落点下限 = 第一个可拖行），
 * 拖动即时换位（复用 View，文本不丢），抬起落盘 wm_order_project（默认行 key / 自定义行 custom_<id>）。
 *
 * 图标：值文本未自定义显示「默认」（菱形贴图），已自定义显示 emoji 本身；点击可选默认 / 自定义 emoji
 * （B12 按 grapheme cluster 限 1 个，支持 🏳️‍🌈 这类 ZWJ 组合序列）。持久化 wm_icon_project（空串 = 默认菱形）。
 * 是否显示统一由右侧勾选框控制。
 *
 * 保存：默认行写启用状态（wm_fields_*）/标签（wm_labels_*）/值（老 prefs key）；
 * 自定义行整表写 wm_custom_project；删除集合写 wm_deleted_*；图标写 wm_icon_project。
 */
class WatermarkEditActivity : AppCompatActivity() {

    private enum class Kind { TEXT, ICON }

    /** 一行 = 自带视图的持有者（增删行时直接操作列表顺序，保存时按顺序重建自定义行） */
    private inner class RowView(
        val key: String,            // 默认字段 key；自定义行为空串
        val label: String,          // 初始标签
        val value: String,          // 初始值
        val readOnly: Boolean,
        val kind: Kind,
        val custom: Boolean,
        val enabled: Boolean,
        val customId: String = ""   // B12 自定义行稳定 id（默认行空串）
    ) {
        lateinit var root: LinearLayout
        lateinit var labelEt: EditText
        var valueEt: EditText? = null
        var valueTv: TextView? = null
        lateinit var check: CheckBox

        fun valueText(): String =
            valueEt?.text?.toString()?.trim() ?: valueTv?.text?.toString()?.trim().orEmpty()

        fun labelText(): String = labelEt.text?.toString()?.trim().orEmpty()
    }

    private val rows = ArrayList<RowView>(12)
    private var body: LinearLayout? = null
    private var addButton: TextView? = null
    private var initialLocation = ""

    /** 被删的默认行 key（初值 = 已持久化的删除集合，保存时整表覆盖写回） */
    private val pendingDeleted = LinkedHashSet<String>()

    /** 图标 emoji："" = 默认菱形贴图 */
    private var iconEmojiValue = ""

    private val classic: Boolean
        get() = AppState.model.templateId == WatermarkTemplates.ID_CLASSIC

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        buildRows()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
        }
        root.addView(buildTopBar())

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(24))
        }
        for (r in rows) container.addView(buildRow(r))
        if (!classic) {
            val btn = TextView(this).apply {
                text = "＋ 新增行"
                textSize = 15f
                setTextColor(0xFF3A73C3.toInt())
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
                )
                setOnClickListener { addCustomRow() }
            }
            addButton = btn
            container.addView(btn)
        }
        body = container

        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(container)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(root)
    }

    // ---------------------------------------------------------------- 行数据

    private fun buildRows() {
        val m = AppState.model
        val tpl = m.templateId
        val now = Date()
        initialLocation = m.location
        iconEmojiValue = AppState.iconEmoji()
        val deleted = AppState.deletedKeys(tpl)
        pendingDeleted.clear()
        pendingDeleted.addAll(deleted)

        // 先按字段表原顺序建映射（默认行 = 字段 key，自定义行 = custom_<id>），再按持久化顺序输出
        val map = LinkedHashMap<String, RowView>(12)
        if (classic) {
            if (WatermarkFieldKeys.TIME !in deleted) {
                map[WatermarkFieldKeys.TIME] =
                    row(WatermarkFieldKeys.TIME, fmt(now, "HH:mm"), readOnly = true)
            }
            if (WatermarkFieldKeys.DATE !in deleted) {
                map[WatermarkFieldKeys.DATE] =
                    row(WatermarkFieldKeys.DATE, fmt(now, "yyyy.MM.dd"), readOnly = true)
            }
            if (WatermarkFieldKeys.WEEK !in deleted) {
                map[WatermarkFieldKeys.WEEK] = row(WatermarkFieldKeys.WEEK, weekName(now), readOnly = true)
            }
            if (WatermarkFieldKeys.LOCATION !in deleted) {
                map[WatermarkFieldKeys.LOCATION] = row(WatermarkFieldKeys.LOCATION, initialLocation)
            }
        } else {
            if (WatermarkFieldKeys.TITLE !in deleted) {
                map[WatermarkFieldKeys.TITLE] = row(
                    WatermarkFieldKeys.TITLE,
                    m.title.ifEmpty { WatermarkCamera.DEFAULT_TITLE }
                )
            }
            if (WatermarkFieldKeys.ICON !in deleted) {
                map[WatermarkFieldKeys.ICON] = RowView(
                    WatermarkFieldKeys.ICON,
                    AppState.label(tpl, WatermarkFieldKeys.ICON),
                    if (iconEmojiValue.isEmpty()) AppState.ICON_DEFAULT_TEXT else iconEmojiValue,
                    readOnly = false,
                    kind = Kind.ICON,
                    custom = false,
                    enabled = AppState.isFieldEnabled(tpl, WatermarkFieldKeys.ICON)
                )
            }
            if (WatermarkFieldKeys.TIME !in deleted) {
                map[WatermarkFieldKeys.TIME] = row(
                    WatermarkFieldKeys.TIME, fmt(now, "yyyy.MM.dd HH:mm"), readOnly = true
                )
            }
            if (WatermarkFieldKeys.WORK_AREA !in deleted) {
                map[WatermarkFieldKeys.WORK_AREA] = row(WatermarkFieldKeys.WORK_AREA, m.workArea)
            }
            if (WatermarkFieldKeys.WORK_CONTENT !in deleted) {
                map[WatermarkFieldKeys.WORK_CONTENT] = row(WatermarkFieldKeys.WORK_CONTENT, m.workContent)
            }
            // B16「作业项目」：紧跟「作业内容」下面一行
            if (WatermarkFieldKeys.ITEM_NAME !in deleted) {
                map[WatermarkFieldKeys.ITEM_NAME] = row(WatermarkFieldKeys.ITEM_NAME, m.itemName)
            }
            if (WatermarkFieldKeys.PERSON !in deleted) {
                map[WatermarkFieldKeys.PERSON] = row(WatermarkFieldKeys.PERSON, AppState.person())
            }
            if (WatermarkFieldKeys.LOCATION !in deleted) {
                map[WatermarkFieldKeys.LOCATION] = row(WatermarkFieldKeys.LOCATION, initialLocation)
            }
            if (WatermarkFieldKeys.REMARK !in deleted) {
                map[WatermarkFieldKeys.REMARK] = row(WatermarkFieldKeys.REMARK, m.remark)
            }
            // B12：自定义行带稳定 id（缺 id 的老数据按索引补 c0/c1/…），key = custom_<id>
            val cs = AppState.customRows(tpl)
            for (i in cs.indices) {
                val c = cs[i]
                val cid = c.id.ifEmpty { "c$i" }
                map[AppState.CUSTOM_KEY_PREFIX + cid] = RowView(
                    "", c.label.ifEmpty { AppState.DEFAULT_CUSTOM_LABEL }, c.value,
                    readOnly = false, kind = Kind.TEXT,
                    custom = true, enabled = c.enabled, customId = cid
                )
            }
        }

        // B12：按持久化顺序输出；orderIds 里不存在/已删的 id 跳过，未列出的追加末尾（老数据零迁移）
        val order = AppState.orderIds(tpl)
        val used = HashSet<String>(map.size)
        for (k in order) {
            val r = map[k] ?: continue
            if (used.add(k)) rows.add(r)
        }
        for (e in map.entries) if (e.key !in used) rows.add(e.value)
    }

    private fun row(
        key: String,
        value: String,
        readOnly: Boolean = false
    ): RowView = RowView(
        key, AppState.label(AppState.model.templateId, key), value,
        readOnly, Kind.TEXT, custom = false,
        enabled = AppState.isFieldEnabled(AppState.model.templateId, key)
    )

    // ---------------------------------------------------------------- 视图

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        bar.addView(TextView(this).apply {
            text = getString(R.string.wm_cancel)
            textSize = 15f
            setTextColor(0xFF666666.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = getString(R.string.wm_edit_page_title)
            textSize = 17f
            setTextColor(0xFF222222.toInt())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(TextView(this).apply {
            text = getString(R.string.wm_save)
            textSize = 15f
            setTextColor(0xFF3A73C3.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { onSave() }
        })
        return bar
    }

    /**
     * 一行：**统一行高 56dp**，标签 110dp 与值列都只有一条底部细线，控件全部垂直居中。
     * 左右分界恒定：标签固定宽 + 值 weight ⇒ 每行值列起点完全一致。
     */
    private fun buildRow(r: RowView): View {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        }
        r.root = line

        // B12 拖动手柄：每行左侧固定 24dp 槽位（不可拖行留空占位），保证标签列左边界全页对齐
        val movable = isMovable(r)
        line.addView(TextView(this).apply {
            text = if (movable) "≡" else ""
            textSize = 15f
            setTextColor(0xFFBBBBBB.toInt())
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.MATCH_PARENT)
            if (movable) setOnTouchListener(DragTouch(r))
        })

        // 标签：同样带底部细线（可编辑提示），固定 110dp、左右 padding=0；B12 加 marginEnd 断开展开的下划线
        val labelEt = EditText(this).apply {
            setText(r.label)
            textSize = 14f
            isSingleLine = true
            maxLines = 1
            setTextColor(0xFF333333.toInt())
            setHintTextColor(0xFFAAAAAA.toInt())
            background = resources.getDrawable(R.drawable.bg_wm_edit_underline, theme)
            setPadding(0, dp(6), 0, dp(6))
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_NEXT
            layoutParams = LinearLayout.LayoutParams(
                dp(110), ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(16) }
        }
        r.labelEt = labelEt
        line.addView(labelEt)

        if (r.kind == Kind.ICON) {
            // 图标行：值不可键入，点击弹「默认 / 自定义 emoji」，样式与其他行完全一致（只有底线）
            val tv = TextView(this).apply {
                text = r.value
                textSize = 15f
                setTextColor(0xFF222222.toInt())
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                includeFontPadding = false
                background = resources.getDrawable(R.drawable.bg_wm_edit_underline, theme)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(8) } // B12：底线在勾选框前结束
                setOnClickListener { pickIcon(r) }
            }
            r.valueTv = tv
            line.addView(tv)
        } else {
            val et = EditText(this).apply {
                setText(r.value)
                textSize = 15f
                setTextColor(if (r.readOnly) 0xFF666666.toInt() else 0xFF222222.toInt())
                setHintTextColor(0xFFAAAAAA.toInt())
                background = resources.getDrawable(R.drawable.bg_wm_edit_underline, theme)
                setPadding(0, dp(6), 0, dp(6)) // 左右零 padding：值文字与值列列首严格对齐
                includeFontPadding = false
                isSingleLine = true   // B11b：一律单行，长文本横向滚动（不再有 72dp 多行行）
                maxLines = 1
                inputType = InputType.TYPE_CLASS_TEXT
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                if (r.readOnly) isEnabled = false
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(8) } // B12：底线在勾选框前结束
            }
            r.valueEt = et
            line.addView(et)
        }

        val cb = CheckBox(this).apply {
            isChecked = r.enabled
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(8) }
        }
        r.check = cb
        line.addView(cb)

        // 可删行才有「×」（标题/图标/时间 没有；自定义行永远有）
        if (isDeletable(r)) {
            line.addView(TextView(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(0xFF999999.toInt())
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(4) }
                setOnClickListener { confirmDelete(r) }
            })
        }
        return line
    }

    /** 该行是否显示「×」：自定义行永远可删；默认行看 AppState 的白名单（标题/图标/时间不可删） */
    private fun isDeletable(r: RowView): Boolean {
        if (r.custom) return true
        if (r.key.isEmpty()) return true
        return AppState.isDeletable(AppState.model.templateId, r.key)
    }

    // ---------------------------------------------------------------- B12 拖动排序

    /** 可拖行：工程记录模板除标题/图标/时间之外的默认行 + 全部自定义行；经典模板不提供拖动 */
    private fun isMovable(r: RowView): Boolean {
        if (classic) return false
        if (r.custom) return true
        return r.key.isNotEmpty() &&
            r.key != WatermarkFieldKeys.TITLE &&
            r.key != WatermarkFieldKeys.ICON &&
            r.key != WatermarkFieldKeys.TIME
    }

    /** 落点下限：第一个可拖行的下标（蓝头三行不可跨过） */
    private fun firstMovableIndex(): Int {
        for (i in rows.indices) if (isMovable(rows[i])) return i
        return rows.size
    }

    /** 该行在 wm_order_* 里的 id：默认行 = 字段 key，自定义行 = custom_<id> */
    private fun rowOrderId(r: RowView): String =
        if (r.custom) AppState.CUSTOM_KEY_PREFIX + r.customId else r.key

    /** 行在列表与容器里同时换位（复用同一批 View，EditText 里的文本不丢） */
    private fun moveRow(from: Int, to: Int) {
        if (from == to || from < 0 || to < 0 || from >= rows.size || to >= rows.size) return
        val r = rows.removeAt(from)
        rows.add(to, r)
        val host = body ?: return
        host.removeView(r.root)
        host.addView(r.root, to) // rows 占 body 的前 rows.size 个子 View，下标即行下标
        host.requestLayout()
    }

    /** 落盘顺序（标题/图标/时间由 AppState.setOrder 强制排最前）；经典模板不写 */
    private fun persistOrder() {
        if (classic) return
        val ids = ArrayList<String>(rows.size)
        for (r in rows) {
            val id = rowOrderId(r)
            if (id.isNotEmpty()) ids.add(id)
        }
        AppState.setOrder(this, AppState.model.templateId, ids)
    }

    /** 自定义行新 id：现有 c<数字> 最大值 +1（也避开顺序表里残留的 custom_c<N>，防止新行占用旧位置） */
    private fun newCustomId(): String {
        var max = -1
        for (r in rows) {
            if (!r.custom) continue
            val n = r.customId.removePrefix("c").toIntOrNull()
            if (n != null && n > max) max = n
        }
        for (id in AppState.orderIds(AppState.model.templateId)) {
            if (!id.startsWith(AppState.CUSTOM_KEY_PREFIX)) continue
            val n = id.removePrefix(AppState.CUSTOM_KEY_PREFIX).removePrefix("c").toIntOrNull()
            if (n != null && n > max) max = n
        }
        return "c" + (max + 1)
    }

    /**
     * 拖动手柄触摸：按下半透明；移动按 rawY（换算到 body 坐标系）找落点行，与当前行不同立即换位；
     * 抬起/取消恢复 alpha 并落盘顺序。落点下限 = 第一个可拖行（不允许拖到标题/图标/时间之上）。
     */
    private inner class DragTouch(private val r: RowView) : View.OnTouchListener {
        private val loc = IntArray(2)

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val host = body ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    r.root.alpha = 0.6f
                    // 拖动期间禁止 ScrollView 抢走竖直滑动
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val from = rows.indexOf(r)
                    if (from < 0) return true
                    host.getLocationOnScreen(loc)
                    val y = e.rawY - loc[1]
                    // 行高统一 56dp：用「首行 top + 行高」直接算落点，避免 requestLayout 未生效时的旧 top 抖动
                    val h0 = if (rows.isEmpty()) 0 else rows[0].root.height
                    val base = if (rows.isEmpty()) 0 else rows[0].root.top
                    var target = from
                    if (h0 > 0) {
                        target = ((y - base) / h0).toInt()
                    } else {
                        for (i in rows.indices) {
                            val vv = rows[i].root
                            if (vv.height > 0 && y > vv.top + vv.height / 2f) target = i
                        }
                    }
                    val min = firstMovableIndex()
                    if (target < min) target = min
                    if (target > rows.size - 1) target = rows.size - 1
                    if (target != from) moveRow(from, target)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    r.root.alpha = 1f
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    persistOrder()
                    return true
                }
            }
            return false
        }
    }

    // ---------------------------------------------------------------- 增删行

    private fun customCount(): Int {
        var n = 0
        for (r in rows) if (r.custom) n++
        return n
    }

    /** 「＋ 新增行」：标签默认「新行」、值空、默认启用，追加在列表末尾（备注行之后、按钮之前） */
    private fun addCustomRow() {
        if (classic) return
        if (customCount() >= AppState.CUSTOM_MAX) {
            Toast.makeText(this, "自定义行最多 ${AppState.CUSTOM_MAX} 行", Toast.LENGTH_SHORT).show()
            return
        }
        val r = RowView(
            "", AppState.DEFAULT_CUSTOM_LABEL, "", readOnly = false,
            kind = Kind.TEXT, custom = true, enabled = true, customId = newCustomId()
        )
        rows.add(r)
        val host = body ?: return
        host.addView(buildRow(r), rows.size - 1) // 插在「＋ 新增行」按钮之前
        r.valueEt?.requestFocus()
    }

    /** 删除一行：默认行记进 pendingDeleted（保存时持久化），自定义行保存时随自定义数组移除 */
    private fun confirmDelete(r: RowView) {
        AlertDialog.Builder(this)
            .setMessage("删除这一行？")
            .setNegativeButton(getString(R.string.wm_cancel), null)
            .setPositiveButton("删除") { _, _ ->
                rows.remove(r)
                body?.removeView(r.root)
                if (!r.custom && r.key.isNotEmpty()) pendingDeleted.add(r.key)
            }
            .show()
    }

    /** 图标选择：「默认」（菱形贴图）/「自定义 emoji」；不再有「无」——是否显示交给右侧勾选框 */
    private fun pickIcon(r: RowView) {
        val items = arrayOf(AppState.ICON_DEFAULT_TEXT, "自定义 emoji")
        AlertDialog.Builder(this)
            .setTitle("图标")
            .setItems(items) { _, which ->
                if (which == 0) {
                    iconEmojiValue = ""
                    r.valueTv?.text = AppState.ICON_DEFAULT_TEXT
                } else {
                    askEmoji(r)
                }
            }
            .setNegativeButton(getString(R.string.wm_cancel), null)
            .show()
    }

    /**
     * 组合 emoji 输入（B12）：输入过程**不设硬性 grapheme 过滤**（🏳️‍🌈 这类 ZWJ 序列是逐字符合成的，
     * 中途拦截会打不出来），只限最大 32 个 char；点「保存」时校验 grapheme cluster 数 >1 就提示且不关闭对话框。
     * 留空 = 回到默认菱形。
     */
    private fun askEmoji(r: RowView) {
        val et = EditText(this).apply {
            setText(iconEmojiValue)
            hint = "输入 1 个 emoji"
            textSize = 20f
            isSingleLine = true
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(32))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(et)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("自定义 emoji")
            .setView(box)
            .setNegativeButton(getString(R.string.wm_cancel), null)
            .setPositiveButton(getString(R.string.wm_save), null)
            .create()
        dlg.setOnShowListener {
            // 自己接管「保存」：grapheme 数 >1 时提示并保留对话框
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v = et.text?.toString()?.trim().orEmpty()
                if (AppState.graphemeCount(v) > 1) {
                    Toast.makeText(this, "只能输入 1 个 emoji", Toast.LENGTH_SHORT).show()
                } else {
                    if (v.isEmpty()) {
                        iconEmojiValue = ""
                        r.valueTv?.text = AppState.ICON_DEFAULT_TEXT
                    } else {
                        iconEmojiValue = v
                        r.valueTv?.text = v // 完整 emoji 串（含 ZWJ 序列）
                    }
                    dlg.dismiss()
                }
            }
        }
        dlg.show()
    }

    // ---------------------------------------------------------------- 保存

    private fun onSave() {
        val tpl = AppState.model.templateId
        val m = AppState.model

        // 1) 默认行：启用状态（自定义行的启用状态随自定义行数组一起存，不写 wm_fields_*）
        for (r in rows) {
            if (r.custom || r.key.isEmpty()) continue
            AppState.setFieldEnabled(this, tpl, r.key, r.check.isChecked)
        }

        // 2) 标签：默认行整表落盘（自定义行标签随自定义行数组存）
        val labels = HashMap<String, String>(rows.size)
        for (r in rows) {
            if (r.custom || r.key.isEmpty()) continue
            labels[r.key] = r.labelText()
        }
        AppState.setLabels(this, tpl, labels)

        // 3) 值：工程记录才有标题/区域/内容/负责人/备注；经典模板保留原值不动
        if (!classic) {
            AppState.setPerson(this, valueOf(WatermarkFieldKeys.PERSON, AppState.person()))
            // B16「作业项目」随其它字段一起落盘
            AppState.setItemName(this, valueOf(WatermarkFieldKeys.ITEM_NAME, m.itemName))
        }
        val title = if (classic) m.title else valueOf(WatermarkFieldKeys.TITLE, m.title)
        val workArea = if (classic) m.workArea else valueOf(WatermarkFieldKeys.WORK_AREA, m.workArea)
        val workContent =
            if (classic) m.workContent else valueOf(WatermarkFieldKeys.WORK_CONTENT, m.workContent)
        val remark = if (classic) m.remark else valueOf(WatermarkFieldKeys.REMARK, m.remark)

        // 4) 自定义行：按当前列表顺序整表写（org.json 数组），工程记录才写
        if (!classic) {
            val cs = ArrayList<AppState.CustomRow>(customCount())
            for (r in rows) {
                if (!r.custom) continue
                cs.add(
                    AppState.CustomRow(
                        r.labelText().ifEmpty { AppState.DEFAULT_CUSTOM_LABEL },
                        r.valueText(),
                        r.check.isChecked,
                        r.customId // B12 稳定 id（拖动排序后重启仍能对上）
                    )
                )
            }
            AppState.setCustomRows(this, tpl, cs)
            // 4.5) 行顺序：按当前列表顺序落盘（标题/图标/时间由 setOrder 强制排最前）
            persistOrder()
        }

        // 5) 被删的默认行：整表覆盖写 wm_deleted_*（buildFields 里过滤）
        AppState.setDeletedKeys(this, tpl, pendingDeleted)

        // 6) 图标 emoji：空串 = 默认菱形贴图（经典模板没有图标行，不动）
        if (!classic) AppState.setIconEmoji(this, iconEmojiValue)

        // 7) 地点：没改过就不动锁定状态（改过含清空 → 按输入锁/解锁）
        val locEt = findEditor(WatermarkFieldKeys.LOCATION)
        val locText = locEt?.text?.toString()?.trim() ?: initialLocation
        val locOut = if (locText == initialLocation.trim()) AppState.editLocation() else locText
        AppState.updateFields(this, title, workArea, workContent, locOut, remark)
        finish()
    }

    private fun findEditor(key: String): EditText? {
        for (r in rows) if (!r.custom && r.key == key) return r.valueEt
        return null
    }

    private fun valueOf(key: String, fallback: String): String =
        findEditor(key)?.text?.toString()?.trim() ?: fallback

    // ---------------------------------------------------------------- 工具

    private fun fmt(date: Date, pattern: String): String =
        SimpleDateFormat(pattern, Locale.CHINA).format(date)

    private fun weekName(date: Date): String {
        val c = Calendar.getInstance(Locale.CHINA).apply { time = date }
        val names = arrayOf("日", "一", "二", "三", "四", "五", "六")
        return "星期" + names[(c.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
