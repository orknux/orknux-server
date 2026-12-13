package io.mszymanski.orknux.server.design

import io.mszymanski.orknux.server.mcp.DocumentTools
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * What the person had selected in the document when they sent a turn of the
 * editor's chat: the lines they mean by "these", "this", "here".
 *
 * Sent as data rather than pasted into their words, so the server can say
 * plainly to the model which lines they are and where they stand - the
 * top-level blocks `orknux_document` numbers, which is what the tool that
 * rewrites part of a document takes - and can look for them again where the
 * document has changed since they were selected.
 */
data class DocumentSelectionInput @com.fasterxml.jackson.annotation.JsonCreator constructor(
    /** The selected words, a block to a line: what is looked for in the document, and what is quoted where [content] cannot be read. */
    @com.fasterxml.jackson.annotation.JsonProperty("text") val text: String,
    /** The selected blocks as the editor slices them, as JSON: a part of a paragraph is a paragraph holding that part. Written as Markdown for the model. */
    @com.fasterxml.jackson.annotation.JsonProperty("content") val content: String? = null,
    /** The first top-level block the selection reaches into, from 0, as `orknux_document` numbers them. */
    @com.fasterxml.jackson.annotation.JsonProperty("firstBlock") val firstBlock: Int? = null,
    /** The last one. */
    @com.fasterxml.jackson.annotation.JsonProperty("lastBlock") val lastBlock: Int? = null,
    /** The heading the selection stands under, where there is one. */
    @com.fasterxml.jackson.annotation.JsonProperty("section") val section: String? = null,
)

/**
 * Where a selection is in the document as it is now saved: the blocks the
 * editor said, or - where the document changed after the selection was made -
 * the blocks its words were found in again, or nowhere.
 */
internal sealed interface SelectionPlace {
    data class At(val first: Int, val last: Int, val moved: Boolean) : SelectionPlace
    data object Gone : SelectionPlace
}

/**
 * A turn's words with its selection said to the model. Only the newest turn's
 * selection is placed in the document - the older ones are quoted, because the
 * blocks they named may have been rewritten by the answers since.
 *
 * @param most how much of the selection's Markdown is handed over.
 */
internal class DocumentSelections(mapper: ObjectMapper, private val most: Int) {

    private val json = mapper
    private val markdown = DocumentMarkdown(mapper, tags = true)
    private val plain = DocumentContent(mapper)

    /**
     * What the model reads for a turn: the person's words, then the lines they
     * selected and, for the newest turn ([tree] given), which blocks hold them
     * and how to change only those.
     */
    fun said(words: String, selection: DocumentSelectionInput, tree: JsonNode?, readOnly: Boolean): String {
        val quoted = quoted(selection)
        if (quoted.isBlank()) return words
        return buildString {
            append(words.trim())
            append("\n\n")
            append("The person selected these lines of the document and is referring to them: \"this\", \"these\", \"here\" and \"it\" ")
            append("mean these lines, and nothing else in the document.\n<selection>\n")
            append(quoted)
            append("\n</selection>")
            if (tree == null) {
                selection.section?.takeIf { it.isNotBlank() }?.let { append("\nThey were under the heading \"").append(it.trim()).append("\".") }
                return@buildString
            }
            when (val place = place(selection, tree)) {
                SelectionPlace.Gone -> append(
                    "\nThe document changed after they selected them and these words are no longer in it as they were: find what is left of them with " +
                        "`${DocumentTools.FIND}` before changing anything, and say so if they are gone.",
                )
                is SelectionPlace.At -> {
                    val blocks = tree.path("content")
                    val span = if (place.first == place.last) "block ${place.first}" else "blocks ${place.first} to ${place.last}"
                    append("\nThey are in top-level $span, as `${DocumentTools.READ}` numbers them")
                    heading(blocks, place.first)?.let { append(", under the heading \"").append(it).append('"') }
                    append('.')
                    if (place.moved) append(" The document changed after they selected them, so they were looked for again and found there.")
                    if (!readOnly) {
                        append(
                            " When what they ask changes these lines, change only them: rewrite $span with `${DocumentTools.WRITE}` " +
                                "(from ${place.first} to ${place.last}), keeping whatever in ${if (place.first == place.last) "that block" else "those blocks"} " +
                                "lies outside the selection exactly as it is, and leave the rest of the document alone.",
                        )
                        val whole = (place.first..place.last).joinToString("\n\n") { markdown.blocksOf(docOf(listOf(blocks.get(it))))[0] }.trim()
                        if (whole != quoted.trim() && whole.length <= most) {
                            append(" ").append(if (place.first == place.last) "That block reads" else "Those blocks read").append(" in full:\n<blocks>\n")
                            append(whole).append("\n</blocks>")
                        }
                    }
                }
            }
        }
    }

    /** The selection as Markdown, cut at [most]; its plain words where its blocks cannot be read. */
    fun quoted(selection: DocumentSelectionInput): String {
        val written = selection.content?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching {
                val nodes = json.readTree(raw)
                if (!nodes.isArray) null else markdown.write(docOf((0 until nodes.size()).map { nodes.get(it) })).trim()
            }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: selection.text.trim()
        if (written.length <= most) return written
        return written.take(most) + "\n(The selection goes on for ${written.length - most} more characters; read its blocks for the rest.)"
    }

    /**
     * Where the selection's words are now: the blocks the editor named while
     * they still hold them, else the run of blocks they are found in - the one
     * nearest where they were, should they be there twice.
     */
    fun place(selection: DocumentSelectionInput, tree: JsonNode): SelectionPlace {
        val blocks = tree.path("content")
        val count = blocks.size()
        val texts = (0 until count).map { flat(plain.plainText(blocks.get(it))) }
        val wanted = flat(selection.text)
        val first = selection.firstBlock
        val last = selection.lastBlock ?: first
        val named = first != null && last != null && first in 0 until count && last in first until count
        // Line by line: cells selected down a column are not one run of the table's words, but each is in it.
        val lines = selection.text.split('\n').map(::flat).filter { it.isNotEmpty() }
        if (named && (first!!..last!!).joinToString(" ") { texts[it] }.let { held -> lines.all { held.contains(it) } }) {
            return SelectionPlace.At(first, last, moved = false)
        }
        if (wanted.isEmpty()) return SelectionPlace.Gone
        // The whole document on one line, with where each block starts, so one search finds the words across blocks.
        val starts = IntArray(count)
        val whole = buildString {
            texts.forEachIndexed { at, words ->
                if (at > 0) append(' ')
                starts[at] = length
                append(words)
            }
        }
        fun blockAt(offset: Int): Int = (count - 1 downTo 0).first { starts[it] <= offset }
        val found = generateSequence(whole.indexOf(wanted).takeIf { it >= 0 }) { from -> whole.indexOf(wanted, from + 1).takeIf { it >= 0 } }
            .map { at -> blockAt(at) to blockAt(at + wanted.length - 1) }
            .toList()
        val nearest = found.minByOrNull { (from, _) -> kotlin.math.abs(from - (first ?: 0)) } ?: return SelectionPlace.Gone
        return SelectionPlace.At(nearest.first, nearest.second, moved = true)
    }

    /** The words of the nearest heading at or above [block]. */
    private fun heading(blocks: JsonNode, block: Int): String? =
        (block downTo 0).map { blocks.get(it) }.firstOrNull { it.path("type").asText("") == "heading" }
            ?.let { flat(plain.plainText(it)) }?.takeIf { it.isNotEmpty() }

    private fun docOf(nodes: List<JsonNode>): JsonNode {
        val doc = json.createObjectNode().put("type", "doc")
        val list = doc.putArray("content")
        nodes.forEach { list.add(it) }
        return doc
    }

    private fun flat(text: String): String = text.replace(Regex("\\s+"), " ").trim()
}
