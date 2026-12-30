package cn.duoshelf

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.parser.Parser
import org.commonmark.renderer.NodeRenderer
import org.commonmark.renderer.html.AttributeProvider
import org.commonmark.renderer.html.HtmlNodeRendererContext
import org.commonmark.renderer.html.HtmlRenderer

/** Only the decoded text enters the parser. The reader never supplies a file or network base URL. */
internal object MarkdownPreview {
    fun supports(name: String) = CodeSyntax.language(name) == "Markdown"

    // Do not initialize a parser when listing files, or when reading another kind of document.
    private object Engine {
        val extensions = listOf(
            TablesExtension.builder().maxCells(12_000).build(),
            StrikethroughExtension.create()
        )
        // Only parse task markers here. OfflineNodes draws them as text instead of form controls.
        val parser: Parser = Parser.builder().maxOpenBlockParsers(32).maxInlineNesting(32)
            .extensions(extensions + TaskListItemsExtension.create()).build()
        val renderer: HtmlRenderer = HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true)
            .extensions(extensions).nodeRendererFactory(::OfflineNodes)
            .attributeProviderFactory {
                // Older Android WebViews cannot select a parent via :has(). Mark only task rows,
                // including tasks whose label is inside a paragraph in a loose list.
                AttributeProvider { node, tag, attrs ->
                    if (tag == "li" && node is ListItem) {
                        val first = node.firstChild
                        if (first is TaskListItemMarker || first?.firstChild is TaskListItemMarker)
                            attrs["class"] = "task-row"
                    }
                }
            }.build()
    }

    /** Null leaves the original source available even when a generated document is too complex. */
    fun page(source: String): String? {
        if (source.length > TextPreview.BYTES || source.count { it == '\n' } > 24_000) return null
        return try {
            val root = Engine.parser.parse(source)
            if (!fits(root)) null else HtmlPreview.page(STYLE + Engine.renderer.render(root) + "</main>")
        } catch (_: RuntimeException) {
            // Includes the table extension's cell budget (ragged rows can require many empty cells).
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun fits(root: Node): Boolean {
        var count = 0
        var node = root
        while (true) {
            if (++count > 32_000) return false
            val child = node.firstChild
            if (child != null) {
                node = child
                continue
            }
            while (node.next == null) node = node.parent ?: return true
            node = node.next
        }
    }

    /** Link destinations and image URLs never enter the generated HTML, even for relative paths. */
    private class OfflineNodes(private val context: HtmlNodeRendererContext) : NodeRenderer {
        private val out = context.writer
        override fun getNodeTypes(): Set<Class<out Node>> = setOf(
            Image::class.java, Link::class.java, TaskListItemMarker::class.java, FencedCodeBlock::class.java
        )

        override fun render(node: Node) {
            when (node) {
                is TaskListItemMarker -> out.raw(if (node.isChecked) """<span class="task">☑</span> """
                    else """<span class="task">☐</span> """)
                is FencedCodeBlock -> code(node)
                else -> {
                    out.raw(if (node is Image) """<span class="image">▧ """ else """<span class="link">""")
                    var child = node.firstChild
                    while (child != null) {
                        context.render(child)
                        child = child.next
                    }
                    out.raw("</span>")
                }
            }
        }

        private fun code(block: FencedCodeBlock) {
            val hint = block.info.orEmpty().take(40).takeWhile { !it.isWhitespace() }
            val language = CodeSyntax.fenceLanguage(hint)
            val text = block.literal
            out.raw("<pre><code>")
            if (language == null || text.isBlank() || text.length > 32 * KIB) out.text(text)
            else {
                val parts = CodeSyntax.highlight(text, TextPreview.pages(text), language)
                for (part in parts) {
                    var i = 0
                    for (token in part.code) {
                        out.text(part.text.substring(i, token.start))
                        out.raw("<span class=\"" + token.tone.name + "\">")
                        out.text(part.text.substring(token.start, token.end))
                        out.raw("</span>")
                        i = token.end
                    }
                    out.text(part.text.substring(i))
                }
            }
            out.raw("</code></pre>")
            out.line()
        }
    }

    private const val STYLE = """<title>Markdown</title>
<style>
:root{color-scheme:light dark;--paper:#fff;--ink:#1a3033;--dim:#51696e;--accent:#086b5b;
--panel:#f0f6f5;--rule:#d8e6e3;--violet:#77459c;--blue:#1c6098;--rust:#9c4a12}
@media(prefers-color-scheme:dark){:root{--paper:#162025;--ink:#e7f2ef;--dim:#b3c9c6;--accent:#7edfc7;
--panel:#213137;--rule:#37504e;--violet:#dab0f9;--blue:#99d1ff;--rust:#ffbc83}}
body{margin:0;background:var(--paper);color:var(--ink);font:16px/1.65 sans-serif;overflow-wrap:anywhere}
main{max-width:48rem;margin:auto;padding:1rem 1.1rem 2rem}main>:first-child{margin-top:0}
h1,h2,h3,h4,h5,h6{line-height:1.35;margin:1.2em 0 .45em}
h1{font-size:1.65em;padding-bottom:.35em;border-bottom:1px solid var(--rule)}
h2{font-size:1.28em}h3{font-size:1.14em}h4,h5,h6{font-size:1em}
p,ul,ol,pre,blockquote,table{margin:.75em 0}ul,ol{padding-left:1.48em}
li>ul,li>ol,li p{margin:.12em 0}li{margin:.18em 0}li::marker{color:var(--accent)}
.link,.task,h2,.STRING{color:var(--accent)}
li.task-row{list-style:none}.task{display:inline-block;width:1.3em;margin-left:-1.3em}
blockquote{border-left:.24em solid var(--accent);padding:.55em .85em;background:var(--panel);color:var(--dim)}
blockquote>:first-child{margin-top:0}blockquote>:last-child{margin-bottom:0}
hr{margin:1.4em 0;border:none;border-top:1px solid var(--rule)}
table{display:block;max-width:100%;overflow-x:auto;border-spacing:0;border-collapse:collapse;font-size:.94em}
th,td{border:1px solid var(--rule);padding:.38em .7em;min-width:3em;overflow-wrap:normal}
th,tr:nth-child(even){background:var(--panel)}
code,pre,.image{background:var(--panel);border-radius:.32em;padding:.1em .3em}
code{font: .9em/1.6 monospace}pre{padding:.75em .85em;white-space:pre-wrap;tab-size:4}pre code{padding:0}
.KEYWORD,.TAG{color:var(--violet)}.KEY,.CALL,.TYPE{color:var(--blue)}.NUMBER{color:var(--rust)}
.COMMENT,.image{color:var(--dim)}.link{text-decoration:underline}
</style><main>"""
}
