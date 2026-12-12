package com.workcam.maintenance.data

/** 单个检查项目（对应 work_items.json 的 items[i]） */
data class WorkItem(
    val seq: String,
    val area: String,          // 检查位置（分组）
    val name: String,          // 维护项目
    val requirement: String,   // 维护内容及标准
    val record: String,
    val worker: String,
    val huYan: String,         // 互验人栏文本；含"照"表示要求拍照
    val zhuanXiang: String,    // 专项验人栏文本；含"照"表示要求拍照
    // ---- docx 合并结构（work_items.json v2 短键；旧作业 JSON 里没有这些字段，走默认值）----
    /** 检查位置列：1=本格是 docx 新合并块起点（vMerge restart 或无 vMerge）；0=vMerge continue */
    val ab: Int = 1,
    /** 维护项目列：同上 */
    val nb: Int = 1,
    /** 互验列：同上 */
    val hb: Int = 1,
    /** 专项验列：同上 */
    val zb: Int = 1,
    /** 互验列 "/" 载体：1=docx 用 tr2bl 对角线边框表示（td 只画线不写字）；0=单元格字符 "/" */
    val hd: Int = 0,
    /** 专项验列 "/" 载体：同上 */
    val zd: Int = 0
) {
    /** 互验列是否要求拍照 */
    val huYanNeedsPhoto: Boolean get() = huYan.contains('照')
    /** 专项验列是否要求拍照 */
    val zhuanXiangNeedsPhoto: Boolean get() = zhuanXiang.contains('照')
}

/** 一个作业类别 = 一张检修记录表 */
data class WorkCategory(
    val workName: String,      // 含开头编号与"检修记录表（适用于…）"后缀，原样保留
    val equipment: String,     // 设备大类
    val tableIndex: Int,       // 在类别列表中的下标（跨页面寻址用）
    val columnsCn: List<String>,
    val itemCount: Int,
    val items: List<WorkItem>
) {
    /** 去掉开头编号（如 "1.1" / "12." / "3 "），用于水印内容显示 */
    val workNameNoPrefix: String
        get() = workName.replaceFirst(Regex("^\\s*\\d+(\\.\\d+)*[.、\\s-]*"), "")

    /** 精简作业名：去开头编号 + 去"检修记录表"及其后"（适用于…）"后缀。
     *  例 "1.1起重机月检检修记录表（适用于1-4号线）" -> "起重机月检" */
    val simpleName: String
        get() = workName
            .replaceFirst(Regex("^\\s*\\d+(\\.\\d+)*\\s*[.、]?\\s*"), "")
            .replace(Regex("检修记录表.*$"), "")
            .trim()

    /**
     * 去重后的拍照槽位：Word 合并单元格导致同一"检查位置区域"内每行都复制了同一段
     * 拍照要求文本，实际该区域每类槽位（互验/专项验）同一要求只需拍 1 张。
     * 规则：area 内按文本去重；槽位锚定行 = 要求主题（"（拍N张XXX的照片）"里的 XXX）
     * 与本区域某 item.name 相互包含时放该行，否则放该要求首次出现的行。
     * 水印"作业项目"label：主题被 area 包含（含相等，即主题就是区域本身）→ area；
     * 主题匹配到具体 item → "area-item.name"；否则 area。
     */
    val photoSlots: List<PhotoSlot> by lazy { computePhotoSlots() }

    private fun computePhotoSlots(): List<PhotoSlot> {
        val out = ArrayList<PhotoSlot>()
        val used = HashSet<Int>()   // itemIndex*2+slot，防两槽锚到同一格
        var i = 0
        while (i < items.size) {
            val area = items[i].area
            var j = i
            while (j < items.size && items[j].area == area) j++   // [i, j) 同一 area
            for (slot in 0..1) {
                val seen = HashSet<String>()
                var k = i
                while (k < j) {
                    val it = items[k]
                    val text = if (slot == 0) it.huYan else it.zhuanXiang
                    if (text.contains('照') && seen.add(text)) {
                        val subj = PhotoReq.subject(text)
                        var anchor = k
                        var label = area
                        if (subj.isNotEmpty() && !area.contains(subj)) {
                            var m = -1
                            for (p in i until j) {
                                val n = items[p].name
                                if (n.isNotEmpty() && (subj.contains(n) || n.contains(subj))) { m = p; break }
                            }
                            if (m >= 0) {
                                label = if (area.isEmpty()) items[m].name else "$area-${items[m].name}"
                                anchor = m
                            }
                        }
                        if (used.contains(anchor * 2 + slot)) {
                            if (!used.contains(k * 2 + slot)) anchor = k
                            else {
                                var p = i
                                while (p < j && used.contains(p * 2 + slot)) p++
                                if (p < j) anchor = p else { k++; continue }
                            }
                        }
                        used.add(anchor * 2 + slot)
                        val rg = PhotoReq.range(text)
                        out.add(PhotoSlot(anchor, slot, text, subj, label, rg?.first ?: -1, rg?.second ?: -1))
                    }
                    k++
                }
            }
            i = j
        }
        return out
    }
}

/** 一个去重后的拍照槽位（锚定行 + 槽位类型 0=互验 1=专项验 + 要求文本/主题/水印项目名 + 红字区间） */
class PhotoSlot(
    val itemIndex: Int,
    val slotType: Int,
    val text: String,
    val subject: String,
    val label: String,
    val reqStart: Int,
    val reqEnd: Int
)

/** 拍照要求文本解析："（…照片…）"片段定位 / 去除 / 主题提取 */
object PhotoReq {
    private val REQ_RE = Regex("[（(][^（）()]*照片[^（）()]*[）)]")
    private val SUBJ_RE = Regex("拍\\s*\\d+\\s*张(.*?)(?:的)?照片")

    /** 拍照要求片段（含括号）的 [start, end) 区间，找不到返回 null */
    fun range(text: String): Pair<Int, Int>? {
        val m = REQ_RE.find(text) ?: return null
        return m.range.first to m.range.last + 1
    }

    /** 去掉拍照要求片段后的剩余文本（重复行只显示 √/是 等） */
    fun strip(text: String): String = REQ_RE.replace(text, "").trim()

    /** "（拍N张XXX的照片）"里的 XXX，去掉尾部"检修" */
    fun subject(text: String): String {
        val m = SUBJ_RE.find(text) ?: return ""
        return m.groupValues[1].removeSuffix("检修").trim()
    }
}

/**
 * 游程合并（模拟 Word 纵向合并单元格）：在同一 area 内，相邻行该列文本完全相同
 * → 视为一个合并单元格，组内仅一行显示文本，其余行该格留空（格线照常画）。
 * 若组内含拍照槽位锚定行（slotAnchors），则显示在首个锚定行（红字要求与槽位同格），
 * 其余行一律留空；组首行文本为空时整组不显示。
 * 返回布尔数组下标与 items 对齐；area 列的"组首显示"由页面自行维护，不走这里。
 */
object ColumnMerge {
    fun compute(items: List<WorkItem>, getter: (WorkItem) -> String, slotAnchors: Set<Int>?): BooleanArray {
        val show = BooleanArray(items.size)
        val n = items.size
        var i = 0
        while (i < n) {
            val area = items[i].area
            var j = i
            while (j < n && items[j].area == area) j++   // [i, j) 同一 area
            var k = i
            while (k < j) {
                var e = k
                while (e + 1 < j && getter(items[e + 1]) == getter(items[k])) e++  // 游程 [k, e]
                if (getter(items[k]).isNotEmpty()) {
                    var disp = k                          // 默认组首显示
                    if (slotAnchors != null) {
                        var p = k
                        while (p <= e && !slotAnchors.contains(p)) p++
                        if (p <= e) disp = p              // 组内有槽位锚定行则显示在锚定行
                    }
                    show[disp] = true
                }
                k = e + 1
            }
            i = j
        }
        return show
    }
}
