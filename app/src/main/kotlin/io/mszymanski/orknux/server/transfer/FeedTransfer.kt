package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.feed.FeedItem
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedItemState
import io.mszymanski.orknux.server.feed.FeedItemStateId
import io.mszymanski.orknux.server.feed.FeedItemStateRepository
import io.mszymanski.orknux.server.feed.FeedRedditSort
import io.mszymanski.orknux.server.feed.FeedRedditTime
import io.mszymanski.orknux.server.feed.FeedSource
import io.mszymanski.orknux.server.feed.FeedSourceKind
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.security.OPEN_ACCESS_USERNAME
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * A workspace's feeds, carried to another workspace: by a copy, or in an
 * export file and back. The Feeds part of either.
 *
 * Each source travels with what it reads - its address, its search, its
 * Reddit listing, or the workflow and connection it uses, by name - and with
 * the entries it has already read, so the list arrives as it was rather than
 * as whatever the publisher still carries today; each entry with who had read
 * it and who bookmarked it. What does not travel is what is fetched or written
 * again the first time it is wanted: an entry's extracted article and its
 * summaries.
 */
@Component
class FeedTransfer(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val states: FeedItemStateRepository,
    private val connections: WorkspaceConnectionRepository,
    private val assignments: WorkspaceWorkflowRepository,
) {

    /** Who had read an entry, and whether they bookmarked it. */
    data class State(val user: String, val readAt: OffsetDateTime?, val bookmarked: Boolean)

    /** One entry, as it travels. */
    data class Item(
        val guid: String,
        val title: String,
        val link: String?,
        val summary: String?,
        val content: String?,
        val author: String?,
        val imageUrl: String?,
        val publishedAt: OffsetDateTime,
        val discussionUrl: String?,
        val points: Int?,
        val commentCount: Int?,
        val states: List<State>,
    )

    /** One source, as it travels. */
    data class Source(
        val kind: FeedSourceKind,
        val name: String,
        val url: String?,
        val siteUrl: String?,
        val workflow: String?,
        val connection: String?,
        val fetchMinutes: Int?,
        val searchQuery: String?,
        val searchNews: Boolean,
        val redditTarget: String?,
        val redditQuery: String?,
        val redditSort: FeedRedditSort?,
        val redditTime: FeedRedditTime?,
        val redditNsfw: Boolean,
        val createdBy: String,
        val items: List<Item>,
    )

    /** Every source in [workspaceId], by name, with its entries newest first. */
    fun read(workspaceId: Long): List<Source> {
        val workflowNames = assignments.findByWorkspaceId(workspaceId, Pageable.unpaged()).content
            .associate { it.workflow.id to it.workflow.name }
        return sources.findByWorkspaceIdOrderByNameAsc(workspaceId).map { source ->
            val held = items.findBySourceIdOrderByPublishedAtDescIdDesc(requireNotNull(source.id))
            val byItem = held.mapNotNull { it.id }.chunked(500).flatMap { states.findByIdItemIdIn(it) }.groupBy { it.id.itemId }
            Source(
                kind = source.kind,
                name = source.name,
                url = source.url,
                siteUrl = source.siteUrl,
                workflow = source.workflowId?.let { workflowNames[it] },
                connection = source.connectionId?.let { connections.findById(it).orElse(null)?.name },
                fetchMinutes = source.fetchMinutes,
                searchQuery = source.searchQuery,
                searchNews = source.searchNews,
                redditTarget = source.redditTarget,
                redditQuery = source.redditQuery,
                redditSort = source.redditSort,
                redditTime = source.redditTime,
                redditNsfw = source.redditNsfw,
                createdBy = source.createdBy,
                items = held.map { item ->
                    Item(
                        guid = item.guid,
                        title = item.title,
                        link = item.link,
                        summary = item.summary,
                        content = item.content,
                        author = item.author,
                        imageUrl = item.imageUrl,
                        publishedAt = item.publishedAt,
                        discussionUrl = item.discussionUrl,
                        points = item.points,
                        commentCount = item.commentCount,
                        states = byItem[item.id].orEmpty().map { State(it.id.userName, it.readAt, it.bookmarked) },
                    )
                },
            )
        }
    }

    /**
     * [given] written into [into]. A workflow source whose workflow did not
     * come cannot read anything and is left out; a source whose connection did
     * not come arrives without it. Each is said once in [notes]. Read marks and
     * bookmarks of the open-access user - a server nobody signs in to - become
     * [by]'s, so the person importing them sees them as theirs.
     *
     * @return how many sources were written.
     */
    fun write(into: Long, given: List<Source>, by: String, notes: MutableList<String>): Int {
        val workflowIds = assignments.findByWorkspaceId(into, Pageable.unpaged()).content
            .associate { it.workflow.name to it.workflow.id }
        var count = 0
        given.forEach { source ->
            val workflowId = source.workflow?.let { workflowIds[it] }
            if (source.kind == FeedSourceKind.WORKFLOW && workflowId == null) {
                notes += "the feed ${source.name} was left out: its workflow ${source.workflow ?: "?"} did not come"
                return@forEach
            }
            val connectionId = source.connection?.let { connections.findByWorkspaceIdAndName(into, it)?.id }
            if (source.connection != null && connectionId == null) {
                notes += "the feed ${source.name} came without its connection ${source.connection}, which did not come"
            }
            val made = sources.save(
                FeedSource(
                    workspaceId = into,
                    kind = source.kind,
                    name = source.name,
                    url = source.url,
                    siteUrl = source.siteUrl,
                    workflowId = workflowId,
                    fetchMinutes = source.fetchMinutes,
                    searchQuery = source.searchQuery,
                    searchNews = source.searchNews,
                    redditTarget = source.redditTarget,
                    redditQuery = source.redditQuery,
                    redditSort = source.redditSort,
                    redditTime = source.redditTime,
                    redditNsfw = source.redditNsfw,
                    connectionId = connectionId,
                    createdBy = ownerOf(source.createdBy, by),
                ),
            )
            source.items.distinctBy { it.guid }.forEach { item ->
                val saved = items.save(
                    FeedItem(
                        sourceId = requireNotNull(made.id),
                        workspaceId = into,
                        guid = item.guid,
                        title = item.title,
                        link = item.link,
                        summary = item.summary,
                        content = item.content,
                        author = item.author,
                        imageUrl = item.imageUrl,
                        publishedAt = item.publishedAt,
                        discussionUrl = item.discussionUrl,
                        points = item.points,
                        commentCount = item.commentCount,
                    ),
                )
                item.states.distinctBy { ownerOf(it.user, by) }.forEach { state ->
                    states.save(
                        FeedItemState(
                            id = FeedItemStateId(requireNotNull(saved.id), ownerOf(state.user, by)),
                            readAt = state.readAt,
                            bookmarked = state.bookmarked,
                        ),
                    )
                }
            }
            count += 1
        }
        return count
    }

    companion object {
        /**
         * Who something belongs to here: as it was, unless it was the
         * open-access user's - a server nobody signs in to - whose things
         * become those of the person bringing them in, who would otherwise
         * never see them.
         */
        fun ownerOf(owner: String, by: String): String = if (owner == OPEN_ACCESS_USERNAME) by else owner
    }
}
