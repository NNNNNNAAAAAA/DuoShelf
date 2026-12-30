package cn.duoshelf

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/** Shared limits for OOXML and EPUB. Resolution is strictly within the current ZIP. */
internal open class DocumentParts(
    private val zip: ZipFile, private val valid: () -> Boolean,
    private val epub: Boolean = false,
    alreadyChecked: Boolean = false
) {
    private var remaining = 12 * MIB
    private var elements = 0

    init { if (!alreadyChecked) checkNames() }

    private fun checkNames() {
        val seen = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            if (!valid()) throw Stopped()
            val name = entries.nextElement().name
            require(name.length <= 2048 && seen.add(name)) { msg(R.string.document_invalid_parts) }
        }
    }

    fun bytes(path: String, limit: Int): ByteArray {
        if (!valid()) throw Stopped()
        val entry = zip.getEntry(path) ?: throw LocalFailure(msg(R.string.document_missing_body))
        val max = minOf(remaining, limit)
        require(entry.size in 0..max.toLong()) { msg(R.string.document_too_large) }
        val crc = CRC32()
        val bytes = ByteArray(entry.size.toInt())
        zip.getInputStream(entry).use { stream ->
            var offset = 0
            while (offset < bytes.size) {
                if (!valid()) throw Stopped()
                val n = stream.read(bytes, offset, minOf(32 * KIB, bytes.size - offset))
                require(n > 0) { msg(R.string.document_bad_size) }
                crc.update(bytes, offset, n)
                offset += n
            }
            require(stream.read() == -1 && crc.value == entry.crc) { msg(R.string.document_corrupt) }
        }
        remaining -= bytes.size
        return bytes
    }

    private fun xml(path: String): String {
        val bytes = bytes(path, if (epub) 2 * MIB else 6 * MIB)
        val bom = bytes.size >= 2 && (bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ||
            bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())
        var text = String(bytes, if (bom) Charsets.UTF_16 else Charsets.UTF_8).removePrefix("\uFEFF")
        if (epub) text = normalizeEpubXml(text)
        // Android's SAX implementation varies by API. Reject declarations in the exact character
        // stream handed to SAX, so alternate byte encodings cannot bypass the check.
        require('\u0000' !in text && "<!DOCTYPE" !in text && "<!ENTITY" !in text) {
            msg(R.string.document_xml)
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
                throw SAXException(msg(R.string.external_entities))
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (!valid()) throw Stopped()
                require(++depth <= 96 && ++elements <= 450_000) { msg(R.string.document_complex) }
                begin(localName, attributes)
            }
            override fun characters(ch: CharArray, start: Int, length: Int) = text(String(ch, start, length))
            override fun endElement(uri: String, localName: String, qName: String) { depth--; end(localName) }
        })
    }
}
