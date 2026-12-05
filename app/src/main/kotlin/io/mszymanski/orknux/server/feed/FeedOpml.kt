package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.graphql.Refusal
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.io.StringWriter
import java.net.URI
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** One feed an OPML file lists: an `outline` with an `xmlUrl`, at any depth. */
data class OpmlFeed(
    val title: String,
    val url: String,
    val siteUrl: String?,
    /** The outlines it sits inside, joined with " / "; null at the top level. */
    val category: String?,
)

/**
 * OPML, the file every feed reader imports and exports its subscriptions as.
 *
 * The text comes from whoever is signed in and may have come from anywhere, so
 * it is parsed as hostile XML: a document type declaration is refused outright,
 * which is what closes the external-entity and entity-expansion doors in one
 * place, and the features that would open them again are switched off beside
 * it in case a parser ignores the first. Nothing is fetched while reading.
 *
 * Readers write OPML loosely - a bare `&` in an address is the commonest fault,
 * and awesome-rss-feeds' own files carry it - so a file that does not parse is
 * tried once more with those escaped, rather than refused over what any reader
 * would have shrugged at.
 */
object FeedOpml {

    fun read(text: String): List<OpmlFeed> {
        val document = try {
            parse(text)
        } catch (first: Exception) {
            val repaired = BARE_AMPERSAND.replace(text, "&amp;")
            if (repaired == text) throw FeedOpmlInvalidException(reasonOf(first))
            try {
                parse(repaired)
            } catch (second: Exception) {
                throw FeedOpmlInvalidException(reasonOf(second))
            }
        }
        val root = document.documentElement
        if (root.localName() != "opml") throw FeedOpmlInvalidException("its root element is <${root.localName()}>, not <opml>")
        val body = root.children().firstOrNull { it.localName() == "body" } ?: throw FeedOpmlInvalidException("it has no <body>")
        val found = mutableListOf<OpmlFeed>()
        fun walk(element: Element, path: List<String>) {
            for (outline in element.children().filter { it.localName() == "outline" }) {
                val name = (attribute(outline, "title") ?: attribute(outline, "text"))
                val url = attribute(outline, "xmlUrl")
                if (url != null) {
                    found += OpmlFeed(
                        title = name ?: url,
                        url = url,
                        siteUrl = attribute(outline, "htmlUrl"),
                        category = path.joinToString(" / ").ifEmpty { null },
                    )
                }
                // A feed's own outline can hold more, so it is walked too; a folder adds its name to the path.
                walk(outline, if (url == null && name != null) path + name else path)
            }
        }
        walk(body, emptyList())
        return found
    }

    /** The sources as an OPML 2.0 file, one flat list, as most readers export theirs. */
    fun write(title: String, sources: List<FeedSource>): String {
        val document = factory().newDocumentBuilder().newDocument()
        val opml = document.createElement("opml").also { it.setAttribute("version", "2.0") }
        document.appendChild(opml)
        val head = document.createElement("head")
        head.appendChild(document.createElement("title").also { it.textContent = title })
        opml.appendChild(head)
        val body = document.createElement("body")
        for (source in sources) {
            val url = source.url ?: continue
            body.appendChild(
                document.createElement("outline").also {
                    it.setAttribute("type", "rss")
                    it.setAttribute("text", source.name)
                    it.setAttribute("title", source.name)
                    it.setAttribute("xmlUrl", url)
                    source.siteUrl?.let { site -> it.setAttribute("htmlUrl", site) }
                },
            )
        }
        opml.appendChild(body)
        val out = StringWriter()
        TransformerFactory.newInstance().apply {
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
        }.newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
        }.transform(DOMSource(document), StreamResult(out))
        return out.toString()
    }

    /** Whether [url] is an address the reader would fetch: http or https, with a host, and short enough to keep. */
    fun isWebAddress(url: String): Boolean =
        url.length <= FeedSource.URL_LENGTH &&
            (runCatching { URI(url) }.getOrNull()?.let { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() } ?: false)

    private fun parse(text: String) = factory().newDocumentBuilder().apply {
        // Never resolve anything, even if a feature above were ignored.
        setEntityResolver { _, _ -> InputSource(StringReader("")) }
        // Quiet: the default handler prints every fault to stderr before throwing it.
        setErrorHandler(org.xml.sax.helpers.DefaultHandler())
    }.parse(InputSource(StringReader(text.trimStart('﻿'))))

    private fun factory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        isXIncludeAware = false
        isExpandEntityReferences = false
    }

    private fun reasonOf(failure: Exception): String {
        val said = failure.message.orEmpty()
        return if ("DOCTYPE" in said) "it declares a DOCTYPE, which an OPML file has no need of" else "it is not well-formed XML"
    }

    private fun attribute(element: Element, name: String): String? =
        element.getAttribute(name).trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }

    private fun Element.localName(): String = localName ?: tagName

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    private val BARE_AMPERSAND = Regex("&(?!(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);)")
}

class FeedOpmlInvalidException(reason: String) : RuntimeException("That file could not be read as OPML: $reason")

class FeedOpmlTooLargeException(val megabytes: Int) :
    RuntimeException("That OPML file is larger than this server reads: at most $megabytes MB"), Refusal {
    override val arguments get() = mapOf("megabytes" to megabytes)
}

class FeedOpmlTooManyException(val feeds: Int) :
    RuntimeException("That OPML file lists more feeds than this server imports at once: at most $feeds"), Refusal {
    override val arguments get() = mapOf("feeds" to feeds)
}
