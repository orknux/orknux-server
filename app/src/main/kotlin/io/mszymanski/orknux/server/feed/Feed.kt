package io.mszymanski.orknux.server.feed

import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.io.Serializable
import java.time.OffsetDateTime

/**
 * Where a feed's items come from.
 *
 * Two kinds, because there are two ways news arrives: somebody else publishes
 * it as RSS or Atom, or the workspace makes it - a workflow that reads, filters
 * or writes, and returns a list. Both end as the same rows in [FeedItem], so the
 * page, the read marks and the agents' tools never ask which kind an item came
 * from.
 */
enum class FeedSourceKind {
    /** An RSS or Atom address, fetched on the clock and by Refresh. */
    RSS,

    /** A workflow whose output is a list of items, read when a run of it finishes. */
    WORKFLOW,

    /** A web search the workspace's own engine runs on the clock and by Refresh; each result an item. */
    SEARCH,

    /** Reddit, through its OAuth API with one of the workspace's Reddit connections: a subreddit, a user's posts, or a search. */
    REDDIT,
}

@Entity
@Table(name = "feed_source")
class FeedSource(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val kind: FeedSourceKind,

    @Column(nullable = false, length = NAME_LENGTH)
    var name: String,

    /** The feed's own address, on an RSS source; a page's address is resolved to its feed before it is kept. */
    @Column(length = URL_LENGTH)
    var url: String? = null,

    /** The site the feed belongs to, as the feed says; for the menu's tooltip and nothing else. */
    @Column(name = "site_url", length = URL_LENGTH)
    var siteUrl: String? = null,

    /** The workflow a WORKFLOW source reads the output of. */
    @Column(name = "workflow_id")
    var workflowId: Long? = null,

    /** When it was last read - fetched, or a run's output merged - whether or not that worked. */
    @Column(name = "last_fetched_at")
    var lastFetchedAt: OffsetDateTime? = null,

    /** Why the last read failed, in words; null when it worked. */
    @Column(name = "last_error", length = ERROR_LENGTH)
    var lastError: String? = null,

    /**
     * How often the clock reads this RSS source again, in minutes: null for
     * the installation's `feed.fetch.minutes`, 0 for never - only Refresh.
     * See [FeedUpdateEvery] for the choices offered.
     */
    @Column(name = "fetch_minutes")
    var fetchMinutes: Int? = null,

    /** What a SEARCH source searches for. */
    @Column(name = "search_query", length = QUERY_LENGTH)
    var searchQuery: String? = null,

    /** Whether a SEARCH source asks for recent news only, rather than the whole web. */
    @Column(name = "search_news", nullable = false)
    var searchNews: Boolean = false,

    /** What a REDDIT source lists: `r/name` or `u/name`; null for a search of all of Reddit. */
    @Column(name = "reddit_target", length = REDDIT_TARGET_LENGTH)
    var redditTarget: String? = null,

    /** A REDDIT source's search, within [redditTarget] where that is a subreddit. */
    @Column(name = "reddit_query", length = QUERY_LENGTH)
    var redditQuery: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(name = "reddit_sort", length = 8)
    var redditSort: FeedRedditSort? = null,

    /** The range a TOP listing covers. */
    @Enumerated(EnumType.STRING)
    @Column(name = "reddit_time", length = 8)
    var redditTime: FeedRedditTime? = null,

    /** Whether posts Reddit marks NSFW are kept; skipped unless the source says so. */
    @Column(name = "reddit_nsfw", nullable = false)
    var redditNsfw: Boolean = false,

    /**
     * The Reddit connection a REDDIT source reads with - a workspace connection
     * of type REDDIT, by id. Null on any other kind, and on a Reddit source
     * whose connection was never chosen, which reads with the workspace's first.
     * No foreign key: the connection is the connection module's.
     */
    @Column(name = "connection_id")
    var connectionId: Long? = null,

    @Column(name = "created_by", nullable = false, length = 255)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),
) {
    companion object {
        const val NAME_LENGTH = 200
        const val URL_LENGTH = 2000
        const val QUERY_LENGTH = 500
        const val REDDIT_TARGET_LENGTH = 300
        const val ERROR_LENGTH = 1000
    }
}

/**
 * One entry of a feed: an article, a post, a line of news.
 *
 * Identified within its source by [guid] - the feed's own id where it gives
 * one, the link where it does not, and the title as a last resort - so the same
 * feed read twice updates the entry rather than listing it twice.
 *
 * [article] and [articleText] are the readable page, extracted the first time
 * somebody opens an entry whose feed carried only a line of it; kept so the
 * second reader and the summary read the same text without fetching it again.
 */
@Entity
@Table(name = "feed_item")
class FeedItem(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "source_id", nullable = false)
    val sourceId: Long,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(nullable = false, length = GUID_LENGTH)
    val guid: String,

    @Column(nullable = false, length = TITLE_LENGTH)
    var title: String,

    @Column(length = FeedSource.URL_LENGTH)
    var link: String? = null,

    /** The feed's own one-paragraph description, as plain text. */
    @Column(columnDefinition = "text")
    var summary: String? = null,

    /** The whole article as the feed carried it, sanitized HTML; null where it carried none. */
    @Column(columnDefinition = "text")
    var content: String? = null,

    @Column(length = AUTHOR_LENGTH)
    var author: String? = null,

    @Column(name = "image_url", length = FeedSource.URL_LENGTH)
    var imageUrl: String? = null,

    /** When the feed says it was published, or when it was first seen where it says nothing. */
    @Column(name = "published_at", nullable = false)
    var publishedAt: OffsetDateTime,

    /**
     * Where the item is discussed, where that is not [link]: a Reddit post's
     * thread, while [link] is the article a link post points at - read in the
     * pane - and Open original goes to the thread.
     */
    @Column(name = "discussion_url", length = FeedSource.URL_LENGTH)
    var discussionUrl: String? = null,

    /** A Reddit post's score and how many comments it has, as last read. */
    @Column(name = "points")
    var points: Int? = null,

    @Column(name = "comment_count")
    var commentCount: Int? = null,

    @Column(name = "fetched_at", nullable = false)
    var fetchedAt: OffsetDateTime = OffsetDateTime.now(),

    /** The readable page, sanitized HTML; see the class. */
    @Column(columnDefinition = "text")
    var article: String? = null,

    /** The same as plain text: what a summary is asked about. */
    @Column(name = "article_text", columnDefinition = "text")
    var articleText: String? = null,
) {
    companion object {
        const val GUID_LENGTH = 1000
        const val TITLE_LENGTH = 1000
        const val AUTHOR_LENGTH = 300
    }
}

@Embeddable
data class FeedItemStateId(
    @Column(name = "item_id", nullable = false)
    val itemId: Long = 0,

    @Column(name = "user_name", nullable = false, length = 255)
    val userName: String = "",
) : Serializable

/**
 * What one person has done with one item: read it, bookmarked it. Written
 * only when they do something, so an item nobody opened has no row and is
 * unread for everybody.
 */
@Entity
@Table(name = "feed_item_state")
class FeedItemState(
    @EmbeddedId
    val id: FeedItemStateId,

    @Column(name = "read_at")
    var readAt: OffsetDateTime? = null,

    @Column(nullable = false)
    var bookmarked: Boolean = false,
)

/**
 * What a model or an agent made of one item, in one language.
 *
 * [answeredBy] is `model:<id>` or `agent:<id>`: a summary is kept per what
 * wrote it, so choosing another model shows that model's rather than passing
 * one model's words off as another's.
 */
@Entity
@Table(name = "feed_item_summary")
class FeedItemSummary(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "item_id", nullable = false)
    val itemId: Long,

    @Column(name = "answered_by", nullable = false, length = 64)
    val answeredBy: String,

    @Column(nullable = false, length = 8)
    val language: String,

    /** How long it was asked to be; a summary is kept per depth. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val depth: FeedSummaryDepth = FeedSummaryDepth.DETAILED,

    @Column(nullable = false, columnDefinition = "text")
    var summary: String,

    @Column(name = "created_at", nullable = false)
    var createdAt: OffsetDateTime = OffsetDateTime.now(),
)

interface FeedSourceRepository : JpaRepository<FeedSource, Long> {
    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<FeedSource>
    fun findByWorkflowId(workflowId: Long): List<FeedSource>
    fun findByKind(kind: FeedSourceKind): List<FeedSource>
    fun findByWorkspaceIdAndUrl(workspaceId: Long, url: String): FeedSource?
    fun findByWorkspaceIdAndWorkflowId(workspaceId: Long, workflowId: Long): FeedSource?
}

interface FeedItemRepository : JpaRepository<FeedItem, Long>, JpaSpecificationExecutor<FeedItem> {
    fun findBySourceIdAndGuidIn(sourceId: Long, guids: Collection<String>): List<FeedItem>
    fun findBySourceIdOrderByPublishedAtDescIdDesc(sourceId: Long): List<FeedItem>
    fun findBySourceIdOrderByPublishedAtDescIdDesc(sourceId: Long, page: Pageable): List<FeedItem>
    fun findByWorkspaceIdOrderByPublishedAtDescIdDesc(workspaceId: Long, page: Pageable): List<FeedItem>
    fun countBySourceId(sourceId: Long): Long

    @Query("SELECT i.sourceId, COUNT(i.id) FROM FeedItem i WHERE i.workspaceId = :workspaceId GROUP BY i.sourceId")
    fun countPerSource(@Param("workspaceId") workspaceId: Long): List<Array<Any>>

    @Query("SELECT i.id FROM FeedItem i WHERE i.sourceId = :sourceId")
    fun idsOf(@Param("sourceId") sourceId: Long): List<Long>

    @Query("SELECT i.id FROM FeedItem i WHERE i.workspaceId = :workspaceId")
    fun idsIn(@Param("workspaceId") workspaceId: Long): List<Long>
}

interface FeedItemStateRepository : JpaRepository<FeedItemState, FeedItemStateId> {
    fun findByIdUserNameAndIdItemIdIn(userName: String, itemIds: Collection<Long>): List<FeedItemState>

    /** Everybody's marks on [itemIds]: what a workspace export carries of them. */
    fun findByIdItemIdIn(itemIds: Collection<Long>): List<FeedItemState>

    /** How many of a source's items this person has read, per source; what the menu subtracts from its counts. */
    @Query(
        """
        SELECT i.sourceId, COUNT(i.id) FROM FeedItem i, FeedItemState s
        WHERE s.id.itemId = i.id AND s.id.userName = :user AND s.readAt IS NOT NULL AND i.workspaceId = :workspaceId
        GROUP BY i.sourceId
        """,
    )
    fun readPerSource(@Param("workspaceId") workspaceId: Long, @Param("user") user: String): List<Array<Any>>

    @Modifying
    @Query("DELETE FROM FeedItemState s WHERE s.id.itemId IN :ids")
    fun deleteByItemIds(@Param("ids") ids: Collection<Long>): Int
}

interface FeedItemSummaryRepository : JpaRepository<FeedItemSummary, Long> {
    fun findByItemIdAndAnsweredByAndLanguageAndDepth(itemId: Long, answeredBy: String, language: String, depth: FeedSummaryDepth): FeedItemSummary?

    @Modifying
    @Query("DELETE FROM FeedItemSummary s WHERE s.itemId IN :ids")
    fun deleteByItemIds(@Param("ids") ids: Collection<Long>): Int
}

/**
 * The choices an RSS source's Edit dialog offers for how often the clock reads
 * it again (`FeedUpdateEvery`), and the minutes each is kept as. A list rather
 * than a free number, so a source cannot be set to be read every second.
 */
enum class FeedUpdateEvery(val minutes: Int?) {
    DEFAULT(null),
    MINUTES_15(15),
    MINUTES_30(30),
    HOUR(60),
    HOURS_6(360),
    DAY(1440),
    OFF(0),
    ;

    companion object {
        /** What a stored number reads as; a number no choice keeps (none should be) reads as the default. */
        fun of(minutes: Int?): FeedUpdateEvery = entries.firstOrNull { it.minutes == minutes } ?: DEFAULT
    }
}

/**
 * How long a summary is (`FeedSummaryDepth`), chosen beside the model picker:
 * what the prompt asks for, and part of what a summary is kept under.
 */
enum class FeedSummaryDepth(
    /** What an article's summary is asked to be. */
    val article: String,
    /** What a digest of the list is asked to be. */
    val digest: String,
) {
    GIST(
        "in one or two sentences saying what it says and why it matters",
        "in one or two sentences saying what the items are about",
    ),
    BRIEF(
        "in one short paragraph, or three bullet points, covering what it says and why it matters",
        "in one short paragraph, or three bullet points, grouping related items and leading with what matters most",
    ),
    DETAILED(
        "in a few short paragraphs or bullet points covering what it says and why it matters",
        "as a short digest, grouping related items and leading with what matters most",
    ),
    /**
     * Written to be heard: the article retold as a radio news item, which the
     * reading pane's Listen as a bulletin reads aloud with the workspace's
     * speech model. Plain spoken sentences - a list or a heading read aloud is
     * noise - and kept like any other summary, so it is written once.
     */
    BULLETIN(
        "as a radio news item to be read aloud by a presenter: about a minute and a half of spoken prose, " +
            "opening with the news in one sentence, then what happened, who is involved and why it matters, " +
            "naming the source once. Plain sentences only - no Markdown, no lists, no headings, no links, " +
            "no stage directions - and numbers written the way they are said",
        "as a short radio news roundup to be read aloud by a presenter: a sentence of welcome, then the " +
            "stories that matter most, each in two or three spoken sentences, joined as a presenter would. " +
            "Plain sentences only - no Markdown, no lists, no headings, no links, no stage directions",
    ),
    ;

    /** Whether it is written to be heard rather than read: no Markdown asked for. */
    val spoken: Boolean get() = this == BULLETIN
}
