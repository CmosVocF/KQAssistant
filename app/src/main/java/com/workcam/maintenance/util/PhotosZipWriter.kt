package com.workcam.maintenance.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 把若干 jpeg 照片按指定 zip 内路径打成一个压缩包。
 *
 * 纯 JVM 实现（只用 java.io / java.util.zip），不依赖 Android，可离线 main() 验证。
 * 容器写法用 XlsxWriter.kt 里的 StrictZipWriter（手写 zip 组装），不用 java.util.zip.ZipOutputStream：
 * ZipOutputStream 对 DEFLATE 条目一律置通用位标记 bit3=1（data descriptor），本地文件头里
 * crc32/压缩大小/未压缩大小三个字段全写 0（实测证据见 XlsxWriter.kt 注释）。宽容读端从中央目录取大小，
 * 严格读端按本地头预分配 → 收到 0 字节文件打不开（公司小众聊天软件即如此）。
 * StrictZipWriter 本地头预填三字段、bit3=0，条目名仍按 UTF-8 编码并置 flag bit11，解压端不乱码。
 * 条目名里只用 '/' 作分隔，且由调用方保证已清洗（防路径注入）。
 * 顶层文件夹（如 "互验/"、"专项验/"）由条目路径前缀隐含，某类别没有照片时该文件夹自然不出现。
 */
object PhotosZipWriter {

    /** zipPath：zip 内相对路径，用 '/' 分隔，例 "互验/002_钢丝绳.jpg"；src：本地 jpeg 文件 */
    data class Entry(val zipPath: String, val src: File)

    /** 写出 zip（覆盖已存在文件）。src 不存在/不是文件则跳过该条目。 */
    @JvmStatic
    fun write(out: File, entries: List<Entry>) {
        out.parentFile?.mkdirs()
        StrictZipWriter(FileOutputStream(out).buffered()).use { z ->
            val used = HashSet<String>()
            for (e in entries) {
                val src = e.src
                if (!src.isFile) continue
                val name = normalize(e.zipPath) ?: continue
                val unique = if (used.add(name)) name else dedupe(name, used)
                z.putFile(unique, src)
            }
        }
    }

    /** 只接受相对路径、'/' 分隔、不含 ".." 的条目名；非法返回 null */
    private fun normalize(zipPath: String): String? {
        val p = zipPath.replace('\\', '/').trimStart('/')
        if (p.isEmpty() || p.endsWith("/")) return null
        if (p.contains("..")) return null
        if (p.any { c -> c == ':' || c.code < 0x20 }) return null
        return p
    }

    /** 同名冲突时在扩展名前追加 _2/_3…，保证 zip 条目唯一（ZipEntry 重名会抛异常） */
    private fun dedupe(name: String, used: HashSet<String>): String {
        val dot = name.lastIndexOf('.')
        val slash = name.lastIndexOf('/')
        val base = if (dot > slash) name.substring(0, dot) else name
        val ext = if (dot > slash) name.substring(dot) else ""
        var n = 2
        while (true) {
            val cand = "${base}_$n$ext"
            if (used.add(cand)) return cand
            n++
        }
    }

    /** 离线验证入口：java -cp <classesdir>:<kotlin-stdlib> com.workcam.maintenance.util.PhotosZipWriter [输出zip] */
    @JvmStatic
    fun main(args: Array<String>) {
        val out = File(args.getOrNull(0)
            ?: "C:\\Users\\Administrator\\AppData\\Local\\Temp\\opencode\\ziptest\\sample.zip")
        val tmp = File(out.parentFile, "srcsamples").apply { mkdirs() }

        fun jpeg(file: File, seed: Int): File {
            val bytes = ByteArray(600 + seed * 137)
            bytes[0] = 0xFF.toByte(); bytes[1] = 0xD8.toByte()   // jpeg SOI
            for (i in 2 until bytes.size) bytes[i] = ((i * 31 + seed) and 0x7F).toByte()
            file.writeBytes(bytes)
            return file
        }

        val a = jpeg(File(tmp, "a.jpg"), 1)
        val b2 = jpeg(File(tmp, "b.jpg"), 2)
        val c3 = jpeg(File(tmp, "c.jpg"), 3)
        write(out, listOf(
            Entry("互验/002_钢丝绳.jpg", a),
            Entry("互验/005_制动器检查.jpg", b2),
            Entry("专项验/001_主梁焊缝裂纹.jpg", c3)
        ))
        println("written: ${out.absolutePath} entries=3")
    }
}
