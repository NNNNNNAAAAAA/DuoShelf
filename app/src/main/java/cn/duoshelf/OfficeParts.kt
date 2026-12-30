package cn.duoshelf

import java.util.zip.ZipFile

/** Only explicitly selected OOXML parts are read. No file extraction, rendering, links or macros. */
internal class OfficeParts(zip: ZipFile, valid: () -> Boolean) : DocumentParts(zip, valid) {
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
