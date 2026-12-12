package com.kqassistant.watermark.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.kqassistant.watermark.R
import com.kqassistant.watermark.render.WatermarkModel
import com.kqassistant.watermark.render.WatermarkRenderer
import com.kqassistant.watermark.render.WatermarkTemplates

/**
 * 模板选择抽屉（DESIGN.md 4.2 / 截图2）。
 * 顶部行：禁选(无水印) 圆形图标 + tab「最近/工作/通用/生活」+ 右侧 v 收起；
 * 下方卡片流，卡内预览图运行时由 WatermarkRenderer 画进小 Bitmap（一次生成即缓存，
 * 不重复解码、无逐帧处理，DESIGN 5.2 第 1/6 条）。
 *
 * B5 整改：
 * 1) 卡片只留 2 款真模板（经典时间地点 / 工程记录），删掉 4 张未上线占位卡；
 * 2) tab 改为 4 个等宽 TextView（14sp、显式 sans-serif、单行居中、48dp 固定行高），
 *    绕开 M3 BottomSheet 主题注入的 textAppearance/letterSpacing + includeFontPadding=false
 *    造成的 CJK 字形裁切（真机上"最近/工作/通用/生活"显示成残缺怪字）；
 * 3) 缩略图走"无画框等比"路径：渲染前 takeFrameBox() 暂关画框制、渲染后 restoreFrameBox() 复原，
 *    否则沿用取景页锚点会把经典模板画到小图可视区外（全黑）。
 * 全部视图程序化构建（无 XML，无 measure 风暴；抽屉只在点击时创建一次）。
 */
class TemplateDrawerSheet(
    private val context: Context,
    currentId: String,
    private val lastUsedId: String,
    private val onPick: (String) -> Unit
) {

    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_WmBottomSheet)
    private val dp = context.resources.displayMetrics.density
    private var selectedId = currentId
    private var tab = TAB_WORK

    private val tabsRow = LinearLayout(context)
    private val tabLabels = ArrayList<TextView>(4)
    private val tabMarks = ArrayList<View>(4)
    private val grid = RecyclerView(context)
    private val emptyView = TextView(context)
    private val noneIcon = ImageView(context)
    private val adapter = CardAdapter()

    /** 卡片定义：id + 名称 + 是否可选（B5：只剩 2 款真模板，占位卡已删） */
    private class Card(val id: String, val nameRes: Int, val available: Boolean)

    private val workCards = listOf(
        Card(WatermarkTemplates.ID_CLASSIC, R.string.wm_tpl_classic, true),
        Card(WatermarkTemplates.ID_PROJECT, R.string.wm_tpl_project, true)
    )

    private fun cardsOfTab(): List<Card> = when (tab) {
        // 最近：两款里最近用过的排前面（不足两屏也够排开，3 列下第一行放得下）
        TAB_RECENT -> workCards.sortedByDescending { if (it.id == lastUsedId) 1 else 0 }
        TAB_WORK -> workCards
        else -> emptyList() // 通用 / 生活：v1 空态"暂无模板"
    }

    fun show() {
        WatermarkRenderer.preload(context) // 幂等：预览图需要素材已解码

        val root = LinearLayout(context)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(0, (10 * dp).toInt(), 0, (14 * dp).toInt())
        // 抽屉至少占屏高 55%：内容少也不塌成一条，弹出即完整可见（顶部不被裁切）
        root.minimumHeight = (screenHeightPx() * MIN_HEIGHT_RATIO).toInt()

        // ---- 顶部行：禁选图标 + 4 tab + 收起箭头 ----
        val header = LinearLayout(context)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL

        noneIcon.setImageResource(R.drawable.ic_wm_no_watermark)
        noneIcon.imageTintList = ColorStateList.valueOf(
            if (selectedId == WatermarkTemplates.ID_NONE) COLOR_BLUE else COLOR_ICON
        )
        noneIcon.contentDescription = context.getString(R.string.wm_tpl_none)
        noneIcon.setOnClickListener {
            onPick(WatermarkTemplates.ID_NONE)
            dialog.dismiss()
        }
        val iconSize = (26 * dp).toInt()
        header.addView(noneIcon, linearParams(iconSize, iconSize, (6 * dp).toInt(), 0))

        tabsRow.orientation = LinearLayout.HORIZONTAL
        tabsRow.gravity = Gravity.CENTER_VERTICAL
        val tabNames = intArrayOf(
            R.string.wm_tab_recent, R.string.wm_tab_work, R.string.wm_tab_general, R.string.wm_tab_life
        )
        for (i in 0 until 4) {
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            val tv = TextView(context)
            tv.setText(tabNames[i])
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            // 显式字体 + 零字距 + 保留字体内边距：不吃 M3 主题的 textAppearance/letterSpacing，
            // 也不因 includeFontPadding=false 把中文上下笔画削掉（真机乱码根因）
            tv.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL))
            tv.letterSpacing = 0f
            tv.includeFontPadding = true
            tv.maxLines = 1
            tv.ellipsize = TextUtils.TruncateAt.END
            tv.gravity = Gravity.CENTER
            tv.setSingleLine(true)
            col.addView(tv, linearParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0, 0
            ).apply { weight = 1f })
            val mark = View(context)
            mark.background = GradientDrawable().apply { setColor(COLOR_BLUE) }
            mark.visibility = View.INVISIBLE
            col.addView(mark, linearParams((20 * dp).toInt(), (3 * dp).toInt(), 0, (2 * dp).toInt()))
            col.setOnClickListener { selectTab(i) }
            // 等宽：weight=1 均分（不再 wrap_content + 12dp 挤压），行高写死 48dp
            tabsRow.addView(col, linearParams(0, (48 * dp).toInt(), 0, 0).apply { weight = 1f })
            tabLabels.add(tv)
            tabMarks.add(mark)
        }
        val tabsParams = linearParams(
            0, (48 * dp).toInt(), (4 * dp).toInt(), 0
        )
        tabsParams.weight = 1f
        header.addView(tabsRow, tabsParams)

        val collapse = ImageView(context)
        collapse.setImageResource(R.drawable.ic_wm_chevron_down)
        collapse.imageTintList = ColorStateList.valueOf(COLOR_ICON)
        collapse.contentDescription = context.getString(R.string.wm_back)
        collapse.setOnClickListener { dialog.dismiss() }
        header.addView(collapse, linearParams(iconSize, iconSize, (6 * dp).toInt(), 0))

        root.addView(header, linearParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, (8 * dp).toInt(), (2 * dp).toInt()
        ))

        // ---- 卡片流：3 列 ----
        grid.layoutManager = GridLayoutManager(context, 3)
        grid.adapter = adapter
        grid.setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), 0)
        grid.clipToPadding = false
        grid.overScrollMode = View.OVER_SCROLL_NEVER
        root.addView(grid, linearParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, (2 * dp).toInt()
        ))

        emptyView.setText(R.string.wm_no_template)
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        emptyView.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL))
        emptyView.letterSpacing = 0f
        emptyView.setTextColor(COLOR_TEXT_DIM)
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(0, (26 * dp).toInt(), 0, (26 * dp).toInt())
        emptyView.visibility = View.GONE
        root.addView(emptyView, linearParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0
        ))

        selectTab(TAB_WORK)

        dialog.setContentView(root)
        prepareSheet()
        dialog.show()
        try {
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        } catch (t: Throwable) {
            /* 主题拿不到 behavior 时保持默认弹出高度 */
        }
        hideDragHandle() // M3 抽屉默认拖拽把手：关掉，避免占掉顶部一条并被误认为裁切
    }

    /** peek ≥ 屏高 55%、跳过折叠态：弹出就完整展开，顶部不被裁 */
    private fun prepareSheet() {
        try {
            val behavior = dialog.behavior
            behavior.peekHeight = (screenHeightPx() * MIN_HEIGHT_RATIO).toInt()
            behavior.skipCollapsed = true
            behavior.isFitToContents = true
            behavior.isDraggable = false
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    /** 关掉 M3 抽屉的拖拽把手（BottomSheetDragHandleView）：它占掉顶部一条，容易被当成裁切 */
    private fun hideDragHandle() {
        try {
            if (detachDragHandleById()) return
            val decor = dialog.window?.decorView ?: return
            detachDragHandleByName(decor)
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    /** 按 material 的 sheet/把手 id 查找（拿不到返回 false） */
    private fun detachDragHandleById(): Boolean {
        val sheet = dialog.findViewById<ViewGroup>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return false
        val nameId = context.resources.getIdentifier("drag_handle", "id", context.packageName)
        if (nameId == 0) return false
        val handle = sheet.findViewById<View>(nameId) ?: return false
        handle.visibility = View.GONE
        return true
    }

    /** 兜底：按类名遍历找把手（不同 material 版本 id 名不一致） */
    private fun detachDragHandleByName(view: View): Boolean {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.javaClass.name.contains("BottomSheetDragHandleView")) {
                    child.visibility = View.GONE
                    return true
                }
                if (detachDragHandleByName(child)) return true
            }
        }
        return false
    }

    private fun screenHeightPx(): Int = try {
        context.resources.displayMetrics.heightPixels
    } catch (t: Throwable) {
        1280
    }

    private fun selectTab(index: Int) {
        tab = index
        for (i in 0 until 4) {
            val on = i == index
            tabLabels[i].setTextColor(if (on) Color.WHITE else COLOR_TEXT_DIM)
            tabLabels[i].setTypeface(
                Typeface.create(Typeface.SANS_SERIF, if (on) Typeface.BOLD else Typeface.NORMAL),
                if (on) Typeface.BOLD else Typeface.NORMAL
            )
            tabMarks[i].visibility = if (on) View.VISIBLE else View.INVISIBLE
        }
        val empty = cardsOfTab().isEmpty()
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        grid.visibility = if (empty) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    // ---------------- 卡片 RecyclerView ----------------

    private inner class CardHolder(
        val root: FrameLayout,
        val card: LinearLayout,
        val image: ImageView,
        val name: TextView
    ) : RecyclerView.ViewHolder(root)

    private inner class CardAdapter : RecyclerView.Adapter<CardHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder {
            // 不设 layoutParams：RecyclerView 自己生成 RecyclerView.LayoutParams
            // （GridLayoutManager 按列宽测量），卡片间距用外层 padding 做
            val gap = (4 * dp).toInt()
            val root = FrameLayout(parent.context)
            root.setPadding(gap, gap, gap, gap)

            val card = LinearLayout(parent.context)
            card.orientation = LinearLayout.VERTICAL
            card.gravity = Gravity.CENTER_HORIZONTAL
            root.addView(card, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            val image = ImageView(parent.context)
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            image.adjustViewBounds = false
            card.addView(image, linearParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (104 * dp).toInt(), 0, 0
            ))

            val name = TextView(parent.context)
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            name.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL))
            name.letterSpacing = 0f
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            name.gravity = Gravity.CENTER
            card.addView(name, linearParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, (4 * dp).toInt()
            ))

            val holder = CardHolder(root, card, image, name)
            card.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                onCardClick(cardsOfTab()[pos])
            }
            return holder
        }

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            val card = cardsOfTab()[position]
            holder.name.setText(card.nameRes)
            val selected = card.available && card.id == selectedId
            holder.name.setTextColor(if (selected) Color.WHITE else COLOR_TEXT)
            holder.image.setImageBitmap(preview(card.id))
            holder.card.background = GradientDrawable().apply {
                cornerRadius = 8f * dp
                if (selected) setStroke((2 * dp).toInt(), COLOR_BLUE) else setColor(0x14FFFFFF)
            }
        }

        override fun getItemCount(): Int = cardsOfTab().size
    }

    private fun onCardClick(card: Card) {
        if (!card.available) {
            Toast.makeText(context, R.string.wm_template_soon, Toast.LENGTH_SHORT).show()
            return
        }
        selectedId = card.id
        adapter.notifyDataSetChanged()
        onPick(card.id)
        dialog.dismiss()
    }

    // ---------------- 预览图（运行时渲染 + 进程内缓存） ----------------

    /**
     * 缓存键 = 模板 id + 文案版本号（sampleModel 内容一改即换键，旧图自动失效）。
     * 渲染前把取景锚点取走并清空：卡片小图不是取景 view，沿用锚点会把水印推到画布外。
     */
    private fun preview(id: String): Bitmap {
        val key = id + "@" + TEXT_VERSION
        val old = previews[key]
        if (old != null && !old.isRecycled) return old
        val bmp = Bitmap.createBitmap(PREVIEW_W, PREVIEW_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(COLOR_PREVIEW_BG) // 模拟暗色取景背景，水印按同一路径叠在上面
        val saved = WatermarkRenderer.takeFrameBox()
        try {
            WatermarkRenderer.draw(canvas, PREVIEW_W, PREVIEW_H, sampleModel(id))
        } finally {
            WatermarkRenderer.restoreFrameBox(saved)
        }
        // 同一模板的旧版本预览让位，缓存里最多一份，常驻量恒定（DESIGN 5.2 第 6 条）
        val stale = previews.put(key, bmp)
        if (stale != null && stale !== bmp && !stale.isRecycled) stale.recycle()
        return bmp
    }

    /** 2 张卡的样例数据：时间=当前、地点=我在这里、其余字段用简短示例文本 */
    private fun sampleModel(id: String): WatermarkModel = when (id) {
        WatermarkTemplates.ID_CLASSIC -> WatermarkModel(
            WatermarkTemplates.ID_CLASSIC, "", "", "", "我在这里", "",
            true, sampleTime()
        )
        else -> WatermarkModel(
            WatermarkTemplates.ID_PROJECT, "工程记录", "3 号楼东侧", "外立面真石漆", "我在这里", "晴 18℃",
            true, sampleTime()
        )
    }

    /** 分钟级对齐的当前时刻：同一分钟内反复开抽屉命中同一缓存 */
    private fun sampleTime(): Long = System.currentTimeMillis() / 60_000L * 60_000L

    private fun linearParams(
        w: Int,
        h: Int,
        leftTop: Int,
        bottom: Int
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h).apply {
        setMargins(leftTop, leftTop, leftTop, bottom)
    }

    companion object {
        private const val TAB_RECENT = 0
        private const val TAB_WORK = 1
        private const val TAB_GENERAL = 2
        private const val TAB_LIFE = 3

        private const val PREVIEW_W = 240
        private const val PREVIEW_H = 300

        /** 卡片预览文案版本号（示例文本变更时 +1，缓存键随之更换） */
        private const val TEXT_VERSION = "b5"

        private const val MIN_HEIGHT_RATIO = 0.55f

        private const val COLOR_BLUE = 0xFF4E7CC4.toInt()
        private const val COLOR_ICON = 0xFFFFFFFF.toInt()
        private const val COLOR_TEXT = 0xFFDDDDDD.toInt()
        private const val COLOR_TEXT_DIM = 0xFF999999.toInt()
        private const val COLOR_PREVIEW_BG = 0xFF33373B.toInt()

        /** 2 张小预览 Bitmap 一次生成常驻（约 0.6MB），滚动复用，不重复解码 */
        private val previews = HashMap<String, Bitmap>()
    }
}
