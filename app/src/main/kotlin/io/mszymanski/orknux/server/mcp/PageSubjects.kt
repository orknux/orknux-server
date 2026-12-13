package io.mszymanski.orknux.server.mcp

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.feed.FeedText
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component

/**
 * The one thing a page has open, as the page itself says it.
 *
 * The path names the page and, on a page that is one record, the record; it
 * says nothing of what a page holds open *inside* it. On Explore -> Feeds the
 * path is the same whichever article is in the reading pane, so "what does
 * this article say" was answered about the workspace's feeds. A page with an
 * open thing says what it is here, and every field is optional, because an
 * older interface sends none of it and a newer page may know only a title.
 *
 * What the browser says is the person's own description of their screen, not
 * an authority: [PageSubjects] reads the kinds it knows from the database, in
 * the asking workspace, and takes nothing of their content on trust.
 */
data class PageSubject @JsonCreator constructor(
    /** What kind of thing is open, in the interface's word: `feedItem` for an article in the reading pane. */
    @JsonProperty("kind") val kind: String? = null,
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("title") val title: String? = null,
    /** Where it lives outside Orknux, where it does: an article's own page. */
    @JsonProperty("link") val link: String? = null,
    /** A line more the page thinks worth saying: an article's source, a run's state. */
    @JsonProperty("detail") val detail: String? = null,
) {
    companion object {
        /** How long each field may be when it is kept with a question; a format, not a behaviour. */
        const val FIELD_LENGTH = 1000
    }

    /** The same, with every field cut to what is kept. */
    fun trimmed(): PageSubject = PageSubject(
        kind?.take(FIELD_LENGTH),
        id?.take(FIELD_LENGTH),
        title?.take(FIELD_LENGTH),
        link?.take(FIELD_LENGTH),
        detail?.take(FIELD_LENGTH),
    )
}

/**
 * What the quick chat's model is told about the thing a page has open.
 *
 * A kind it knows is read from the database in the asking workspace - a feed
 * item's title, source and link, and the text the reading pane shows, cut at
 * [Tunable.QUICK_CHAT_SUBJECT_CHARACTERS]. The text goes in the briefing rather
 * than behind a tool because no `orknux_*` tool reads one item, and a question
 * about an article is answered from the article: a model handed only a link
 * fetched the workspace's feed list instead. A kind it does not know is said
 * as the page described it, which is still more than the path.
 */
@Component
class PageSubjects(
    private val items: FeedItemRepository,
    private val sources: FeedSourceRepository,
    private val visibility: io.mszymanski.orknux.server.feed.FeedVisibility,
    private val tuning: Tuning,
) {

    /** The paragraph for the briefing; null where there is nothing to say. */
    /** [viewer] is who asked - a turn may be answered off the request's thread, where nobody is signed in to ask. */
    fun describe(subject: PageSubject?, workspaceId: Long, viewer: String? = visibility.viewer()): String? {
        subject ?: return null
        if (subject.kind == FEED_ITEM) feedItem(subject, workspaceId, viewer)?.let { return it }
        val named = subject.title?.takeIf { it.isNotBlank() } ?: subject.id?.takeIf { it.isNotBlank() } ?: return null
        return buildString {
            append("On that page they have open ")
            append(subject.kind?.takeIf { it.isNotBlank() }?.let { "the $it " } ?: "")
            append('"').append(named).append('"')
            subject.id?.takeIf { it.isNotBlank() && it != named }?.let { append(" (id ").append(it).append(')') }
            subject.link?.takeIf { it.isNotBlank() }?.let { append(", at ").append(it) }
            append('.')
            subject.detail?.takeIf { it.isNotBlank() }?.let { append(' ').append(it.trim()) }
            append(" \"This\" and \"it\" mean that.")
        }
    }

    /** One line of the same, for a reader that can go and look for itself: My Claude Code. */
    fun line(subject: PageSubject?): String? {
        subject ?: return null
        val named = subject.title?.takeIf { it.isNotBlank() } ?: subject.id?.takeIf { it.isNotBlank() } ?: return null
        return buildString {
            append("They have open ")
            subject.kind?.takeIf { it.isNotBlank() }?.let { append("the ").append(it).append(' ') }
            append('"').append(named).append('"')
            subject.id?.takeIf { it.isNotBlank() && it != named }?.let { append(" (id ").append(it).append(')') }
            subject.link?.takeIf { it.isNotBlank() }?.let { append(", ").append(it) }
            append('.')
        }
    }

    private fun feedItem(subject: PageSubject, workspaceId: Long, viewer: String?): String? {
        val id = subject.id?.trim()?.toLongOrNull() ?: return null
        val item = items.findById(id).orElse(null)?.takeIf { it.workspaceId == workspaceId } ?: return null
        // Somebody else's private source is not described: the page cannot have it open for the person asking.
        val held = sources.findById(item.sourceId).orElse(null)?.takeIf { visibility.canRead(it, viewer) } ?: return null
        val source = held.name
        // The text the reading pane shows: the article read from its page, else what the feed carried.
        val text = item.articleText?.takeIf { it.isNotBlank() }
            ?: FeedText.plain(item.content).takeIf { it.isNotBlank() }
            ?: item.summary?.takeIf { it.isNotBlank() }
        val most = tuning[Tunable.QUICK_CHAT_SUBJECT_CHARACTERS]
        return buildString {
            append("On that page they have the article \"").append(item.title).append('"')
            append(" from ").append(source)
            append(" open in the reading pane (feed item ").append(item.id).append(')')
            item.link?.let { append(", published at ").append(it) }
            append(". \"This\", \"it\" and \"the article\" mean that article; answer about it, from its text below, ")
            append("rather than about the workspace's feeds.")
            if (text == null) {
                append(" Its text could not be read here; say so rather than guessing at it.")
            } else {
                append("\n\nThe article's text")
                if (text.length > most) append(", cut at ").append(most).append(" characters")
                append(":\n<<<\n").append(text.take(most)).append("\n>>>")
            }
        }
    }

    companion object {
        /** The interface's word for an article open in the reading pane of Explore -> Feeds. */
        const val FEED_ITEM = "feedItem"
    }
}
