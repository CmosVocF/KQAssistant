package com.workcam.maintenance.ui

import com.workcam.maintenance.data.PhotoReq
import com.workcam.maintenance.data.PhotoSlot
import com.workcam.maintenance.data.WorkCategory
import com.workcam.maintenance.data.WorkItem
import java.io.File

/**
 * 检修记录表 -> HTML（WebView 渲染，浏览器原生 rowspan 实现真合并单元格 + 垂直居中）。
 * 纯 JVM（只依赖 data 包里 WorkItem/WorkCategory/PhotoReq 纯数据类），可在桌面直接 main() 验证。
 *
 * 合并跨度（独立按列）：同一 area 内相邻行该列文本相同 **且** 本格不是 docx 新合并块起点
 * （WorkItem.ab/nb/hb/zb==0，即 vMerge continue）才算同一个合并格，块首行输出 <td rowspan=n>，
 * 其余行不输出该格。area/name/hu_yan/zhuan_xiang 四列各自独立计算，互不对齐（互验 27 行跨度可
 * 横跨多个 name 跨度）；requirement 每行独立。边界严格按 docx vMerge：两个相邻同值但分属两块
 * 的格（15.1 的 R44/R45 两个 √、4.3 开头连续斜杠块）不会被并成一块。
 * 拍照要求片段（PhotoReq.range）红字加粗；合并后全文只在一个格里显示一次，不再挖孔。
 * "/"（不适用）按 docx 载体二选一渲染：hd/zd==1 = tr2bl 边框载体 -> 只画 .slash 对角线、无文字；
 * hd/zd==0 = 字符载体 -> 只显示 "/" 文字、不画线。
 * withSlots=true（详情页）：游程组内任一 item 有去重槽位（cat.photoSlots）则该格追加
 * 40px 方框槽位 div（未拍 "+" + 红点，已拍 <img>），onclick 走 JS 桥 app.tap(index,slot)。
 */
object TableHtml {

    /** status(itemIndex) -> (huYanPhoto, zhuanXiangPhoto)，null 表示该行无状态 */
    fun build(
        cat: WorkCategory,
        withSlots: Boolean,
        status: ((Int) -> Pair<String?, String?>?)?
    ): String {
        val items = cat.items
        val n = items.size

        // 各列独立的合并块跨度：span[i]>0 表示 i 是该合并格的首行，值为 rowspan；否则该行跳过该列。
        // 切分条件 = 相邻行该列文本不同 **或** 本格在 docx 里是新合并块起点（vMerge restart/none），
        // 这样"两个相邻同值但不同块"的格（如 15.1 的 R44/R45 两个 √、4.3 的连续斜杠块）不再被并。
        val spanArea = colSpans(items, { it.area }) { it.ab == 1 }
        val spanName = colSpans(items, { it.name }) { it.nb == 1 }
        val spanHu = colSpans(items, { it.huYan }) { it.hb == 1 }
        val spanZx = colSpans(items, { it.zhuanXiang }) { it.zb == 1 }

        // 去重槽位表：itemIndex*2+slotType -> 槽位（slotType 0=互验 1=专项验）
        val slotMap = HashMap<Int, PhotoSlot>()
        if (withSlots) for (ps in cat.photoSlots) slotMap[ps.itemIndex * 2 + ps.slotType] = ps

        val sb = StringBuilder(64 * 1024)
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>")
        sb.append("table{border-collapse:collapse;table-layout:fixed;width:100%;font-family:sans-serif}")
        sb.append("td{border:1px solid #9e9e9e;padding:3px;word-break:break-all;vertical-align:middle;font-size:11px}")
        sb.append("th{border:1px solid #9e9e9e;padding:3px;word-break:break-all;")
        sb.append("position:sticky;top:0;background:#f5f5f5;font-weight:bold;font-size:13px;border-bottom:2px solid #666}")
        sb.append(".c{text-align:center}.hu{font-size:10px;text-align:center}.zx{font-size:10px;text-align:center}")
        sb.append(".req{color:#C62828;font-weight:bold}")
        // Word 原表里 "/"（不适用）有两种载体；.slash 只用于 tr2bl 对角线**边框**载体（hd/zd=1），
        // 该类 td 内不写文字；字符载体（hd/zd=0）只显示 "/" 文字，不挂 .slash。
        sb.append(".slash{background:linear-gradient(to bottom right,transparent calc(50% - 0.6px),")
        sb.append("#616161 50%,transparent calc(50% + 0.6px))}")
        if (withSlots) {
            sb.append(".slot{width:40px;height:40px;margin:2px auto;border:1px solid #999;position:relative;")
            sb.append("display:flex;align-items:center;justify-content:center;box-sizing:border-box;")
            sb.append("font-size:20px;color:#666;cursor:pointer}")
            sb.append(".slot img{width:100%;height:100%;object-fit:cover}")
            sb.append(".dot{position:absolute;top:-3px;right:-3px;width:8px;height:8px;border-radius:50%;background:#C62828}")
            sb.append("</style>")
            // 拍照回来后只更新对应槽位 div（setSlot），不整表重建（避免滚回顶部）
            sb.append("<script>function setSlot(i,t,src){var d=document.getElementById('s_'+i+'_'+t);")
            sb.append("if(d)d.innerHTML='<img src=\"'+src+'\" style=\"width:100%;height:100%;object-fit:cover\">';}")
            sb.append("</script></head><body>")
        } else {
            sb.append("</style></head><body>")
        }
        sb.append("<table><colgroup>")
        for (w in intArrayOf(14, 18, 42, 13, 13)) sb.append("<col style=\"width:$w%\">")
        sb.append("</colgroup><thead><tr>")
        for (h in arrayOf("检查位置", "维护项目", "维护内容及标准", "互验", "专项验")) sb.append("<th>$h</th>")
        sb.append("</tr></thead><tbody>")

        for (i in 0 until n) {
            val it = items[i]
            sb.append("<tr>")
            if (spanArea[i] > 0) sb.append(td("c", spanArea[i], textHtml(it.area)))
            if (spanName[i] > 0) sb.append(td("c", spanName[i], textHtml(it.name)))
            sb.append(td(null, 0, textHtml(it.requirement)))
            if (spanHu[i] > 0) {
                val inner = cellInner(it.huYan, it.hd) +
                    if (withSlots) groupSlots(slotMap, status, spanOf(spanHu, i), i, 0) else ""
                sb.append(td(clsOf(it.huYan, it.hd, "hu"), spanHu[i], inner))
            }
            if (spanZx[i] > 0) {
                val inner = cellInner(it.zhuanXiang, it.zd) +
                    if (withSlots) groupSlots(slotMap, status, spanOf(spanZx, i), i, 1) else ""
                sb.append(td(clsOf(it.zhuanXiang, it.zd, "zx"), spanZx[i], inner))
            }
            sb.append("</tr>")
        }
        sb.append("</tbody></table></body></html>")
        return sb.toString()
    }

    // ---------- 游程 ----------

    /** 求各列合并跨度；返回下标与 items 对齐的 rowspan 数组（块首=跨度长度，其余=0）。
     *  **不再按 area 分块**：docx 里每列的 vMerge 各自独立，一个合并格可以跨过 area 边界（11.2 实证），
     *  按 area 切会把一个 Word 合并格拆成两个 td（文字重复/斜杠断线）。
     *  切分条件只有两条：相邻行该列文本不同，或本格在 docx 里是新合并块起点（ab/nb/hb/zb==1）。
     *  旧作业 JSON（无这些标志，默认全 1）走"文本相同即合并"的老逻辑——见 newBlk 传入处。 */
    private fun colSpans(
        items: List<WorkItem>,
        getter: (WorkItem) -> String,
        newBlk: (WorkItem) -> Boolean
    ): IntArray {
        val span = IntArray(items.size)
        var k = 0
        while (k < items.size) {
            var e = k
            while (e + 1 < items.size && getter(items[e + 1]) == getter(items[k]) && !newBlk(items[e + 1])) e++
            span[k] = e - k + 1
            k = e + 1
        }
        return span
    }

    private fun spanOf(span: IntArray, groupStart: Int): Int = span[groupStart]

    /** 游程组 [start, start+len) 内所有去重槽位的 div（槽位 id/tap 用槽位自身锚定行号） */
    private fun groupSlots(
        slotMap: HashMap<Int, PhotoSlot>,
        status: ((Int) -> Pair<String?, String?>?)?,
        len: Int, start: Int, type: Int
    ): String {
        val sb = StringBuilder()
        for (p in start until start + len) {
            val ps = slotMap[p * 2 + type] ?: continue
            val photo = if (type == 0) status?.invoke(p)?.first else status?.invoke(p)?.second
            val idx = ps.itemIndex
            sb.append("<div class=\"slot\" id=\"s_${idx}_$type\" onclick=\"app.tap($idx,$type)\">")
            if (!photo.isNullOrEmpty())
                sb.append("<img src=\"file://${escAttr(photo)}\">")
            else
                sb.append("+<span class=\"dot\"></span>")
            sb.append("</div>")
        }
        return sb.toString()
    }

    // ---------- 单元格文本 / 转义 ----------

    private fun td(cls: String?, rowspan: Int, inner: String): String {
        val c = if (cls == null) "" else " class=\"$cls\""
        val r = if (rowspan > 1) " rowspan=\"$rowspan\"" else ""
        return "<td$c$r>$inner</td>"
    }

    /** 按 docx 合并结构（blkFlag: 1=新块起点, 0=vMerge continue）切出该列的 "/"（不适用）块，
     *  与 extract_docx2.py 的 zx_blocks 口径完全一致，用于核对 docx 与 app 两边块数/跨度。
     *  返回 Triple(块首行下标 0 基, rowspan, "diag"|"char")。 */
    private fun slashBlocks(
        items: List<WorkItem>,
        getter: (WorkItem) -> String,
        blkFlag: (WorkItem) -> Int,
        diagFlag: (WorkItem) -> Int
    ): List<Triple<Int, Int, String>> {
        val out = ArrayList<Triple<Int, Int, String>>()
        if (items.isEmpty()) return out
        var st = 0
        for (j in items.indices) {
            if (j > 0 && blkFlag(items[j]) == 0) continue
            if (j > st && isSlash(getter(items[st])))
                out += Triple(st, j - st, if (diagFlag(items[st]) == 1) "diag" else "char")
            st = j
        }
        if (isSlash(getter(items[st])))
            out += Triple(st, items.size - st, if (diagFlag(items[st]) == 1) "diag" else "char")
        return out
    }

    /** docx 里 "/"（不适用）有两种载体，提取时用 hd/zd 标志区分，渲染时严格二选一：
     *  diagFlag==1 = tr2bl 对角线**边框**载体 -> 挂 .slash 只画对角线，td 内不写任何文字；
     *  diagFlag==0 = 单元格**字符** "/" 载体 -> 只居中显示 "/" 文字，不画对角线。
     *  绝不同时出现"文字 + 对角线"。 */
    private fun isSlash(v: String): Boolean = v == "/" || v == "\\"

    private fun clsOf(v: String, diagFlag: Int, base: String): String =
        if (isSlash(v) && diagFlag == 1) "$base slash" else base

    /** 单元格内容：边框载体的斜杠格内容为空（只靠 .slash 画线），其余照常转义渲染 */
    private fun cellInner(v: String, diagFlag: Int): String =
        if (isSlash(v) && diagFlag == 1) "" else textHtml(v)

    /** 文本 -> HTML：拍照要求片段红字加粗；换行转 <br>；全部转义 */
    private fun textHtml(text: String): String {
        if (text.isEmpty()) return ""
        val segs: List<Pair<String, Boolean>> = if (!text.contains('照')) listOf(text to false)
        else PhotoReq.range(text)?.let { rg ->
            listOf(
                text.substring(0, rg.first) to false,
                text.substring(rg.first, rg.second) to true,
                text.substring(rg.second) to false
            )
        } ?: listOf(text to true)   // 含"照"但找不到括号片段：整段红（兜底）
        return segs.joinToString("") { (s, red) ->
            val e = esc(s).replace("\n", "<br>")
            if (red && s.isNotEmpty()) "<span class=\"req\">$e</span>" else e
        }
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun escAttr(s: String): String = esc(s).replace("\"", "&quot;")

    // ---------- 离线验证入口（纯 JVM，同 XlsxWriter 套路） ----------
    // java -cp "app\build\tmp\kotlin-classes\debug;<kotlin-stdlib-1.9.20.jar>" ^
    //   com.workcam.maintenance.ui.TableHtml [cat2.html cat11.html]

    @JvmStatic
    fun main(args: Array<String>) {
        val base = "C:\\Users\\Administrator\\AppData\\Local\\Temp\\opencode\\htmltest"
        val json = File("D:\\workcam\\app\\src\\main\\assets\\work_items.json")
        val cats = MiniJson.parseCategories(json.readText())
        println("categories=${cats.size}")

        val c2 = cats.first { it.workName.startsWith("2.1") && it.workName.contains("固定式架车机") }
        val c11 = cats.first { it.workName.startsWith("11.1") && it.workName.contains("起重机") }

        // 详情页（有槽位，全部未拍）
        val html2 = build(c2, true, null)
        val html11 = build(c11, true, null)

        // 断言 1：固定式架车机 "触摸屏" 合并格 rowspan="3"
        val mm = Regex("<td class=\"c\"( rowspan=\"(\\d+)\")?>触摸屏</td>").find(html2)
        println("触摸屏 cell: rowspan=${mm?.groupValues?.get(2) ?: "NONE"} (期望 3)")
        check(mm != null && mm.groupValues[2] == "3") { "触摸屏 rowspan!=3" }

        // 断言 2：主控制柜 互验列游程合并成 1 个 td，打印实际 rowspan
        val idx = c2.items.indexOfFirst { it.area == "主控制柜" }
        check(idx >= 0) { "找不到 area=主控制柜" }
        val huSpan = colSpans(c2.items, { it.huYan }) { it.hb == 1 }
        val areaRows = c2.items.indices.filter { c2.items[it].area == "主控制柜" }
        val st = areaRows.maxByOrNull { huSpan[it] }!!
        val bigLen = huSpan[st]
        val bigText = textHtml(c2.items[st].huYan)
        // 该 area 内该文本只应有 1 个游程组首（=合并成 1 个 td）；全文在整张表出现次数仅打印
        // （其它 area 里 Word 原表也重复该要求文本，属正常）
        val groupsInArea = areaRows.count { huSpan[it] > 0 && c2.items[it].huYan == c2.items[st].huYan }
        val occurrences = Regex(Regex.escape(bigText)).findAll(html2).count()
        val zxCells = Regex("<td class=\"zx\"").findAll(html2).count()
        val huCells = Regex("<td class=\"hu\"").findAll(html2).count()
        println("主控制柜互验游程: rowspan=$bigLen area行数=${areaRows.size} area内组数=$groupsInArea(期望1) 全文全表出现=$occurrences 互验td总数=$huCells 专项验td总数=$zxCells")
        check(html2.contains("<td class=\"hu\" rowspan=\"$bigLen\">")) { "主控制柜互验合并 td 不存在" }
        check(bigLen == areaRows.size && groupsInArea == 1) { "主控制柜互验未合并成 1 个 td" }

        // 断言 3：槽位数量 专项验=6、互验=1
        val slots = Regex("id=\"s_(\\d+)_(\\d)\"").findAll(html2).toList()
        val zxSlots = slots.count { it.groupValues[2] == "1" }
        val hySlots = slots.count { it.groupValues[2] == "0" }
        println("cat2 slots: 专项验=$zxSlots (期望6) 互验=$hySlots (期望1)")
        check(zxSlots == 6 && hySlots == 1) { "cat2 槽位数不符" }

        // 断言 4：起重机槽位总数 7
        val slots11 = Regex("id=\"s_\\d+_\\d\"").findAll(html11).count()
        println("cat11(${c11.simpleName}) slots=$slots11 (期望7)")
        check(slots11 == 7) { "cat11 槽位数!=7" }

        val f2 = File(if (args.size > 0) args[0] else "$base\\cat2.html")
        val f11 = File(if (args.size > 1) args[1] else "$base\\cat11.html")
        f2.parentFile?.mkdirs()
        f2.writeText(html2, Charsets.UTF_8)
        f11.writeText(html11, Charsets.UTF_8)
        println("WROTE ${f2.absolutePath} ${f2.length()} bytes; ${f11.absolutePath} ${f11.length()} bytes")

        // ---- 断言 5：15.1 受电弓动态检测系统季检 专项验列（docx 里是"√"或画斜杠，无空格）----
        val c15 = cats.first { it.workName.startsWith("15.1") }
        val zx15 = c15.items.map { it.zhuanXiang }
        val nTick = zx15.count { it == "√" }
        val nPhoto = zx15.count { it.contains("照") }
        val nSlash = zx15.count { it == "/" }
        val nBlank = zx15.count { it.isEmpty() }
        println("15.1 专项验列: 行=${zx15.size} √=$nTick 含照=$nPhoto \"/\"=$nSlash 空=$nBlank (期望 45 14 0 31 0)")
        check(zx15.size == 45 && nTick == 14 && nPhoto == 0 && nSlash == 31 && nBlank == 0) { "15.1 专项验分布不符" }
        check(c15.items.none { it.huYan.isEmpty() }) { "15.1 互验列出现空格" }

        // 15.1 docx 实测（probe3）：专项验 5 个斜杠块，rowspan=[5,3,9,7,7]；
        // 其中 item 下标 17 那块（rowspan=9）restart 格自带字符 "/" -> 文字载体，其余 4 块为 tr2bl 边框载体。
        val blk15 = slashBlocks(c15.items, { it.zhuanXiang }, { it.zb }, { it.zd })
        println("15.1 专项验斜杠块=${blk15.size} $blk15 (期望 5 个; rowspan=[5,3,9,7,7]; 载体 diag4+char1)")
        check(blk15.size == 5) { "15.1 斜杠块数!=5" }
        check(blk15.map { it.second } == listOf(5, 3, 9, 7, 7)) { "15.1 斜杠块 rowspan 不符" }
        check(blk15.count { it.third == "diag" } == 4 && blk15.count { it.third == "char" } == 1) { "15.1 斜杠载体分类不符" }
        // R44/R45（下标 43/44）是两个独立 none 格，同值 √ 也不许并成 rowspan=2
        val spanZx15 = colSpans(c15.items, { it.zhuanXiang }) { it.zb == 1 }
        check(spanZx15[43] == 1 && spanZx15[44] == 1) { "15.1 R44/R45 被错误合并" }

        val html15 = build(c15, false, null)
        val zxTdTotal = Regex("<td class=\"zx").findAll(html15).count()
        val diagTd15 = Regex("<td class=\"zx slash\"").findAll(html15).count()
        val charTd15 = Regex("<td class=\"zx\"[^>]*>/</td>").findAll(html15).count()
        // 空 inner 但不带 .slash 的专项验 td = 真正的空 td（边框载体 td 本就无文字，不算空 td）
        val blankZx15 = Regex("<td class=\"zx\"[^>]*></td>").findAll(html15).count()
        println("15.1 html: 专项验td=$zxTdTotal 对角线载体td=$diagTd15 字符载体td=$charTd15 空专项验td=$blankZx15")
        check(diagTd15 == 4 && charTd15 == 1) { "15.1 载体 td 分类渲染不符" }
        check(blankZx15 == 0) { "15.1 出现空专项验 td" }
        // 边框载体 td 内不写文字，字符载体 td 不挂 .slash —— 二者绝不共存
        check(Regex("<td class=\"zx slash\"[^>]*>[^<]+</td>").findAll(html15).none()) { "15.1 边框载体 td 内写了文字" }
        check(Regex("<td class=\"[^\"]*slash[^\"]*\">/</td>").findAll(html15).none()) { "15.1 字符载体 td 画了对角线" }
        // 斜杠行总数（按 rowspan 展开）= docx 里 \"/\" 的行数 31
        val slashRows = Regex("<td class=\"zx[^\"]*\"[^>]*>").findAll(html15)
            .filter { it.value.contains("slash") }
            .sumOf { Regex("rowspan=\"(\\d+)\"").find(it.value)?.groupValues?.get(1)?.toInt() ?: 1 } +
            Regex("<td class=\"zx\"[^>]*>/</td>").findAll(html15).sumOf { m ->
                Regex("rowspan=\"(\\d+)\"").find(m.value)?.groupValues?.get(1)?.toInt() ?: 1 }
        println("15.1 斜杠格 rowspan 展开=$slashRows (期望 $nSlash)")
        check(slashRows == nSlash) { "15.1 斜杠格 rowspan 覆盖不全" }

        val f15 = File(if (args.size > 2) args[2] else "$base\\cat15.html")
        f15.parentFile?.mkdirs()
        f15.writeText(html15, Charsets.UTF_8)
        println("WROTE ${f15.absolutePath} ${f15.length()} bytes")

        // ---- 断言 6：4.3 列车自动清洗机半年检 专项验列（docx 实测 16 块；开头 R1..R35 为
        //  (1,1)diag + (3,2)(5,5)(10,8)(18,3)(21,3)(24,12) 共 6 块 diag，绝不连成一片）----
        val c43 = cats.first { it.workName.startsWith("4.3") }
        val blk43 = slashBlocks(c43.items, { it.zhuanXiang }, { it.zb }, { it.zd })
        val head43 = blk43.take(7).map { Triple(it.first + 1, it.second, it.third) }
        println("4.3 items=${c43.items.size} 专项验斜杠块=${blk43.size} 开头7块(1基行号)=$head43")
        check(c43.items.size == 111) { "4.3 项数!=111" }
        check(blk43.size == 16) { "4.3 斜杠块数!=16" }
        check(head43.map { it.second } == listOf(1, 2, 5, 8, 3, 3, 12)) { "4.3 开头斜杠块 rowspan 不符" }
        check(head43.all { it.third == "diag" }) { "4.3 开头斜杠块载体不是 diag" }
        val html43 = build(c43, false, null)
        check(Regex("<td class=\"zx\"[^>]*></td>").findAll(html43).none()) { "4.3 出现空专项验 td" }
        val f43 = File(if (args.size > 3) args[3] else "$base\\cat43.html")
        f43.parentFile?.mkdirs()
        f43.writeText(html43, Charsets.UTF_8)
        println("WROTE ${f43.absolutePath} ${f43.length()} bytes")

        // ---- 断言 7：全库口径对齐（docx 斜杠块 vs app 渲染斜杠块；空专项验 td=0）----
        var appBlocks = 0; var appDiag = 0; var appChar = 0
        var appHuBlocks = 0; var appHuDiag = 0; var appHuChar = 0
        var emptyZxAll = 0; var emptyHuAll = 0
        var renderZx = 0; var renderHu = 0
        val splitInfo = ArrayList<String>()
        for (cat in cats) {
            val b = slashBlocks(cat.items, { it.zhuanXiang }, { it.zb }, { it.zd })
            appBlocks += b.size; appDiag += b.count { it.third == "diag" }; appChar += b.count { it.third == "char" }
            val bh = slashBlocks(cat.items, { it.huYan }, { it.hb }, { it.hd })
            appHuBlocks += bh.size; appHuDiag += bh.count { it.third == "diag" }; appHuChar += bh.count { it.third == "char" }
            emptyZxAll += cat.items.count { it.zb == 1 && it.zhuanXiang.isEmpty() }
            emptyHuAll += cat.items.count { it.hb == 1 && it.huYan.isEmpty() }
            // 渲染口径（colSpans 还会按 area 分块）必须与 docx 块口径一致，否则说明有斜杠块跨 area 被切开
            val rz = colSpans(cat.items, { it.zhuanXiang }) { it.zb == 1 }
            val rh = colSpans(cat.items, { it.huYan }) { it.hb == 1 }
            renderZx += (0 until cat.items.size).count { rz[it] > 0 && isSlash(cat.items[it].zhuanXiang) }
            renderHu += (0 until cat.items.size).count { rh[it] > 0 && isSlash(cat.items[it].huYan) }
            val rzSlash = (0 until cat.items.size).count { rz[it] > 0 && isSlash(cat.items[it].zhuanXiang) }
            val rhSlash = (0 until cat.items.size).count { rh[it] > 0 && isSlash(cat.items[it].huYan) }
            if (rzSlash != b.size || rhSlash != bh.size)
                splitInfo += "${cat.workName}: zx docx=${b.size} render=$rzSlash hu docx=${bh.size} render=$rhSlash"
        }
        println("全库专项验斜杠块: app=$appBlocks diag=$appDiag char=$appChar (docx 口径 845/844/1)")
        println("全库互验斜杠块:   app=$appHuBlocks diag=$appHuDiag char=$appHuChar (docx 口径 0)")
        println("全库新块起点空文本: 专项验=$emptyZxAll 互验=$emptyHuAll (期望 0)")
        println("全库渲染口径斜杠 td 数: 专项验=$renderZx 互验=$renderHu (应与上面的块数相等)")
        splitInfo.take(15).forEach { println("  跨 area 拆分: $it") }
        check(renderZx == appBlocks && renderHu == appHuBlocks) { "渲染口径与 docx 块口径不一致(有块跨 area 被切开)" }
        check(appBlocks == 845 && appDiag == 844 && appChar == 1) { "全库专项验斜杠块与 docx 口径不一致" }
        check(appHuBlocks == 0) { "全库互验列不应有斜杠块" }
        check(emptyZxAll == 0 && emptyHuAll == 0) { "全库存在空斜杠候选块起点" }
    }

    /** 极简 JSON 解析（仅供 main 离线验证读 assets/work_items.json，纯 JVM 无 org.json） */
    private object MiniJson {
        private lateinit var s: String
        private var p = 0

        fun parseCategories(text: String): List<WorkCategory> {
            s = text; p = 0
            val arr = arr()
            return arr.map { o ->
                @Suppress("UNCHECKED_CAST")
                val m = o as Map<String, Any?>
                val items = (m["items"] as? List<Any?>).orEmpty().map {
                    @Suppress("UNCHECKED_CAST")
                    val im = it as Map<String, Any?>
                    WorkItem(
                        seq = im["seq"] as? String ?: "",
                        area = im["area"] as? String ?: "",
                        name = im["name"] as? String ?: "",
                        requirement = im["requirement"] as? String ?: "",
                        record = im["record"] as? String ?: "",
                        worker = im["worker"] as? String ?: "",
                        huYan = im["hu_yan"] as? String ?: "",
                        zhuanXiang = im["zhuan_xiang"] as? String ?: "",
                        ab = im["ab"].asIntDef(1),
                        nb = im["nb"].asIntDef(1),
                        hb = im["hb"].asIntDef(1),
                        zb = im["zb"].asIntDef(1),
                        hd = im["hd"].asIntDef(0),
                        zd = im["zd"].asIntDef(0)
                    )
                }
                WorkCategory(
                    workName = m["work_name"] as? String ?: "",
                    equipment = m["equipment"] as? String ?: "",
                    tableIndex = 0,
                    columnsCn = (m["columns_cn"] as? List<Any?>).orEmpty().map { it as String },
                    itemCount = (m["item_count"] as? Double)?.toInt() ?: items.size,
                    items = items
                )
            }
        }

        private fun ws() { while (p < s.length && s[p].isWhitespace()) p++ }

        /** JSON 数字 -> Int；键不存在（旧 JSON）时用默认值 */
        private fun Any?.asIntDef(def: Int): Int =
            (this as? Double)?.toInt() ?: (this as? Int) ?: def

        private fun obj(): Map<String, Any?> {
            expect('{'); ws()
            val m = LinkedHashMap<String, Any?>()
            if (p < s.length && s[p] == '}') { p++; return m }
            while (true) {
                ws()
                val k = str()
                ws(); expect(':')
                m[k] = value()
                ws()
                if (s[p] == ',') { p++; continue }
                expect('}'); return m
            }
        }

        private fun arr(): List<Any?> {
            expect('['); ws()
            val list = ArrayList<Any?>()
            if (p < s.length && s[p] == ']') { p++; return list }
            while (true) {
                list.add(value()); ws()
                if (s[p] == ',') { p++; continue }
                expect(']'); return list
            }
        }

        private fun value(): Any? {
            ws()
            return when (s[p]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { p += 4; true }
                'f' -> { p += 5; false }
                'n' -> { p += 4; null }
                else -> num()
            }
        }

        private fun num(): Double {
            val st = p
            if (p < s.length && (s[p] == '-' || s[p] == '+')) p++
            while (p < s.length && (s[p].isDigit() || s[p] in ".eE+-")) p++
            return s.substring(st, p).toDouble()
        }

        private fun str(): String {
            expect('"')
            val sb = StringBuilder()
            while (s[p] != '"') {
                if (s[p] == '\\') {
                    p++
                    when (val c = s[p]) {
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        'u' -> { sb.append(s.substring(p + 1, p + 5).toInt(16).toChar()); p += 4 }
                        else -> sb.append(c)
                    }
                } else sb.append(s[p])
                p++
            }
            p++
            return sb.toString()
        }

        private fun expect(c: Char) {
            ws()
            check(s[p] == c) { "json: expect $c at $p got ${s[p]}" }
            p++
        }
    }
}
