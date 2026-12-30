package cn.duoshelf

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Resolve the real resource IDs against XML without starting an Android runtime in host tests. */
abstract class LocalizedTest {
    init { useLanguage("zh") }

    protected fun useLanguage(tag: String) {
        val strings = catalog(tag)
        val locale = Locale.forLanguageTag(tag)
        AppText.locale = locale
        AppText.resolve = { id, args ->
            val text = strings.getValue(names.getValue(id))
            if (args.isEmpty()) text else String.format(locale, text, *args)
        }
    }

    protected companion object {
        private val names = R.string::class.java.declaredFields.filter { it.type == Int::class.java }
            .associate { it.getInt(null) to it.name }
        private val tables = mutableMapOf<String, Map<String, String>>()
        private val unicode = Regex("""\\u([0-9a-fA-F]{4})""")

        fun catalog(tag: String): Map<String, String> = tables.getOrPut(tag) {
            val folder = if (tag == "en") "values" else "values-$tag"
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File("src/main/res/$folder/strings.xml")).getElementsByTagName("string")
            val result = mutableMapOf<String, String>()
            for (i in 0 until nodes.length) {
                val entry = nodes.item(i)
                val name = entry.attributes.getNamedItem("name").nodeValue
                val value = unicode.replace(entry.textContent) { it.groupValues[1].toInt(16).toChar().toString() }
                    .replace("\\n", "\n").replace("\\'", "'").replace("\\\"", "\"")
                check(result.put(name, value) == null) { "Duplicate $tag/$name" }
            }
            result
        }
    }
}
