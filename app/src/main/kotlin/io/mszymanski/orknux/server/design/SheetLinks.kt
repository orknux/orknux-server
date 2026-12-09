package io.mszymanski.orknux.server.design

/**
 * Where a cell leads, when it leads anywhere.
 *
 * Two ways in, the two a spreadsheet has: a cell that holds nothing but an
 * address (`https://example.com`, `www.example.com`, `mailto:a@b.c`), and a
 * `=HYPERLINK(address, text)` formula, whose text is what the cell shows.
 * Only web and mail addresses are links: a sheet is written by models and
 * imported from files, and a `javascript:` or `file:` address in a cell
 * somebody clicks is not something to hand a browser.
 */
object SheetLinks {

    /** The address a cell holding only [typed] leads to, or null where it is not just an address. */
    fun plain(typed: String): String? {
        val said = typed.trim()
        if (said.isEmpty() || said.any { it.isWhitespace() }) return null
        return when {
            WEB.matches(said) || MAIL.matches(said) -> said
            WWW.matches(said) -> "https://$said"
            else -> null
        }
    }

    /**
     * The first argument of a `=HYPERLINK(...)` formula, as written, or null
     * where [typed] is not one. Read with quotes and brackets counted, so
     * `=HYPERLINK("https://x/?a=1,2", "Report (draft)")` gives the address and
     * not half of it. The argument is worked out by the engine afterwards: it
     * may be a reference or a formula of its own.
     */
    fun hyperlinkTarget(typed: String): String? {
        val match = HYPERLINK_START.find(typed) ?: return null
        val body = typed.substring(match.range.last + 1)
        var depth = 0
        var quoted = false
        var comma: Int? = null
        var index = 0
        while (index < body.length) {
            val ch = body[index]
            when {
                quoted && ch == '"' && body.getOrNull(index + 1) == '"' -> index++
                ch == '"' -> quoted = !quoted
                quoted -> {}
                ch == '(' -> depth++
                ch == ')' && depth > 0 -> depth--
                ch == ',' && depth == 0 && comma == null -> comma = index
                ch == ')' -> {
                    // Only a whole formula is a link: HYPERLINK(...) & " more" is text that happens to start with one.
                    if (body.substring(index + 1).isNotBlank()) return null
                    return body.substring(0, comma ?: index).trim().ifEmpty { null }
                }
            }
            index++
        }
        return null
    }

    /** The argument [hyperlinkTarget] found, where it is a plain string: read without the engine. */
    fun literal(argument: String): String? =
        if (argument.length >= 2 && argument.first() == '"' && argument.last() == '"') {
            argument.substring(1, argument.length - 1).replace("\"\"", "\"")
        } else {
            null
        }

    /** A `=HYPERLINK` formula leading to [address] and showing [text], as a cell holds it. */
    fun formula(address: String, text: String): String =
        "=HYPERLINK(\"${address.replace("\"", "\"\"")}\",\"${text.replace("\"", "\"\"")}\")"

    private val WEB = Regex("^https?://[^\\s/?#]+[^\\s]*$", RegexOption.IGNORE_CASE)
    private val MAIL = Regex("^mailto:[^\\s@]+@[^\\s@]+$", RegexOption.IGNORE_CASE)
    private val WWW = Regex("^www\\.[^\\s/?#.]+\\.[^\\s]+$", RegexOption.IGNORE_CASE)
    private val HYPERLINK_START = Regex("^=\\s*HYPERLINK\\s*\\(", RegexOption.IGNORE_CASE)
}
