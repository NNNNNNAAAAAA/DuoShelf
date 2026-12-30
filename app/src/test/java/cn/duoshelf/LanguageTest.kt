package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class LanguageTest : LocalizedTest() {
    private val languages = listOf("zh", "en", "de", "es", "ru", "uk")
    private val parameter = Regex("""%([1-9]\d*)\${'$'}([sd])""")

    @Test fun pickerAndAndroidAgree() {
        val locales = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/xml/locales_config.xml")).getElementsByTagName("locale")
        assertEquals(languages, (0 until locales.length).map {
            locales.item(it).attributes.getNamedItem("android:name").nodeValue
        })
        assertEquals(listOf("") + languages, AppLanguage.entries.map { it.tag })
        assertEquals(AppLanguage.SYSTEM, AppLanguage.from(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.from("unknown"))
        assertEquals(AppLanguage.UKRAINIAN, AppLanguage.from("uk"))
        assertEquals(7, AppLanguage.entries.map { it.label() }.toSet().size)
    }

    @Test fun completeTranslationsWithMatchingParameters() {
        val english = catalog("en")
        val han = Regex("""\p{IsHan}""")
        fun tokens(text: String) = parameter.findAll(text).map { it.value }.sorted().toList()
        for (tag in languages) {
            val table = catalog(tag)
            assertEquals(tag, english.keys, table.keys)
            for ((key, text) in table) {
                val where = "$tag/$key"
                assertTrue(where, text.isNotBlank())
                if (tag != "zh") assertFalse(where, han.containsMatchIn(text))
                val original = english.getValue(key)
                assertEquals(where, tokens(original), tokens(text))
                assertEquals(where, original.contains("%%"), text.contains("%%"))
                val params = parameter.findAll(text).associate { it.groupValues[1].toInt() to it.groupValues[2] }
                if (params.isNotEmpty()) {
                    val args = Array<Any>(params.size) { i -> if (params.getValue(i + 1) == "d") 3 else "name%5" }
                    assertTrue(where, String.format(Locale.forLanguageTag(tag), text, *args).isNotBlank())
                }
            }
        }
    }

    @Test fun multiSelectionUsesCountsAndKeepsSingleFileNamesVerbatim() {
        for (tag in languages) {
            useLanguage(tag)
            val filename = "3 items %1\$s + (移动) — Тест.zip"
            for (id in listOf(R.string.compress_title, R.string.copy_question, R.string.move_question)) {
                assertTrue(tag, msg(id, filename).contains(filename))
            }
            for (id in listOf(R.string.compress_many, R.string.copy_many_question, R.string.move_many_question)) {
                for (n in listOf(2, 5, 21, 100)) {
                    val text = msg(id, n)
                    assertTrue(tag, text.contains(n.toString()))
                    if (tag != "zh") assertFalse(tag, text.contains(msg(R.string.item_count, n)))
                }
            }
        }
    }

    @Test fun repeatedSwitchesDoNotFreezeLabelsOrTranslateUserContent() {
        val filename = "移动 100% <Тест> %1\$s & niño.txt"
        val bytes = filename.toByteArray()
        val previous = TextPreview.encodings.first()
        val captions = mutableSetOf<String>()
        for (tag in languages + "zh") {
            useLanguage(tag)
            val table = catalog(tag)
            assertEquals(table["moving"], Phase.REMOVING.title)
            assertEquals(table["recent_files"], Category.RECENT.title)
            assertEquals(table["type"], Order.EXT.title)
            assertEquals(table["plain_caption"], Protocol.FTP.caption)
            assertTrue(msg(R.string.move_question, filename).contains(filename))
            assertEquals(filename, TextPreview.decode(bytes, false, previous).pages.single().text)
            assertTrue(msg(R.string.storage_used, 32).contains('%'))
            val decimal = if (tag in listOf("zh", "en")) '.' else ','
            assertEquals("1" + decimal + "50 KiB", formatSize(1536))
            assertEquals("2" + decimal + "5", speed(2.5))
            assertTrue(Plan(5).toString().contains('5'))
            assertNotNull(eta(100_000_000, 1.0))
            captions.add(msg(R.string.settings))
        }
        assertEquals(6, captions.size)
    }
}
