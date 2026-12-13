package com.workcam.maintenance.util

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * 最小 xlsx（OOXML）生成器：纯 JVM，不 import 任何 android.*，可用 java -cp 直接离线跑 main 验证。
 * 结构：单 sheet + inlineStr（无 sharedStrings）+ styles（严格 schema 顺序）+ WPS DISPIMG 单元格内嵌图片。
 *
 * 图片方案（完全仿照金标准模板）：不用标准 drawing 浮动锚定，改用 WPS etCustomData 的 cellimages：
 *  - xl/cellimages.xml（etc:cellImages，每图一个 etc:cellImage，name="ID_<32位大写HEX>"）；
 *  - xl/_rels/cellimages.xml.rels → media/imageN.jpeg；
 *  - workbook.xml.rels 加 Type="http://www.wps.cn/officeDocument/2020/cellImage" 关系；
 *  - [Content_Types] Override cellimage+xml；
 *  - sheet1 E 列 <c t="str"><f>_xlfn.DISPIMG(&quot;ID_..&quot;,1)</f><v>=DISPIMG(...)</v></c>（逐字照模板）。
 *
 * WPS 拒开根因修复（对照金标准模板逐项对齐）：
 *  1) _rels/.rels 主文档关系 Type 必须是 .../relationships/officeDocument（原误用 .../package，
 *     WPS 找不到主文档部件 → 判"文件已损坏"；openpyxl 靠 Content_Types 定位故宽容）。
 *  2) styles.xml 子元素顺序必须 fonts→fills→borders（原 borders 在 fills 前，违反 CT_StyleSheet
 *     sequence，WPS 校验判损坏）。
 *  3) 补 sheetViews、docProps(app/core)、workbook bookViews/fileVersion，对照模板补齐。
 * 样式（字体/行高/列宽/边框/对齐）全部照搬模板：宋体；标题 bold20 行高39；表头 bold10.5（默认行高）；
 * 正文 10.5 两端对齐+垂直居中 wrap；√/序号 居中；thin 黑色边框；无底纹；B=12.75 C=27.875 E=35.125。
 */
object XlsxWriter {

    /** 一行数据（对应表格第 3 行起）：序号 / 作业项目 / 作业标准 / 专项验 */
    data class Row(val seq: Int, val item: String, val standard: String, val check: String)

    /** 一张嵌入图片：sheetRow0based=所在行(0基)，pxW/pxH=原图像素尺寸（内部等比缩到 宽≤235 且 高≤300） */
    data class ImageSpec(val sheetRow0based: Int, val jpegFile: File, val pxW: Int, val pxH: Int)

    private const val MAX_IMG_W = 235
    private const val MAX_IMG_H = 300
    private const val EMU_PER_PX = 9525L

    // styles.xml cellXfs 索引（照模板 cellXfs 0..5）
    private const val S_DEFAULT = 0
    private const val S_TITLE = 1       // 模板 s=1：宋体 bold20 居中 + thin 边框
    private const val S_HEADER = 2      // 模板 s=2：宋体 bold10.5 居中 wrap + thin 边框
    private const val S_BODY = 3        // 模板 s=3：宋体 10.5 两端对齐 垂直居中 + thin 边框
    private const val S_BODY_WRAP = 4   // 模板 s=4：同上 + wrapText（作业标准列）
    private const val S_CENTER = 5      // 模板 s=5：宋体 10.5 水平/垂直居中（序号、√）

    private const val HEADER_TEXT = "序号\t作业项目\t作业标准\t专项验\t专项验照片"

    /**
     * 生成 xlsx 到 out。
     * @param title  A1:E1 合并标题
     * @param rows   数据行（从第 3 行开始，一槽一行）
     * @param images 嵌入图片（sheetRow0based 为 0 基行号，数据首行 = 2）
     */
    @JvmStatic
    fun write(out: File, title: String, rows: List<Row>, images: List<ImageSpec>) {
        out.parentFile?.mkdirs()
        // 去重：同一个图片文件只进 cellimages 一次（多个行引用同一 ID）
        val seen = LinkedHashMap<String, ImgPlaced>()
        val placed = ArrayList<ImgPlaced>()
        for (spec in images) {
            if (!spec.jpegFile.isFile || spec.pxW <= 0 || spec.pxH <= 0) continue
            val key = spec.jpegFile.absolutePath
            val existing = seen[key]
            if (existing != null) {
                placed.add(ImgPlaced(spec.sheetRow0based, existing.file,
                    existing.w, existing.h, existing.pxW, existing.pxH, existing.id))
                continue
            }
            val ratio = minOf(MAX_IMG_W.toDouble() / spec.pxW, MAX_IMG_H.toDouble() / spec.pxH, 1.0)
            val p = ImgPlaced(
                spec.sheetRow0based, spec.jpegFile,
                (spec.pxW * ratio).toInt().coerceAtLeast(1),
                (spec.pxH * ratio).toInt().coerceAtLeast(1),
                spec.pxW, spec.pxH, nextImageId()
            )
            seen[key] = p
            placed.add(p)
        }
        // 唯一图片按首次出现顺序 = imageN.jpeg = rIdN
        val unique = seen.values.toList()

        // 严格 zip 容器：本地文件头预填 crc32/压缩大小/未压缩大小，bit3=0（无 data descriptor）。
        // 条目顺序、条目名、部件内容全部与旧实现一致，只换容器写法。
        StrictZipWriter(out.outputStream().buffered()).use { z ->
            entry(z, "[Content_Types].xml", contentTypes(unique.isNotEmpty()))
            entry(z, "_rels/.rels", ROOT_RELS)
            entry(z, "docProps/app.xml", APP_XML)
            entry(z, "docProps/core.xml", CORE_XML)
            entry(z, "xl/workbook.xml", WORKBOOK_XML)
            entry(z, "xl/_rels/workbook.xml.rels", workbookRels(unique.isNotEmpty()))
            entry(z, "xl/styles.xml", STYLES_XML)
            entry(z, "xl/worksheets/sheet1.xml", sheetXml(title, rows, placed))
            if (unique.isNotEmpty()) {
                entry(z, "xl/cellimages.xml", cellImagesXml(unique))
                entry(z, "xl/_rels/cellimages.xml.rels", cellImagesRels(unique))
                unique.forEachIndexed { i, im ->
                    zipRaw(z, "xl/media/image${i + 1}.jpeg", im.file)
                }
            }
        }
    }

    private val SECURE_RANDOM = java.security.SecureRandom()

    /** "ID_" + 32 位大写 HEX（模板格式，如 ID_5C9BD8DCE43F4709917E3DF2692D272D）。 */
    private fun nextImageId(): String {
        val b = ByteArray(16)
        SECURE_RANDOM.nextBytes(b)
        return "ID_" + b.joinToString("") { "%02X".format(it) }
    }

    /** row0=所在行(0基)；w/h=显示等比尺寸(px，仅用于行高)；pxW/pxH=原图 px（cellimages ext 用）；id=DISPIMG ID。 */
    private class ImgPlaced(
        val row0: Int, val file: File,
        val w: Int, val h: Int,
        val pxW: Int, val pxH: Int,
        val id: String
    )

    private const val NS_MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val NS_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun entry(z: StrictZipWriter, name: String, xml: String) {
        z.put(name, xml.toByteArray(Charsets.UTF_8))
    }

    /** 图片原样按字节写入（绝不能当文本处理），CRC/大小由 StrictZipWriter 预填进本地头。 */
    private fun zipRaw(z: StrictZipWriter, name: String, f: File) {
        z.putFile(name, f)
    }

    private fun esc(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\n' -> append("&#10;")
                '\r' -> {}
                '\t' -> append("&#9;")
                else -> if (ch.code < 32) append("&#${ch.code};") else append(ch)
            }
        }
    }

    private fun contentTypes(hasImg: Boolean) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        append("""<Default Extension="xml" ContentType="application/xml"/>""")
        if (hasImg) {
            append("""<Default Extension="jpeg" ContentType="image/jpeg"/>""")
            // 照模板：cellimages 的 Override（ctype 逐字抄模板）
            append("""<Override PartName="/xl/cellimages.xml" ContentType="application/vnd.wps-officedocument.cellimage+xml"/>""")
        }
        append("""<Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/>""")
        append("""<Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>""")
        append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        append("""<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        append("</Types>")
    }

    /** 主文档必须用 officeDocument 类型（WPS 依此定位 workbook；用 package 会被判损坏）。 */
    private const val ROOT_RELS =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" Type="$NS_REL/officeDocument" Target="xl/workbook.xml"/>""" +
            """<Relationship Id="rId2" Type="$NS_REL/extended-properties" Target="docProps/app.xml"/>""" +
            """<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>""" +
            """</Relationships>"""

    private const val APP_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties" """ +
            """xmlns:vt="http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes">""" +
            """<Application>WPS 表格</Application><DocSecurity>0</DocSecurity><ScaleCrop>false</ScaleCrop>""" +
            """<HeadingPairs><vt:vector size="2" baseType="variant"><vt:variant><vt:lpstr>工作表</vt:lpstr></vt:variant>""" +
            """<vt:variant><vt:i4>1</vt:i4></vt:variant></vt:vector></HeadingPairs>""" +
            """<TitlesOfParts><vt:vector size="1" baseType="lpstr"><vt:lpstr>Sheet1</vt:lpstr></vt:vector></TitlesOfParts>""" +
            """</Properties>"""

    private const val CORE_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" """ +
            """xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" """ +
            """xmlns:dcmitype="http://purl.org/dc/dcmitype/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">""" +
            """<dc:title>专项验记录表</dc:title><cp:lastModifiedBy>workcam</cp:lastModifiedBy>""" +
            """<dcterms:created xsi:type="dcterms:W3CDTF">2026-01-01T00:00:00Z</dcterms:created>""" +
            """<dcterms:modified xsi:type="dcterms:W3CDTF">2026-01-01T00:00:00Z</dcterms:modified>""" +
            """</cp:coreProperties>"""

    private const val WORKBOOK_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<workbook xmlns="$NS_MAIN" xmlns:r="$NS_REL">""" +
            """<fileVersion appName="xl" lastEdited="3" lowestEdited="5" rupBuild="9302"/>""" +
            """<workbookPr/>""" +
            """<bookViews><workbookView windowWidth="27945" windowHeight="12375"/></bookViews>""" +
            """<sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets>""" +
            """<calcPr calcId="144525" fullCalcOnLoad="1"/>""" +
            """</workbook>"""

    /** workbook 关系：cellimages 的 Type/Target 逐字照抄模板（http://www.wps.cn/officeDocument/2020/cellImage）。 */
    private fun workbookRels(hasImg: Boolean) = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        append("""<Relationship Id="rId1" Type="$NS_REL/worksheet" Target="worksheets/sheet1.xml"/>""")
        append("""<Relationship Id="rId2" Type="$NS_REL/styles" Target="styles.xml"/>""")
        if (hasImg) append("""<Relationship Id="rId3" Type="http://www.wps.cn/officeDocument/2020/cellImage" Target="cellimages.xml"/>""")
        append("</Relationships>")
    }

    /**
     * styles：子元素顺序严格按 CT_StyleSheet schema：fonts→fills→borders→cellStyleXfs→cellXfs→cellStyles。
     * fonts/fills/borders/cellXfs 值照搬模板（宋体；bold20 标题 / bold10.5 表头 / 10.5 正文；
     * thin auto 黑边框；无底纹 fillId=0）。count 与子元素数严格一致。
     */
    private const val STYLES_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<styleSheet xmlns="$NS_MAIN">""" +
            """<fonts count="4">""" +
            """<font><sz val="11"/><color theme="1"/><name val="宋体"/><charset val="134"/><scheme val="minor"/></font>""" +
            """<font><b/><sz val="20"/><color theme="1"/><name val="宋体"/><charset val="134"/><scheme val="minor"/></font>""" +
            """<font><b/><sz val="10.5"/><color theme="1"/><name val="宋体"/><charset val="134"/></font>""" +
            """<font><sz val="10.5"/><color theme="1"/><name val="宋体"/><charset val="134"/></font>""" +
            """</fonts>""" +
            """<fills count="2">""" +
            """<fill><patternFill patternType="none"/></fill>""" +
            """<fill><patternFill patternType="gray125"/></fill>""" +
            """</fills>""" +
            """<borders count="2">""" +
            """<border><left/><right/><top/><bottom/><diagonal/></border>""" +
            """<border><left style="thin"><color auto="1"/></left><right style="thin"><color auto="1"/></right>""" +
            """<top style="thin"><color auto="1"/></top><bottom style="thin"><color auto="1"/></bottom><diagonal/></border>""" +
            """</borders>""" +
            """<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""" +
            """<cellXfs count="6">""" +
            """<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            """<xf numFmtId="0" fontId="1" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>""" +
            """<xf numFmtId="0" fontId="2" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>""" +
            """<xf numFmtId="0" fontId="3" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="justify" vertical="center"/></xf>""" +
            """<xf numFmtId="0" fontId="3" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="justify" vertical="center" wrapText="1"/></xf>""" +
            """<xf numFmtId="0" fontId="3" fillId="0" borderId="1" xfId="0" applyFont="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>""" +
            """</cellXfs>""" +
            """<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>""" +
            """</styleSheet>"""

    private fun cellInline(ref: String, style: Int, text: String): String =
        """<c r="$ref" s="$style" t="inlineStr"><is><t xml:space="preserve">${esc(text)}</t></is></c>"""

    private fun cellBlank(ref: String, style: Int): String = """<c r="$ref" s="$style"/>"""

    private fun sheetXml(title: String, rows: List<Row>, placed: List<ImgPlaced>): String {
        val lastRow = 2 + rows.size
        val imgRowH = HashMap<Int, Int>()   // 0基行 -> 图片显示高(px)
        for (im in placed) imgRowH[im.row0] = maxOf(imgRowH[im.row0] ?: 0, im.h)
        val byRow = HashMap<Int, ImgPlaced>()
        for (im in placed) byRow[im.row0] = im   // 同行多图时 DISPIMG 取最后一张
        return buildString(8192) {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="$NS_MAIN" xmlns:r="$NS_REL">""")
            append("""<dimension ref="A1:E$lastRow"/>""")
            append("""<sheetViews><sheetView tabSelected="1" workbookViewId="0"/></sheetViews>""")
            append("""<sheetFormatPr defaultColWidth="9" defaultRowHeight="13.5"/>""")
            // 列宽照模板：A/D 默认(9)，B=12.75 C=27.875 E=35.125
            append("""<cols>""" +
                """<col min="2" max="2" width="12.75" customWidth="1"/>""" +
                """<col min="3" max="3" width="27.875" customWidth="1"/>""" +
                """<col min="5" max="5" width="35.125" customWidth="1"/>""" +
                """</cols>""")
            append("<sheetData>")
            // 第 1 行：合并标题，行高照模板 39
            append("""<row r="1" ht="39" customHeight="1" spans="1:5" s="$S_TITLE">""")
            append(cellInline("A1", S_TITLE, title))
            for (col in 'B'..'E') append(cellBlank("$col" + "1", S_TITLE))
            append("</row>")
            // 第 2 行：表头（bold10.5 居中；customHeight ht=28，避免默认 13.5 显得挤）
            append("""<row r="2" ht="28" customHeight="1" spans="1:5">""")
            for ((i, h) in HEADER_TEXT.split("\t").withIndex()) {
                append(cellInline("ABCDE"[i] + "2", S_HEADER, h))
            }
            append("</row>")
            // 第 3 行起：数据行；有图片的行高 = 图片px高*0.75(pt)+3，其余照模板 25.5
            for ((n, row) in rows.withIndex()) {
                val r = 3 + n
                val row0 = 2 + n
                val ht = imgRowH[row0]
                if (ht != null) append("""<row r="$r" ht="${"%.2f".format(maxOf(ht * 0.75 + 3, 25.5))}" customHeight="1" spans="1:5">""")
                else append("""<row r="$r" ht="25.5" customHeight="1" spans="1:5">""")
                append(cellInline("A$r", S_CENTER, row.seq.toString()))
                append(cellInline("B$r", S_BODY, row.item))
                append(cellInline("C$r", S_BODY_WRAP, row.standard))
                append(cellInline("D$r", S_CENTER, row.check))
                val ph = byRow[row0]
                if (ph != null) append(cellDispImg("E$r", S_BODY, ph.id))
                else append(cellBlank("E$r", S_BODY))
                append("</row>")
            }
            append("</sheetData>")
            append("""<mergeCells count="1"><mergeCell ref="A1:E1"/></mergeCells>""")
            append("""<pageMargins left="0.7" right="0.7" top="0.75" bottom="0.75" header="0.3" footer="0.3"/>""")
            append("""<pageSetup paperSize="9" orientation="portrait"/>""")
            append("""<headerFooter/>""")
            // DISPIMG 方案：sheet 不再挂 drawing 关系（模板 sheet1 末尾亦无 <drawing/>）
            append("</worksheet>")
        }
    }

    /**
     * E 列 DISPIMG 单元格，逐字照模板：
     * <c r="E3" s="3" t="str"><f>_xlfn.DISPIMG(&quot;ID_..&quot;,1)</f><v>=DISPIMG(&quot;ID_..&quot;,1)</v></c>
     * 注意 <f> 内不能带前导 =（OOXML 规则），缓存值 <v> 里才带 =DISPIMG(...)，与模板一致。
     */
    private fun cellDispImg(ref: String, style: Int, id: String): String {
        val q = "&quot;"
        return """<c r="$ref" s="$style" t="str"><f>_xlfn.DISPIMG($q$id$q,1)</f><v>=DISPIMG($q$id$q,1)</v></c>"""
    }

    /** xl/cellimages.xml：根/子元素结构逐字照模板；ext 用原图 px × 9525 EMU（模板 750px→7143750）。 */
    private fun cellImagesXml(imgs: List<ImgPlaced>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<etc:cellImages xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing" """ +
            """xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" """ +
            """xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" """ +
            """xmlns:etc="http://www.wps.cn/officeDocument/2017/etCustomData">""")
        imgs.forEachIndexed { i, im ->
            val name = "专项验照片${i + 1}"
            val cx = im.pxW.toLong() * EMU_PER_PX
            val cy = im.pxH.toLong() * EMU_PER_PX
            append("<etc:cellImage><xdr:pic><xdr:nvPicPr>")
            append("""<xdr:cNvPr id="${i + 2}" name="${esc(im.id)}" descr="${esc(name)}"/><xdr:cNvPicPr/>""")
            append("</xdr:nvPicPr><xdr:blipFill>")
            append("""<a:blip r:embed="rId${i + 1}"/><a:stretch><a:fillRect/></a:stretch>""")
            append("</xdr:blipFill><xdr:spPr>")
            append("""<a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm>""")
            append("""<a:prstGeom prst="rect"><a:avLst/></a:prstGeom>""")
            append("</xdr:spPr></xdr:pic></etc:cellImage>")
        }
        append("</etc:cellImages>")
    }

    /** xl/_rels/cellimages.xml.rels：Target 相对 xl/，即 media/imageN.jpeg（照模板，不带 ../）。 */
    private fun cellImagesRels(imgs: List<ImgPlaced>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        imgs.forEachIndexed { i, _ ->
            append("""<Relationship Id="rId${i + 1}" Type="$NS_REL/image" Target="media/image${i + 1}.jpeg"/>""")
        }
        append("</Relationships>")
    }

    // ---------- 离线验证入口（java -cp ... com.workcam.maintenance.util.XlsxWriter out.xlsx img1.jpg img2.jpg） ----------

    @JvmStatic
    fun main(args: Array<String>) {
        val base = "C:\\Users\\Administrator\\AppData\\Local\\Temp\\opencode\\xlsxtest"
        val out = File(if (args.size > 0) args[0] else "$base\\sample3.xlsx")
        val img1 = File(if (args.size > 1) args[1] else "$base\\img1.jpg")
        val img2 = File(if (args.size > 2) args[2] else "$base\\img2.jpg")

        fun size(f: File): Pair<Int, Int> {
            FileInputStream(f).use { ins ->
                if (ins.read() != 0xFF || ins.read() != 0xD8) error("not jpeg: $f")
                while (true) {
                    var b = ins.read()
                    if (b < 0) break
                    if (b != 0xFF) continue
                    val m = ins.read()
                    if (m in 0xC0..0xC3 || m in 0xC5..0xC7 || m in 0xC9..0xCB || m in 0xCD..0xCF) {
                        ins.read(); ins.read()          // 跳过段长 2 字节
                        ins.read()                      // 跳过精度 P 1 字节
                        val h = (ins.read() shl 8) or ins.read()
                        val w = (ins.read() shl 8) or ins.read()
                        return w to h
                    }
                    // 跳过该 marker 段
                    val len = (ins.read() shl 8) or ins.read()
                    ins.skip((len - 2).toLong())
                }
            }
            return 0 to 0
        }

        // 样例贴近真实模板（2号移动式空压机月检，7 行）
        val rows = listOf(
            Row(1, "检查冷却液", "1.机组冷却液液位在观察窗2/3处，无渗漏\n2.油品未变质、未超期", "√"),
            Row(2, "检查安全防护罩", "1.防护罩安装牢固、完好\n2.固定螺栓无松动", "√"),
            Row(3, "压力表校验", "1.压力表读数准确、灵敏可靠\n2.表盘玻璃完好，在检定有效期内", "√"),
            Row(4, "储气罐", "1.罐体无变形、无裂纹、无严重锈蚀\n2.安全阀、排污阀动作可靠、无泄漏\n3.在定期检验有效期内", "√"),
            Row(5, "检查传动皮带", "1.皮带张紧适度、无裂纹、无老化\n2.皮带轮对中、固定牢靠", "√"),
            Row(6, "检查电气系统", "1.电缆无破损、接地可靠\n2.启动、停机按钮动作灵活有效", "√"),
            Row(7, "制动系统性能", "制动系统性能状态良好，动作可靠，无卡滞", "√")
        )
        val imgs = ArrayList<ImageSpec>()
        listOf(img1, img2).forEachIndexed { i, f ->
            if (f.isFile) {
                val (w, h) = size(f)
                imgs.add(ImageSpec(2 + i, f, w, h))   // 挂在数据行1、2（0基行2、3）
            }
        }
        write(out, "电客车/工程车/工艺设备专项验记录表（移动式空压机）", rows, imgs)
        println("WROTE ${out.absolutePath} ${out.length()} bytes, images=${imgs.size}")
    }
}

/**
 * 手写 zip 组装器（纯 JVM 标准库：java.io + java.util.zip.Deflater/CRC32），供 XlsxWriter 与 PhotosZipWriter 共用。
 *
 * 【病因，实测证据】java.util.zip.ZipOutputStream 对 DEFLATE 条目**一律**置通用位标记 bit3=1
 * （data descriptor），本地文件头里 crc32 / 压缩大小 / 未压缩大小三个字段全写 0；
 * 即便先 ZipEntry.setCrc/setSize 也一样（修复前 sample_buggy.xlsx 里 xl/media/image1.jpeg 就是设过的，
 * 其本地头仍是 bit3=1 crc=00000000 csize=0 usize=0）。宽容读端（QQ/微信/openpyxl/zipfile）从中央目录
 * 取大小 → 正常；严格读端（公司小众聊天软件）按本地头 csize 预分配 → 落盘 0 字节、打不开。
 *
 * 【本类做法】先 Deflater(nowrap=true) 压到内存得到 csize，CRC32 校验原文，然后按顺序写
 * 本地头（三字段预填、flag 只有 bit11，bit3=0）+ 压缩数据 + 中央目录 + EOCD，各字段完全一致。
 * 条目名一律 UTF-8 编码并置 flag bit11(0x0800)，中文条目名解压不乱码（不许回归）。
 * 只用 32 位字段（单条目/整包 < 4GB），照片包与 xlsx 远小于此。
 */
internal class StrictZipWriter(
    private val sink: OutputStream,
    private val level: Int = Deflater.DEFAULT_COMPRESSION
) : Closeable {

    private class Item(
        val nameBytes: ByteArray,
        val crc: Long,
        val csize: Long,
        val usize: Long,
        val offset: Long,
        val dosTime: Int,
        val dosDate: Int
    )

    private val items = ArrayList<Item>()
    private var pos = 0L
    private var closed = false

    private val flagUtf8 = 0x0800      // bit11=条目名 UTF-8；bit3 明确不置（绝不写 data descriptor）

    // ---------- 小端字段写入（同时维护偏移量） ----------
    private fun w1(v: Int) { sink.write(v and 0xFF); pos++ }
    private fun w2(v: Int) { w1(v); w1(v ushr 8) }
    private fun w4(v: Long) { w1(v.toInt()); w1((v ushr 8).toInt()); w1((v ushr 16).toInt()); w1((v ushr 24).toInt()) }
    private fun wBytes(b: ByteArray) { sink.write(b); pos += b.size }

    /** 内存中的字节（xml 部件等）作为 DEFLATE 条目写入。 */
    fun put(name: String, data: ByteArray) {
        val crc = CRC32()
        crc.update(data)
        writeEntry(name, deflateAll(data), crc.value, data.size.toLong())
    }

    /** 文件原样按字节写入（绝不能当文本处理）：两趟流式，第一趟算 CRC/大小，第二趟压缩。 */
    fun putFile(name: String, f: File) {
        val crc = CRC32()
        var usize = 0L
        FileInputStream(f).use { fin ->
            val buf = ByteArray(16384)
            while (true) {
                val n = fin.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
                usize += n
            }
        }
        val def = Deflater(level, true)
        val out = ByteArrayOutputStream(maxOf(64, minOf(usize / 2 + 64, 1L shl 24).toInt()))
        try {
            val inbuf = ByteArray(16384)
            val outbuf = ByteArray(16384)
            FileInputStream(f).use { fin ->
                while (true) {
                    val n = fin.read(inbuf)
                    if (n < 0) break
                    def.setInput(inbuf, 0, n)
                    while (!def.needsInput()) {
                        val k = def.deflate(outbuf, 0, outbuf.size, Deflater.NO_FLUSH)
                        if (k == 0) break
                        out.write(outbuf, 0, k)
                    }
                }
            }
            def.finish()
            while (!def.finished()) {
                val k = def.deflate(outbuf, 0, outbuf.size, Deflater.FULL_FLUSH)
                if (k == 0) break
                out.write(outbuf, 0, k)
            }
        } finally {
            def.end()
        }
        writeEntry(name, out.toByteArray(), crc.value, usize)
    }

    private fun deflateAll(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(maxOf(64, data.size / 4))
        val def = Deflater(level, true)
        try {
            def.setInput(data)
            def.finish()
            val buf = ByteArray(16384)
            while (!def.finished()) {
                val k = def.deflate(buf, 0, buf.size)
                if (k == 0) break
                out.write(buf, 0, k)
            }
        } finally {
            def.end()
        }
        return out.toByteArray()
    }

    private fun writeEntry(name: String, comp: ByteArray, crc: Long, usize: Long) {
        check(!closed) { "StrictZipWriter 已 close" }
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        require(nameBytes.size in 1..0xFFFF) { "条目名长度非法: $name" }
        val (dt, dd) = dosDateTime()
        val off = pos
        // 本地文件头（30 字节）：crc32 / csize / usize 预填，bit3=0
        w4(0x04034B50L)
        w2(VER); w2(flagUtf8); w2(METHOD_DEFLATE)
        w2(dt); w2(dd)
        w4(crc); w4(comp.size.toLong()); w4(usize)
        w2(nameBytes.size); w2(0)
        wBytes(nameBytes)
        wBytes(comp)
        items.add(Item(nameBytes, crc, comp.size.toLong(), usize, off, dt, dd))
    }

    /** 写中央目录 + EOCD 并 flush（幂等）。 */
    override fun close() {
        if (closed) return
        closed = true
        require(items.size <= 0xFFFF) { "条目数超过 65535" }
        val cdStart = pos
        for (e in items) {
            w4(0x02014B50L)
            w2(VER); w2(VER); w2(flagUtf8); w2(METHOD_DEFLATE)
            w2(e.dosTime); w2(e.dosDate)
            w4(e.crc); w4(e.csize); w4(e.usize)
            w2(e.nameBytes.size); w2(0); w2(0)   // 名长 / 额外字段长 / 注释长
            w2(0)                                 // 起始磁盘号
            w2(0)                                 // 内部属性
            w4(0L)                                // 外部属性
            w4(e.offset)
            wBytes(e.nameBytes)
        }
        val cdSize = pos - cdStart
        w4(0x06054B50L)
        w2(0); w2(0)
        w2(items.size); w2(items.size)
        w4(cdSize); w4(cdStart)
        w2(0)                                     // 注释长度
        sink.flush()
    }

    private fun dosDateTime(): Pair<Int, Int> {
        val c = Calendar.getInstance()
        val time = (c.get(Calendar.HOUR_OF_DAY) shl 11) or
            (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
        val date = ((c.get(Calendar.YEAR) - 1980).coerceAtLeast(0) shl 9) or
            ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
        return time to date
    }

    private companion object {
        const val METHOD_DEFLATE = 8
        const val VER = 20                       // version needed / made by = 2.0（DEFLATE）
    }
}

