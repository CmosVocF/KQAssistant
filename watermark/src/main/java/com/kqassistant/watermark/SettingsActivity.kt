package com.kqassistant.watermark

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.kqassistant.watermark.render.WatermarkTemplates
import com.kqassistant.watermark.ui.WatermarkEditDialog

/**
 * 设置页（DESIGN.md 4.4）：字段默认值 / 显示星期 / 24 小时制 / 定位开关 / 默认模板。
 * 朴素黑底白字列表（程序化 LinearLayout，无 XML、无额外依赖）。
 * 任何改动即时写 wm_prefs（apply 异步落盘，主线程不阻塞）；返回取景页由 AppState.reloadPrefs 生效。
 */
class SettingsActivity : AppCompatActivity() {

    private val prefs by lazy {
        getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
    }
    private lateinit var classicRadio: RadioButton
    private lateinit var projectRadio: RadioButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()

        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(px(18f), px(12f), px(18f), px(24f))

        // ---- 顶栏：返回 + 标题 ----
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        val back = TextView(this)
        back.setText(R.string.wm_back)
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        back.setTextColor(COLOR_DIM)
        back.setPadding(0, px(8f), px(16f), px(8f))
        back.setOnClickListener { finish() }
        bar.addView(back, lpWrap())
        val title = TextView(this)
        title.setText(R.string.wm_settings)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        title.setTextColor(Color.WHITE)
        bar.addView(title, lpWrap())
        column.addView(bar, lpMatch())

        // ---- 字段默认值（复用编辑对话框表单） ----
        column.addView(section(R.string.wm_set_fields_default))
        column.addView(
            clickableRow(getString(R.string.wm_edit_title), getString(R.string.wm_set_hint)) {
                WatermarkEditDialog.show(this) {}
            }
        )

        // ---- 开关 ----
        column.addView(
            switchRow(
                R.string.wm_set_show_week, null, prefs.getBoolean(WatermarkCamera.PREF_SHOW_WEEK, true)
            ) { on -> putBoolean(WatermarkCamera.PREF_SHOW_WEEK, on) }
        )
        column.addView(
            switchRow(
                R.string.wm_set_24h, null, prefs.getBoolean(WatermarkCamera.PREF_TIME_FORMAT_24H, true)
            ) { on -> putBoolean(WatermarkCamera.PREF_TIME_FORMAT_24H, on) }
        )
        column.addView(
            switchRow(
                R.string.wm_set_location, getString(R.string.wm_set_location_hint),
                prefs.getBoolean(WatermarkCamera.PREF_REQUIRE_LOCATION, true)
            ) { on -> putBoolean(WatermarkCamera.PREF_REQUIRE_LOCATION, on) }
        )

        // ---- 照片比例单选（B6 定案：只有 4:3 与 16:9，取景页胶囊也能切换）----
        column.addView(section(R.string.wm_set_aspect))
        val aspectGroup = RadioGroup(this)
        aspectGroup.orientation = RadioGroup.VERTICAL
        val a43 = aspectRadio(WatermarkCamera.ASPECT_4_3)
        val a169 = aspectRadio(WatermarkCamera.ASPECT_16_9)
        aspectGroup.addView(a43)
        aspectGroup.addView(a169)
        when (WatermarkCamera.sanitizeAspect(prefs.getString(WatermarkCamera.PREF_ASPECT, WatermarkCamera.ASPECT_4_3))) {
            WatermarkCamera.ASPECT_16_9 -> a169.isChecked = true
            else -> a43.isChecked = true
        }
        aspectGroup.setOnCheckedChangeListener { _, checkedId ->
            val picked = when (checkedId) {
                a43.id -> WatermarkCamera.ASPECT_4_3
                a169.id -> WatermarkCamera.ASPECT_16_9
                else -> null
            }
            if (picked != null) prefs.edit().putString(WatermarkCamera.PREF_ASPECT, picked).apply()
        }
        column.addView(aspectGroup, lpMatch())

        // ---- 默认模板单选 ----
        column.addView(section(R.string.wm_set_default_template))
        val group = RadioGroup(this)
        group.orientation = RadioGroup.VERTICAL
        classicRadio = radio(WatermarkTemplates.ID_CLASSIC, R.string.wm_tpl_classic)
        projectRadio = radio(WatermarkTemplates.ID_PROJECT, R.string.wm_tpl_project)
        group.addView(classicRadio)
        group.addView(projectRadio)
        val current = prefs.getString(WatermarkCamera.PREF_TEMPLATE, WatermarkTemplates.ID_PROJECT)
        if (current == WatermarkTemplates.ID_CLASSIC) classicRadio.isChecked = true else projectRadio.isChecked = true
        group.setOnCheckedChangeListener { _, checkedId ->
            val id = if (checkedId == classicRadio.id) {
                WatermarkTemplates.ID_CLASSIC
            } else {
                WatermarkTemplates.ID_PROJECT
            }
            prefs.edit().putString(WatermarkCamera.PREF_TEMPLATE, id).apply()
        }
        column.addView(group, lpMatch())

        val scroll = ScrollView(this)
        scroll.addView(column)
        scroll.setBackgroundColor(Color.BLACK)
        setContentView(scroll)
    }

    private fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    private fun radio(id: String, nameRes: Int): RadioButton {
        val rb = RadioButton(this)
        rb.text = getString(nameRes)
        rb.setTextColor(Color.WHITE)
        rb.id = View.generateViewId()
        rb.tag = id
        rb.setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0,
            (10 * resources.displayMetrics.density).toInt())
        return rb
    }

    /** 比例选项：文本就是比例标签（"4:3" / "16:9"），tag 同步存标签 */
    private fun aspectRadio(tag: String): RadioButton {
        val rb = RadioButton(this)
        rb.text = tag
        rb.setTextColor(Color.WHITE)
        rb.id = View.generateViewId()
        rb.tag = tag
        val pad = (10 * resources.displayMetrics.density).toInt()
        rb.setPadding(0, pad, 0, pad)
        return rb
    }

    /** 小标题（灰） */
    private fun section(resId: Int): TextView {
        val tv = TextView(this)
        tv.setText(resId)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        tv.setTextColor(0xFF4E7CC4.toInt())
        tv.setPadding(0, (18 * resources.displayMetrics.density).toInt(), 0,
            (4 * resources.displayMetrics.density).toInt())
        return tv
    }

    /** 可点整行：主文案 + 可选副文案 */
    private fun clickableRow(text: String, summary: String, onClick: () -> Unit): TextView {
        val tv = TextView(this)
        val body = if (summary.isEmpty()) text else "$text\n$summary"
        tv.text = body
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        tv.setTextColor(Color.WHITE)
        val pad = (12 * resources.displayMetrics.density).toInt()
        tv.setPadding(0, pad, 0, pad)
        tv.setOnClickListener { onClick() }
        return tv
    }

    /** 开关行：左文案（含副文案）+ 右 SwitchCompat */
    private fun switchRow(titleRes: Int, summary: String?, initial: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        val tv = TextView(this)
        tv.setText(titleRes)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        tv.setTextColor(Color.WHITE)
        texts.addView(tv, lpMatch())
        if (!summary.isNullOrEmpty()) {
            val sub = TextView(this)
            sub.text = summary
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            sub.setTextColor(COLOR_DIM)
            texts.addView(sub, lpMatch())
        }
        val textsParams = lpWrap()
        textsParams.width = 0
        textsParams.weight = 1f
        row.addView(texts, textsParams)

        val sw = SwitchCompat(this)
        sw.isChecked = initial // 先置初值再挂监听，避免创建时回写 prefs
        sw.setOnCheckedChangeListener { _, checked -> onChange(checked) }
        row.addView(sw, lpWrap())

        val pad = (12 * resources.displayMetrics.density).toInt()
        row.setPadding(0, pad, 0, pad)
        return row
    }

    private fun lpMatch(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun lpWrap(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    companion object {
        private const val COLOR_DIM = 0xFF999999.toInt()
    }
}
