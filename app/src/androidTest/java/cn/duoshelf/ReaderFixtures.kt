package cn.duoshelf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Small original fixtures generated inside the QA package. No real documents, fonts or server data. */
internal object ReaderFixtures {
    private fun Canvas.landscape(w: Float, h: Float) {
        save()
        scale(w / 640f, h / 240f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun color(s: String) { paint.color = Color.parseColor(s) }
        color("#F5DFC1")
        drawRect(0f,0f,640f,240f,paint)
        color("#F5A460")
        drawCircle(452f,97f,52f,paint)
        fun hill(tone: String, vararg points: Int) {
            val p = Path()
            p.moveTo(0f, 240f)
            for (i in points.indices step 2) p.lineTo(points[i].toFloat(),points[i+1].toFloat())
            p.lineTo(640f,240f)
            p.close()
            color(tone)
            drawPath(p, paint)
        }
        hill("#8DB5A9",0,100,110,25,245,112,330,51,473,140,640,40)
        hill("#428F89",0,80,80,60,205,126,256,98,392,144,554,87,640,118)
        color("#79BFB5")
        drawRect(0f,148f,640f,240f,paint)
        color("#FFE7AF")
        for (i in 0..7) {
            val dx = 40 - i * 4f
            drawRect(452f-dx,155f+i*10,452f+dx,158f+i*10,paint)
        }
        hill("#174F50",0,108,136,157,249,205,360,240,640,240)
        restore()
    }

    fun pdf(): ByteArray {
        val out = ByteArrayOutputStream()
        val document = PdfDocument()
        try {
            for (i in 1..3) {
                val w = if (i == 2) 660 else 420
                val h = if (i == 2) 420 else 620
                val page = document.startPage(PdfDocument.PageInfo.Builder(w, h, i).create())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                val c = page.canvas
                c.drawColor(Color.WHITE)
                fun line(text: String, x: Int, y: Int, size: Float, color: String, bold: Boolean = false) {
                    paint.textSize = size
                    paint.color = Color.parseColor(color)
                    paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    c.drawText(text, x.toFloat(), y.toFloat(), paint)
                }
                line("湖岸手册    /    周末步行路线", 28, 38, 12f, "#24726B", true)
                line(listOf("沿着湖岸，走进山色", "从北岸到观景台", "返程前的准备")[i-1],
                    28, 83, 27f, "#193C3E", true)
                c.save()
                c.translate(28f, 107f)
                c.landscape(w - 56f, if (i == 2) 180f else 155f)
                c.restore()
                if (i == 2) line("西门入口      ·      木栈道      ·      水鸟观察点      ·      山顶观景台",28,333,15f,"#193C3E")
                else {
                    val rows = if (i == 1) listOf("09:00" to "在湖岸入口集合", "10:20" to "沿着木栈道向北走",
                        "11:30" to "到观景台休息", "12:00" to "回到湖边野餐")
                    else listOf("01" to "整理背包", "02" to "收好随身物品", "03" to "回收垃圾", "04" to "确认返程时间")
                    line(if (i == 1) "行程安排" else "随行清单",28,312,18f,"#193C3E",true)
                    for ((j, pair) in rows.withIndex()) {
                        val y = 357 + j * 48
                        line(pair.first,28,y,14f,"#24726B",true)
                        line(pair.second,114,y,15f,"#193C3E")
                        paint.color = Color.parseColor("#D7E5E3")
                        c.drawLine(28f,y+14f,w-28f,y+14f,paint)
                    }
                }
                line("双栖文件    /    阅读示例",28,h-23,11f,"#55706B")
                line("0$i",w-48,h-23,11f,"#24726B",true)
                document.finishPage(page)
            }
            document.writeTo(out)
        } finally { document.close() }
        return out.toByteArray()
    }

    private fun landscapePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(960, 360, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).landscape(960f,360f)
        val image = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, image)
        bitmap.recycle()
        return image.toByteArray()
    }

    /** Two small uncompressed editions with the same original book and embedded artwork. */
    fun kindle(kf8: Boolean, locked: Boolean = false): ByteArray {
        val image = if (kf8) """src="kindle:embed:0001?mime=image/png"""" else "recindex=00001"
        val boundary = if (kf8) "</body></html><html><body>" else "<mbp:pagebreak/>"
        val content = """<html><head><title>测试</title></head><body>
            <h1>湖岸晨光</h1><img $image alt="湖畔晨光"/>
            <p>天刚亮，湖面上还浮着一层薄雾。</p>
            <p>船靠在木桩旁，水轻轻拍着船舷。对岸的山从灰蓝色慢慢变成了青色。</p>
            <p>我们沿着湖边向北走。木栈道上没有别人，只有一只白鹭在浅水里找鱼。</p>
            $boundary<h1>雨后的栈道</h1><p>午后的阵雨停了。</p><p>木栈道上留下了深深浅浅的水印。</p>
            </body></html>""".toByteArray()
        val title = "湖边散记".toByteArray()
        // Include the UTF-8 overlap marker and, when needed, a separate alignment record.
        val textRecords = mutableListOf(content + byteArrayOf(0))
        val padding = (4 - textRecords.first().size % 4) % 4
        if (padding != 0) textRecords.add(ByteArray(padding))
        val header = ByteBuffer.allocate(280 + title.size).apply {
            putShort(0, 1)
            putInt(4, content.size)
            putShort(8, textRecords.size.toShort())
            putShort(10, 4096)
            if (locked) putShort(12, 2)
            position(16)
            put("MOBI".toByteArray())
            putInt(20, 264)
            putInt(28, 65001)
            putInt(36, if (kf8) 8 else 6)
            putInt(84, 280)
            putInt(88, title.size)
            putInt(108, 1 + textRecords.size)
            putShort(242, 1)
            position(280)
            put(title)
        }.array()
        val records = listOf(header) + textRecords + listOf(landscapePng())
        val start = 80 + records.size * 8
        return ByteBuffer.allocate(start + records.sumOf { it.size }).apply {
            position(60)
            put("BOOKMOBI".toByteArray())
            putShort(76, records.size.toShort())
            position(start)
            records.forEachIndexed { index, bytes ->
                putInt(78 + index * 8, position())
                put(bytes)
            }
        }.array()
    }

    const val markdown = """# 清晨骑行

在湖边看见了 **白鹭** 和芦苇。

> 春天的第一段旅程

| 站名 | 距离 |
| :--- | ---: |
| 绿道 | 6 km |

- [x] 下载地图
- [ ] 带水

~~~kotlin
val distance = 6
~~~
"""

    fun webpage(): String {
        val image = android.util.Base64.encodeToString(landscapePng(), android.util.Base64.NO_WRAP)
        return """
            <!doctype html>
            <html lang="zh"><head>
            <meta charset="utf-8">
            <title>DuoShelf-HTML-111</title>
            <style>
              body { margin: 0; color: #173c40; font: 16px/1.7 sans-serif; }
              main { max-width: 720px; margin: auto; padding: 6%; }
              small { color:#237b71; font-size: 13px; letter-spacing: 2px; }
              h1 { margin: 8px 0; font-size: 32px; }
              img { width:100%; border-radius: 12px; }
              section { padding: 8px 0; min-height: 120vh; }
            </style>
            <script>document.title = 'Scripts must be disabled'</script>
            </head><body><main>
            <small>自然观察　/　01</small>
            <h1>湖岸漫步</h1>
            <p>清晨，白鹭飞过湖心小岛。</p>
            <img alt="远山与湖面" src="data:image/png;base64,$image">
            <section>沿栈道往南，风轻轻吹开了芦苇。</section>
            <p>黄昏时分，湖面恢复了平静。</p>
            </main></body></html>
        """.trimIndent()
    }

    val code = """
        package demo

        // Collect the names of nearby lakes.
        data class Lake(val name: String, val area: Int)

        fun main() {
            val lakes = listOf(
                Lake("青海湖", 4625),
                Lake("洱海", 252),
                Lake("西湖", 6)
            )

            for (lake in lakes) {
                if (lake.area > 100) {
                    println(lake.name)
                }
            }
        }
    """.trimIndent()

    fun ledger(): ByteArray {
        val totals = legacySheet {
            record(0x204) { cell(0, 0); unicode("线路") }
            record(0x204) { cell(0, 1); unicode("日期") }
            record(0x204) { cell(0, 2); unicode("合计") }
            record(0x204) { cell(1, 0); unicode("湖岸") }
            record(0x203) { cell(1, 1, 1); double(46044.0) }
            record(6) { cell(1, 2); double(380.25); write(ByteArray(8)) }
        }
        val other = legacySheet { record(0x204) { cell(0, 0); unicode("山顶") } }
        return legacyContainer("Workbook" to legacyWorkbook(
            "路线预算" to totals, "hidden" to other, "第二天" to other
        ) {
            for (format in listOf(0, 14)) record(0xe0) { short(0); short(format); write(ByteArray(16)) }
        })
    }

    fun epub(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun part(path: String, bytes: ByteArray, stored: Boolean = false) {
                zip.putNextEntry(ZipEntry(path).apply {
                    if (stored) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().also { it.update(bytes) }.value
                    }
                })
                zip.write(bytes)
                zip.closeEntry()
            }
            part("mimetype", "application/epub+zip".toByteArray(), true)
            part("META-INF/container.xml", """<container version="1.0"
                xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>
                <rootfile full-path="Book/volume.opf" media-type="application/oebps-package+xml"/>
                </rootfiles></container>""".toByteArray())
            part("Book/volume.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>湖边散记</dc:title><dc:language>zh</dc:language><dc:creator>双栖文件</dc:creator>
                <dc:identifier id="id">urn:example:lakeside</dc:identifier>
                <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta></metadata>
                <manifest>
                <item id="nav" href="toc.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="pic" href="art/lake.png" media-type="image/png"/>
                <item id="a" href="text/after.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="text/morning.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="b"/><itemref idref="a"/></spine></package>""".toByteArray())
            fun html(path: String, body: String) = part("Book/$path.xhtml", ("""<!DOCTYPE html>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="zh">
                <head><title>湖边散记</title></head><body>""" + body + "</body></html>").toByteArray())
            html("toc", """<nav epub:type="toc"><ol><li><a href="text/morning.xhtml">湖岸晨光</a></li>
                <li><a href="text/after.xhtml">雨后的栈道</a></li></ol></nav>""")
            html("text/morning", """<img src="../art/lake.png" alt="湖畔晨光"/>
                <p>天刚亮，湖面上还浮着一层薄雾。</p>
                <p>船靠在木桩旁，水轻轻拍着船舷。对岸的山从灰蓝色慢慢变成了青色。</p>
                <p>我们沿着湖边向北走。木栈道上没有别人，只有一只白鹭在浅水里找鱼。</p>""")
            html("text/after", "<p>午后的阵雨停了。</p><p>木栈道上留下了深深浅浅的水印。</p>")
            part("Book/art/lake.png", landscapePng())
        }
        return out.toByteArray()
    }
}
