package com.kqassistant.watermark.ui

import android.annotation.SuppressLint
import android.location.Address
import android.location.Geocoder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.kqassistant.watermark.AppState
import com.kqassistant.watermark.R
import com.kqassistant.watermark.WatermarkCamera
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 地点选择页（B4b，仿原版三栏顶栏）：取消 / 位置 / 刷新 + 城市行 + 搜索框 + 附近位置列表。
 *
 * 数据源诚实说明：不引三方地图 SDK，只用系统 Geocoder.getFromLocation(lat, lng, 25)（zh-CN）。
 * 该系统接口在国产机上后端不一（ Google 后端多不可用，高德/腾讯后端反查通常只回少量"门牌级地址"，
 * 不一定给出真正的 POI 名称列表）。因此：名称按 featureName → thoroughfare → addressLine(0) 逐级
 * 兜底（有多少显示多少）；列表为空/抛异常时显示"未能获取附近位置"，搜索框自定义位置永远可用。
 *
 * 采用 → AppState.lockLocation（锁定语义同 B3：非空不被 GPS 覆盖）+ 持久化 wm_prefs.location；
 * 「修改」切 wm_loc_level（省/市/区/镇），影响列表副文案深度与未手选地点时的自动地点文本。
 */
class LocationPickerActivity : AppCompatActivity() {

    companion object {
        /** 由作业编辑页等调起时，选中地点只回传结果，不改水印相机的全局锁定地点。 */
        const val EXTRA_FOR_RESULT = "pick_for_result"
        const val EXTRA_PICKED_LOCATION = "picked_location"
    }

    private class Entry(val name: String, val address: Address, val distM: Double)

    private class Row(val main: String, val sub: String, val adopt: String?)

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var refreshing = false
    private var chained = false // 定位回来 → 接续 Geocoder 的一次性闩锁
    private var latLngTimeout: Runnable? = null

    private var entries: List<Entry> = emptyList()
    private var rows: List<Row> = listOf(Row(getStringFallback(R.string.wm_loc_locating), "", null))
    private var query = ""

    private lateinit var cityText: TextView
    private lateinit var listView: ListView
    private lateinit var searchBox: EditText
    private lateinit var refreshItem: View

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun areAllItemsEnabled(): Boolean = false
        override fun isEnabled(position: Int): Boolean = rows[position].adopt != null

        @SuppressLint("InflateParams")
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = rows[position]
            val v = LinearLayout(this@LocationPickerActivity).apply {
                orientation = LinearLayout.VERTICAL
                val padV = dp(11)
                val padH = dp(16)
                setPadding(padH, padV, padH, padV)
            }
            val mainTv = TextView(this@LocationPickerActivity).apply {
                text = row.main
                textSize = 16f
                setTextColor(0xFF222222.toInt())
            }
            v.addView(mainTv)
            if (row.sub.isNotEmpty()) {
                val subTv = TextView(this@LocationPickerActivity).apply {
                    text = row.sub
                    textSize = 12f
                    setTextColor(0xFF999999.toInt())
                    setPadding(0, dp(2), 0, 0)
                    maxLines = 2
                }
                v.addView(subTv)
            }
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            layoutParams = androidx.appcompat.app.ActionBar.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 顶栏三栏：取消（左）/ 位置（中标题已用 ActionBar）/ 刷新（右，带图标）
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
            gravity = Gravity.CENTER_VERTICAL
        }
        val cancelTv = TextView(this).apply {
            text = getString(R.string.wm_cancel)
            textSize = 15f
            setTextColor(0xFF666666.toInt())
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        cancelTv.setOnClickListener { finish() }
        bar.addView(cancelTv)
        bar.addView(TextView(this).apply {
            text = getString(R.string.wm_loc_title)
            textSize = 17f
            setTextColor(0xFF222222.toInt())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        refreshItem = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            val iv = ImageView(this@LocationPickerActivity).apply {
                setImageResource(R.drawable.ic_wm_refresh)
            }
            addView(iv)
            val tv = TextView(this@LocationPickerActivity).apply {
                text = getString(R.string.wm_loc_refresh)
                textSize = 15f
                setTextColor(0xFF3A73C3.toInt())
                setPadding(dp(3), 0, 0, 0)
            }
            addView(tv)
        }
        refreshItem.setOnClickListener { startRefresh() }
        bar.addView(refreshItem)
        root.addView(bar)

        // 城市行：大字当前城市 + 副文案；右侧「修改」蓝字 → 单选对话框切地址显示级别
        val cityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
        }
        val cityCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cityText = TextView(this).apply {
            text = getString(R.string.wm_loc_unknown_city)
            textSize = 19f
            setTextColor(0xFF222222.toInt())
            setPadding(0, 0, 0, dp(2))
        }
        cityCol.addView(cityText)
        cityCol.addView(TextView(this).apply {
            text = getString(R.string.wm_loc_level_hint)
            textSize = 12f
            setTextColor(0xFF999999.toInt())
        })
        cityRow.addView(cityCol)
        cityRow.addView(TextView(this).apply {
            text = getString(R.string.wm_loc_change)
            textSize = 15f
            setTextColor(0xFF3A73C3.toInt())
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { showLevelDialog() }
        })
        root.addView(cityRow)
        root.addView(View(this).apply {
            setBackgroundColor(0xFFEEEEEE.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        searchBox = EditText(this).apply {
            hint = getString(R.string.wm_loc_search_hint)
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        root.addView(searchBox)
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                rebuildRows()
            }
        })

        listView = ListView(this).apply {
            adapter = this@LocationPickerActivity.adapter
            divider = null
            setAdapter(adapter)
        }
        listView.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, position, _ ->
                val row = rows[position]
                val text = row.adopt ?: return@OnItemClickListener
                if (intent.getBooleanExtra(EXTRA_FOR_RESULT, false)) {
                    setResult(RESULT_OK, android.content.Intent()
                        .putExtra(EXTRA_PICKED_LOCATION, text))
                } else {
                    AppState.lockLocation(this, text)
                }
                finish() // 取景页 onResume 自动刷新 overlay
            }
        root.addView(listView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        refreshCityRow()
        startRefresh()
    }

    // ---------------------------------------------------------------- 数据

    /** 刷新=重新定位 + 重新 Geocoder；防重入；定位回调超时 12s 兜底（LocationProvider 单轮去重可能吞回调） */
    private fun startRefresh() {
        if (refreshing) return
        refreshing = true
        chained = false
        setRows(listOf(Row(getString(R.string.wm_loc_locating), "", null)))
        val timeout = Runnable { chainFromLocation() }
        latLngTimeout = timeout
        main.postDelayed(timeout, 12_000L)
        try {
            LocationProvider.request(this) { _ -> chainFromLocation() }
        } catch (t: Throwable) {
            chainFromLocation()
        }
    }

    /** 定位回来（或超时）后：用缓存坐标做 25 结果反查。一次性闩锁保证只接续一次。 */
    private fun chainFromLocation() {
        if (chained) return
        chained = true
        latLngTimeout?.let { main.removeCallbacks(it) }
        worker.execute {
            val app = applicationContext
            val lat = LocationProvider.lastLat
            val lng = LocationProvider.lastLng
            var list: List<Address>? = null
            if (!lat.isNaN() && !lng.isNaN()) {
                try {
                    list = Geocoder(app, Locale.CHINA).getFromLocation(lat, lng, 25)
                } catch (t: Throwable) {
                    list = null
                }
            }
            val res = list ?: emptyList()
            val built = ArrayList<Entry>(res.size)
            for (a in res) {
                val name = firstNonEmpty(
                    a.featureName,
                    a.thoroughfare,
                    if (a.maxAddressLineIndex >= 0) a.getAddressLine(0) else null,
                    a.subThoroughfare,
                    a.premises
                ) ?: continue
                val d = haversineMeters(lat, lng, a.latitude, a.longitude)
                built.add(Entry(name, a, d))
            }
            built.sortBy { it.distM }
            // 按名称去重（保最近的一条）
            val dedup = LinkedHashMap<String, Entry>()
            for (e in built) if (!dedup.containsKey(e.name)) dedup[e.name] = e
            val finalEntries = dedup.values.toList()
            main.post {
                entries = finalEntries
                refreshing = false
                refreshCityRow()
                rebuildRows()
            }
        }
    }

    private fun refreshCityRow() {
        cityText.text = LocationProvider.lastCity(applicationContext)
            ?: getString(R.string.wm_loc_unknown_city)
    }

    /** 列表内容 = 过滤后的条目（副文案按当前地址级别）+ 空输入外的「＋ 自定义位置」行 */
    private fun rebuildRows() {
        val q = query.trim()
        val level = LocationProvider.level(applicationContext)
        val out = ArrayList<Row>()
        for (e in entries) {
            val sub = distanceText(e.distM) + " · " + subAddress(e.address, level)
            if (q.isEmpty() || e.name.contains(q, true) || sub.contains(q, true)) {
                out.add(Row(e.name, sub, e.name))
            }
        }
        if (q.isNotEmpty()) {
            out.add(Row(getString(R.string.wm_loc_custom_fmt, q), "", q))
        }
        if (out.isEmpty()) {
            out.add(Row(getString(if (entries.isEmpty()) R.string.wm_loc_no_results
            else R.string.wm_loc_no_match), "", null))
        }
        setRows(out)
    }

    private fun setRows(newRows: List<Row>) {
        rows = newRows
        adapter.notifyDataSetChanged()
    }

    private fun subAddress(a: Address, level: Int): String {
        val composed = LocationProvider.compose(a, level)
        if (composed != null) return composed
        return if (a.maxAddressLineIndex >= 0) a.getAddressLine(0) ?: "" else ""
    }

    private fun distanceText(m: Double): String = when {
        m < 1000.0 -> getString(R.string.wm_loc_dist_m, m.toInt())
        else -> getString(R.string.wm_loc_dist_km, m / 1000.0)
    }

    // ---------------------------------------------------------------- 级别对话框

    private fun showLevelDialog() {
        val names = resources.getStringArray(R.array.wm_loc_levels)
        val current = LocationProvider.level(applicationContext)
        AlertDialog.Builder(this)
            .setTitle(R.string.wm_loc_level_title)
            .setSingleChoiceItems(names, current) { dialog, which ->
                LocationProvider.setLevel(applicationContext, which)
                dialog.dismiss()
                rebuildRows() // 副文案按新级别重组；取景页 onResume 时自动地点也随之更新
            }
            .setNegativeButton(R.string.wm_cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 工具

    private fun firstNonEmpty(vararg parts: String?): String? {
        for (p in parts) if (!p.isNullOrEmpty()) return p
        return null
    }

    private fun getStringFallback(resId: Int): String = try {
        getString(resId)
    } catch (t: Throwable) {
        ""
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLng / 2) * sin(dLng / 2)
        return 6371000.0 * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    override fun onDestroy() {
        super.onDestroy()
        latLngTimeout?.let { main.removeCallbacks(it) }
        worker.shutdown()
    }
}
