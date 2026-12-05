package io.mszymanski.orknux.server.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** One link a message carries: its number in the text, the words it was on, and its address exactly as written. */
data class MailLink(val n: Int, val text: String, val url: String)

/** A message's text as a model reads it, and the links in it. */
data class ReadableMail(val text: String, val links: List<MailLink>)

/**
 * A mail's body as text a model can read, with its links numbered.
 *
 * Mail is HTML more often than not, and HTML read as text is markup with words
 * in it. So the HTML part, where there is one, is walked with jsoup - the
 * library the feeds page already reads with - into lines: a paragraph, a row,
 * a list item each start one, and `<br>` is a break. Each link keeps its words
 * in the text, marked `[n]`, and is listed under that number with its address.
 *
 * **The address is the one written in the mail, never resolved.** Mail is
 * thick with tracking redirects, and following one to find where it lands is a
 * request to the sender's tracker on the reader's behalf - which is the
 * person's to decide by opening the link, not this reader's to do in passing.
 */
object MailText {

    /** The plain part where there is no HTML; the HTML, read, where there is. */
    fun readable(text: String?, html: String?): ReadableMail =
        if (!html.isNullOrBlank()) fromHtml(html) else fromText(text.orEmpty())

    /** A line or so of a message, for a listing. */
    fun snippet(text: String?, html: String?, most: Int): String {
        val flat = if (!html.isNullOrBlank() && text.isNullOrBlank()) {
            Jsoup.parse(html).apply { select("style, script, head, title").remove() }.text()
        } else {
            text.orEmpty()
        }
        val one = flat.replace(Regex("\\s+"), " ").trim()
        return if (one.length <= most) one else one.take(most).trimEnd() + "…"
    }

    private fun fromHtml(html: String): ReadableMail {
        val document = Jsoup.parse(html)
        document.select("style, script, head, title, noscript").remove()
        val links = Numbered()
        val out = StringBuilder()
        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                when {
                    node is TextNode -> out.append(node.text())
                    node is Element && node.normalName() == "br" -> out.append('\n')
                    node is Element && node.normalName() == "li" -> out.newLine().append("- ")
                    node is Element && node.normalName() == "img" ->
                        node.attr("alt").trim().takeIf { it.isNotEmpty() }?.let { out.append("[image: ").append(it).append("]") }
                    node is Element && node.normalName() in BLOCKS -> out.newLine()
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node !is Element) return
                if (node.normalName() == "a") {
                    val href = node.attr("href").trim()
                    if (followable(href)) {
                        val words = node.text().trim().ifEmpty { node.selectFirst("img[alt]")?.attr("alt")?.trim().orEmpty() }
                        out.append(" [").append(links.number(words, href)).append("]")
                    }
                } else if (node.normalName() in BLOCKS) {
                    out.newLine()
                } else if (node.normalName() in CELLS) {
                    out.append("  ")
                }
            }
        }, document.body())
        return ReadableMail(tidy(out.toString()), links.all)
    }

    /** Plain text keeps its own lines; its addresses are listed, and marked where they stand. */
    private fun fromText(text: String): ReadableMail {
        val links = Numbered()
        val marked = BARE_URL.replace(text) { found ->
            val url = found.value.trimEnd('.', ',', ';', ':', ')', '!', '?')
            val tail = found.value.substring(url.length)
            "$url [${links.number("", url)}]$tail"
        }
        return ReadableMail(tidy(marked), links.all)
    }

    private class Numbered {
        val all = mutableListOf<MailLink>()

        /** Its number: the one it already has where the same address was met with the same words, else the next. */
        fun number(words: String, url: String): Int {
            val said = words.replace(Regex("\\s+"), " ").trim()
            all.firstOrNull { it.url == url && it.text == said }?.let { return it.n }
            return MailLink(all.size + 1, said, url).also { all += it }.n
        }
    }

    /** An address somebody could open: the web, or a mail address. Not an anchor, not a script. */
    private fun followable(href: String): Boolean {
        val scheme = href.substringBefore(':', "").lowercase()
        return scheme in setOf("http", "https", "mailto")
    }

    private fun StringBuilder.newLine(): StringBuilder {
        if (isNotEmpty() && last() != '\n') append('\n')
        return this
    }

    /** Each line trimmed, the non-breaking spaces made spaces, and never more than one empty line in a row. */
    private fun tidy(text: String): String = text
        .replace(' ', ' ')
        .lines()
        .joinToString("\n") { it.replace(Regex("[ \\t]+"), " ").trim() }
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    private val BLOCKS = setOf(
        "p", "div", "tr", "table", "tbody", "thead", "h1", "h2", "h3", "h4", "h5", "h6",
        "ul", "ol", "blockquote", "pre", "hr", "section", "article", "header", "footer", "center",
    )
    private val CELLS = setOf("td", "th")
    private val BARE_URL = Regex("""https?://[^\s<>"]+""")
}
