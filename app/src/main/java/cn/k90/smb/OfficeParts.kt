package cn.k90.smb

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Only explicitly selected OOXML parts are read. No file extraction, rendering, links or macros. */
internal class OfficeParts(private val zip: ZipFile, private val valid: () -> Boolean) {
    private var remaining = 12 * MIB
    private var elements = 0

    init {
        val seen = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            require(name.length <= 2048 && seen.add(name)) { "文档有重名或无效组件" }
        }
    }

    private fun xml(path: String): String {
        if (!valid()) throw Stopped()
        val entry = zip.getEntry(path) ?: throw LocalFailure("找不到文档正文，请用其他应用打开")
        val max = minOf(remaining, 6 * MIB)
        require(entry.size in 0..max.toLong()) { "文档结构较大，超出轻量预览上限" }
        val crc = CRC32()
        val bytes = zip.getInputStream(entry).use { stream ->
            val out = ByteArrayOutputStream(entry.size.toInt())
            val buffer = ByteArray(32 * KIB)
            while (true) {
                if (!valid()) throw Stopped()
                val n = stream.read(buffer)
                if (n < 0) break
                require(n > 0 && n <= entry.size - out.size()) { "文档数据大小异常" }
                crc.update(buffer, 0, n)
                out.write(buffer, 0, n)
            }
            require(out.size().toLong() == entry.size && crc.value == entry.crc) { "文档内容校验失败" }
            out.toByteArray()
        }
        remaining -= bytes.size
        val bom = bytes.size >= 2 && (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ||
            bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())
        val text = String(bytes, if (bom) Charsets.UTF_16 else Charsets.UTF_8).removePrefix("\uFEFF")
        // Android's SAX implementation varies by API. Reject declarations in the exact character
        // stream handed to SAX, so alternate byte encodings cannot bypass the check.
        require('\u0000' !in text && "<!DOCTYPE" !in text && "<!ENTITY" !in text) {
            "文档包含不支持的 XML 声明"
        }
        return text
    }

    fun has(path: String) = zip.getEntry(path) != null

    fun parse(
        path: String,
        begin: (String, Attributes) -> Unit = { _, _ -> },
        text: (String) -> Unit = {},
        end: (String) -> Unit = {}
    ) {
        val raw = xml(path)
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
        }
        val parser = factory.newSAXParser()
        parser.parse(InputSource(StringReader(raw)), object : DefaultHandler() {
            var depth = 0
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw SAXException("拒绝外部实体")
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (!valid()) throw Stopped()
                require(++depth <= 96 && ++elements <= 450_000) { "文档结构过于复杂" }
                begin(localName, attributes)
            }
            override fun characters(ch: CharArray, start: Int, length: Int) = text(String(ch, start, length))
            override fun endElement(uri: String, localName: String, qName: String) { depth--; end(localName) }
        })
    }

    /** Relationship order is significant for both worksheets and slides. Ignore external targets. */
    fun orderedParts(folder: String, file: String, element: String, child: String): List<Pair<String, String>> {
        val targets = HashMap<String, String>()
        parse("$folder/_rels/$file.xml.rels", begin = { name, attr ->
            if (name == "Relationship" && !attr.getValue("TargetMode").equals("External", true)) {
                val id = attr.getValue("Id").orEmpty()
                val target = attr.getValue("Target").orEmpty()
                val path = if (target.startsWith('/')) target.drop(1) else "$folder/$target"
                if (id.isNotEmpty() && path.startsWith("$folder/$child/") && path.endsWith(".xml") &&
                    path.substringAfter("$folder/$child/").let { validName(it) && it.length <= 255 }) {
                    targets[id] = path
                }
            }
        })
        val result = ArrayList<Pair<String, String>>()
        parse("$folder/$file.xml", begin = { name, attr ->
            if (name == element && attr.getValue("state") !in setOf("hidden", "veryHidden")) {
                val key = (0 until attr.length).firstOrNull {
                    attr.getLocalName(it) == "id" && attr.getURI(it).endsWith("/relationships")
                }
                val path = key?.let { targets[attr.getValue(it)] }
                if (path != null && result.size < 512) result.add(attr.getValue("name").orEmpty().take(80) to path)
            }
        })
        return result
    }
}
