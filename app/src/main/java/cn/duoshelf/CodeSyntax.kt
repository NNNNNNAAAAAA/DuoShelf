package cn.duoshelf

internal enum class CodeTone { KEYWORD, TYPE, CALL, STRING, NUMBER, COMMENT, KEY, TAG }
internal data class CodeSpan(val start: Int, val end: Int, val tone: CodeTone)

/** Tokenizes the decoded prefix on a worker. No markup is executed and the source stays selectable. */
internal object CodeSyntax {
    private val languages = buildMap {
        fun add(name: String, suffixes: String) = suffixes.split(' ').forEach { put(it, name) }
        add("Kotlin", "kt kts")
        add("Java", "java")
        add("JavaScript", "js jsx mjs cjs")
        add("TypeScript", "ts tsx mts cts")
        add("Python", "py pyw pyi")
        add("C", "c h")
        add("C++", "cc cpp cxx hpp hh hxx")
        add("C#", "cs")
        add("Go", "go")
        add("Rust", "rs")
        add("Swift", "swift")
        add("Dart", "dart")
        add("Ruby", "rb")
        add("Lua", "lua")
        add("PHP", "php")
        add("Groovy", "groovy gradle")
        add("Shell", "sh bash zsh fish")
        add("PowerShell", "ps1 psm1")
        add("SQL", "sql")
        add("JSON", "json jsonc jsonl")
        add("YAML", "yaml yml")
        add("TOML", "toml")
        add("INI", "ini cfg conf properties")
        add("Markdown", "md markdown mdown mkd mkdn")
        add("HTML", "htm html xhtml vue svelte")
        add("XML", "xml svg xsl xsd plist")
        add("CSS", "css scss less")
        add("Diff", "diff patch")
    }

    // Keep MPEG transport streams on the normal player path. Source is a separate menu action.
    fun ambiguous(name: String) = name.substringAfterLast('.', "").lowercase().let {
        (it == "ts" || it == "mts") && !name.endsWith(".d.$it", ignoreCase = true)
    }

    fun language(name: String): String? = when (val key = name.lowercase()) {
        "makefile" -> "Make"
        "dockerfile" -> "Dockerfile"
        ".env", ".gitignore" -> "INI"
        else -> languages[key.substringAfterLast('.', "")]
    }

    fun fenceLanguage(hint: String): String? {
        val key = hint.lowercase()
        return languages[key] ?: languages.values.firstOrNull { it.equals(key, ignoreCase = true) }
    }

    private val keywords = ("abstract actual as async await break case catch class const constructor continue " +
        "data default defer do else enum export extends extern false final finally for from fun function if " +
        "implements import in inline instanceof interface internal is lambda let module native new null object " +
        "open operator out override package private protected public readonly record return sealed static struct " +
        "super suspend switch synchronized this throw throws true try type typeof val var virtual void when while " +
        "with yield and assert def del elif except global not or pass raise self True False None " +
        "using namespace include template typedef union unsigned signed auto sizeof volatile constexpr " +
        "fn impl match mod mut pub ref trait use where func go range select chan map nil end then local " +
        "elseif echo fi done esac readonly set unset param foreach BEGIN END").split(' ').toSet()
    private val sql = ("select distinct insert delete update create alter drop table view index values from into " +
        "join left inner outer full right cross on where exists like between in is not null as and or case when " +
        "then else end group by order having asc desc limit offset union all set primary key foreign references " +
        "begin transaction commit rollback true false with recursive returning").split(' ').toSet()
    private val hashComments = setOf("Python", "Shell", "PowerShell", "Ruby", "PHP", "YAML", "TOML", "INI", "Make", "Dockerfile")
    private val configs = setOf("JSON", "YAML", "INI", "TOML", "CSS")
    private val noSlashes = hashComments + setOf("SQL", "Lua", "CSS")
    private val triples = setOf("Kotlin", "Java", "Python", "Dart", "Groovy", "Swift", "TOML")

    /** One scan before pagination keeps multi-line strings and comments intact across page breaks. */
    fun highlight(text: String, pages: List<PreviewPage>, language: String): List<PreviewPage> {
        if (text.isBlank()) return pages
        val spans = Array(pages.size) { ArrayList<CodeSpan>() }
        var page = 0
        var offset = 0
        fun emit(start: Int, end: Int, tone: CodeTone) {
            var i = start
            while (i < end && page < pages.size) {
                val limit = offset + pages[page].text.length
                if (i >= limit) { offset = limit; page++; continue }
                val stop = minOf(end, limit)
                // Bound Android span layout work on minified or adversarial inputs.
                if (spans[page].size < 1200) spans[page].add(CodeSpan(i - offset, stop - offset, tone))
                i = stop
            }
        }
        Scanner(text, language, ::emit).scan()
        return pages.mapIndexed { i, part -> part.copy(code = spans[i]) }
    }

    private class Scanner(val text: String, val lang: String, val emit: (Int, Int, CodeTone) -> Unit) {
        private var i = 0
        private val size = text.length
        private fun at(p: Int) = text.getOrNull(p) ?: '\u0000'
        private fun until(token: String, from: Int): Int {
            val end = text.indexOf(token, from)
            return if (end < 0) size else end + token.length
        }
        private fun eol() = text.indexOf('\n', i).let { if (it < 0) size else it }
        private fun nonSpace(from: Int): Char {
            var j = from
            while (j < size && (text[j] == ' ' || text[j] == '\t')) j++
            return at(j)
        }
        private fun emitTo(end: Int, tone: CodeTone) { emit(i, end, tone); i = end }
        private fun quoted(quote: Char, markup: Boolean = false) {
            val triple = lang in triples && at(i + 1) == quote && at(i + 2) == quote
            val multi = triple || quote == '`' || markup || lang == "SQL" || lang == "Shell"
            var j = i + if (triple) 3 else 1
            while (j < size) {
                val c = text[j++]
                if (c == '\n' && !multi) break
                if (c == '\\' && !markup && j < size) { j++; continue }
                if (c != quote) continue
                if (triple) {
                    if (at(j) != quote || at(j + 1) != quote) continue
                    j += 2
                }
                break
            }
            emitTo(j, if (lang in configs && nonSpace(j) in ":=") CodeTone.KEY else CodeTone.STRING)
        }

        /** Inline styles and scripts use the existing lexers. Their '<' operators are not tags. */
        private fun embedded(tag: String) {
            val start = i
            var end = start
            val closing = "</" + tag
            while (true) {
                end = text.indexOf(closing, end, ignoreCase = true)
                if (end < 0) { end = size; break }
                val next = at(end + closing.length)
                if (next == '>' || next == '/' || next.isWhitespace()) break
                end += closing.length
            }
            if (start < end) {
                val language = if (tag == "style") "CSS" else "JavaScript"
                Scanner(text.substring(start, end), language) { from, to, tone ->
                    emit(start + from, start + to, tone)
                }.scan()
            }
            i = end
        }

        private fun markup() {
            var inTag = false
            var name = false
            var rawTag: String? = null
            while (i < size) {
                val c = text[i]
                when {
                    text.startsWith("<!--", i) -> emitTo(until("-->", i + 4), CodeTone.COMMENT)
                    text.startsWith("<![CDATA[", i) -> emitTo(until("]]>", i + 9), CodeTone.STRING)
                    c == '<' -> {
                        inTag = true
                        name = true
                        rawTag = null
                        i++
                    }
                    c == '>' -> {
                        inTag = false
                        i++
                        if (at(i - 2) != '/') rawTag?.let { embedded(it) }
                        rawTag = null
                    }
                    !inTag -> i++
                    c == '"' || c == '\'' -> quoted(c, true)
                    c.isLetter() || c == '_' -> {
                        var j = i + 1
                        while (at(j).isLetterOrDigit() || at(j) in "_-:.") j++
                        if (name && lang == "HTML" && at(i - 1) == '<' && j - i in 5..6) {
                            rawTag = text.substring(i, j).lowercase().takeIf { it == "style" || it == "script" }
                        }
                        emitTo(j, if (name) CodeTone.TAG else CodeTone.KEY)
                        name = false
                    }
                    else -> i++
                }
            }
        }

        private fun word() {
            var j = i + 1
            while (at(j).isLetterOrDigit() || at(j) == '_' ||
                (lang in configs && at(j) in ".-")) j++
            val word = text.substring(i, j)
            val tone = when {
                lang in configs && nonSpace(j) in ":=" -> CodeTone.KEY
                lang == "SQL" && word.lowercase() in sql -> CodeTone.KEYWORD
                lang != "SQL" && word in keywords -> CodeTone.KEYWORD
                nonSpace(j) == '(' -> CodeTone.CALL
                word[0].isUpperCase() && lang !in configs -> CodeTone.TYPE
                else -> null
            }
            if (tone == null) i = j else emitTo(j, tone)
        }

        private fun number() {
            var j = i + 1
            if (text[i] == '0' && at(j) in "xXbBoO") {
                j++
                while (at(j) in "0123456789abcdefABCDEF_") j++
            } else {
                while (at(j) in "0123456789_") j++
                if (at(j) == '.' && at(j + 1).isDigit()) {
                    j++
                    while (at(j).isDigit()) j++
                }
                if (at(j) in "eE" && (at(j + 1).isDigit() || at(j + 1) in "+-")) {
                    j++
                    if (at(j) in "+-") j++
                    while (at(j).isDigit()) j++
                }
            }
            emitTo(j, CodeTone.NUMBER)
        }

        // A separate linear scan keeps source highlighting available if rendering hits its limits.
        private fun markdown() {
            var fence = '\u0000'
            var width = 0
            while (i < size) {
                val end = eol()
                while (i < end && at(i).isWhitespace()) i++
                val c = at(i)
                var run = i
                if (c == '~' || c == '`') while (run < end && at(run) == c) run++
                when {
                    fence != '\u0000' -> {
                        if (c == fence && run - i >= width && nonSpace(run) in "\n\u0000") {
                            fence = '\u0000'
                            emitTo(end, CodeTone.TAG)
                        } else emitTo(end, CodeTone.STRING)
                    }
                    run - i >= 3 -> {
                        fence = c
                        width = run - i
                        emitTo(end, CodeTone.TAG)
                    }
                    c == '#' -> emitTo(end, CodeTone.KEYWORD)
                    c == '>' -> emitTo(end, CodeTone.COMMENT)
                    else -> {
                        if (c in "-+*" && at(i + 1).isWhitespace()) emitTo(i + 1, CodeTone.KEY)
                        while (i < end) when (at(i)) {
                            '\\' -> i = minOf(i + 2, end)
                            '`' -> {
                                var stop = i + 1
                                while (stop < end && at(stop) != '`') stop++
                                emitTo(minOf(stop + 1, end), CodeTone.STRING)
                            }
                            '*', '~', '_', '|' -> emitTo(i + 1, CodeTone.KEYWORD)
                            '[', ']', '(', ')' -> emitTo(i + 1, CodeTone.CALL)
                            else -> i++
                        }
                    }
                }
                i = end + 1
            }
        }

        fun scan() {
            if (lang == "Markdown") return markdown()
            if (lang == "HTML" || lang == "XML") return markup()
            val slash = lang !in noSlashes || lang == "PHP"
            val hash = lang in hashComments
            val dash = lang == "SQL" || lang == "Lua"
            while (i < size) {
                val c = text[i]
                val next = at(i + 1)
                when {
                    c.isWhitespace() -> i++
                    lang == "Diff" -> emitTo(eol(), when (c) {
                        '+' -> CodeTone.STRING
                        '-' -> CodeTone.TAG
                        '@' -> CodeTone.KEY
                        else -> CodeTone.COMMENT
                    })
                    lang == "Lua" && text.startsWith("--[[", i) -> emitTo(until("]]", i + 4), CodeTone.COMMENT)
                    (hash && c == '#') || (dash && c == '-' && next == '-') ||
                        (slash && c == '/' && next == '/') || (lang == "INI" && c == ';') ->
                        emitTo(eol(), CodeTone.COMMENT)
                    (slash || lang == "CSS" || lang == "SQL") && c == '/' && next == '*' ->
                        emitTo(until("*/", i + 2), CodeTone.COMMENT)
                    c == '"' || c == '\'' || c == '`' -> quoted(c)
                    c.isLetter() || c == '_' -> word()
                    c.isDigit() -> number()
                    else -> i++
                }
            }
        }
    }
}
