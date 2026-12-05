package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.action.ValueType
import io.mszymanski.orknux.server.embedded.EmbeddedCapability
import io.mszymanski.orknux.server.embedded.EmbeddedParam
import io.mszymanski.orknux.server.embedded.EmbeddedTool
import io.mszymanski.orknux.server.embedded.HttpCapability
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * `feed_read`: an agent reading any RSS or Atom feed, by its address or a
 * site's that names one - the feeds page's own reader, so the same proxy
 * rules, size cap, timeout and bare-address rule (https first) as a feed
 * somebody adds by hand.
 *
 * A built-in that reaches outside the installation, so it is one of
 * [io.mszymanski.orknux.server.chat.BuiltInTools.REACHING]: off until somebody
 * switches it on for an agent, and fenced by Admin Settings -> HTTP tools as
 * `http_get` is - [HttpCapability.mayFetch] decides whether the address may be
 * read at all. Reading the workspace's own feeds needs none of this: that is
 * `orknux_feed_items`.
 */
@Component
class FeedCapability(
    private val reader: FeedReader,
    private val http: HttpCapability,
    private val mapper: ObjectMapper,
) : EmbeddedCapability {

    override val key = "feed"
    override val name = "Feeds"

    override fun tools(): List<EmbeddedTool> = listOf(
        EmbeddedTool(
            name = READ,
            readOnly = true,
            summary = "Reads an RSS or Atom feed: its title and latest entries.",
            description = "Reads an RSS or Atom feed - its address, or a site's address that names one, with or " +
                "without https:// - and answers the feed's title and its latest entries, newest first: title, " +
                "link, date and a trimmed summary of each. Give since to keep only entries published after a " +
                "date. For the feeds this workspace already follows, read those instead of fetching them again.",
            params = listOf(
                EmbeddedParam(URL, ValueType.STRING, "The feed's address, or a site's that names its feed.", required = true),
                EmbeddedParam(LIMIT, ValueType.NUMBER, "How many entries, newest first; $SOME by default, $MOST at most."),
                EmbeddedParam(SINCE, ValueType.STRING, "Only entries published after this date, ISO-8601: 2026-12-01 or 2026-12-01T09:00:00Z."),
            ),
        ),
    )

    override fun run(name: String, arguments: String, workspaceId: Long, sessionId: Long?): String {
        if (name != READ) return refusal("There is no tool called feed_$name.")
        val asked = runCatching { mapper.readTree(arguments) }.getOrNull() ?: return refusal("That is not valid JSON.")
        val url = asked.path(URL).takeIf { it.isTextual }?.stringValue()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return refusal("Give the $URL of the feed to read.")
        val limit = asked.path(LIMIT).takeIf { it.isNumber }?.asInt()?.coerceIn(1, MOST) ?: SOME
        val since = asked.path(SINCE).takeIf { it.isTextual }?.stringValue()?.trim()?.takeIf { it.isNotEmpty() }?.let { said ->
            dateOf(said) ?: return refusal("$SINCE is not a date: give it as 2026-12-01 or 2026-12-01T09:00:00Z.")
        }
        // An address typed without its scheme is read https first, so that is the one the fence is asked about.
        val fenced = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(url)) url else "https://$url"
        http.mayFetch(fenced)?.let { return refusal(it) }

        val feed = try {
            reader.read(url)
        } catch (unreadable: FeedUnreadableException) {
            return refusal(unreadable.message.orEmpty())
        }
        val entries = feed.entries
            .filter { since == null || (it.publishedAt != null && it.publishedAt.isAfter(since)) }
            .sortedByDescending { it.publishedAt }
            .take(limit)
            .map { entry ->
                linkedMapOf(
                    "title" to entry.title,
                    "link" to entry.link,
                    "published" to entry.publishedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    "summary" to entry.summary?.let { FeedText.clip(it, SUMMARY) },
                )
            }
        return mapper.writeValueAsString(
            linkedMapOf(
                "feed" to feed.title,
                "url" to feed.url,
                "site" to feed.siteUrl,
                "entries" to entries,
                "more" to (feed.entries.size > entries.size && since == null),
            ),
        )
    }

    private fun dateOf(said: String): OffsetDateTime? =
        runCatching { OffsetDateTime.parse(said) }.getOrNull()
            ?: runCatching { LocalDate.parse(said).atStartOfDay().atOffset(ZoneOffset.UTC) }.getOrNull()

    private fun refusal(said: String): String = mapper.writeValueAsString(mapOf("error" to said))

    companion object {
        const val READ = "read"

        /** Its name as an agent holds it. */
        const val TOOL = "feed_read"
        const val URL = "url"
        const val LIMIT = "limit"
        const val SINCE = "since"
        const val SOME = 10
        const val MOST = 50

        /** How much of an entry's own line is answered: enough to judge it by, not the article. */
        const val SUMMARY = 400
    }
}
