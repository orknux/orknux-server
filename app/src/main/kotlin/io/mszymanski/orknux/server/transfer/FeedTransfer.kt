package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.server.feed.FeedItem
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedItemState
import io.mszymanski.orknux.server.feed.FeedItemStateId
import io.mszymanski.orknux.server.feed.FeedItemStateRepository
import io.mszymanski.orknux.server.feed.FeedLemmy
import io.mszymanski.orknux.server.feed.FeedLemmySort
import io.mszymanski.orknux.server.feed.FeedMastodon
import io.mszymanski.orknux.server.feed.FeedMastodonTimeline
import io.mszymanski.orknux.server.feed.FeedPeertube
import io.mszymanski.orknux.server.feed.FeedPeertubeListing
import io.mszymanski.orknux.server.feed.FeedPixelfed
import io.mszymanski.orknux.server.feed.FeedSource
import io.mszymanski.orknux.server.feed.FeedSourceInvalidException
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
 * Mastodon or Lemmy listing, or the workflow it uses, by name - and with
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
    private val assignments: WorkspaceWorkflowRepository,
    private val lists: io.mszymanski.orknux.server.feed.FeedListRepository,
    private val placements: io.mszymanski.orknux.server.feed.FeedListSourceRepository,
    private val policy: io.mszymanski.orknux.server.feed.FeedPolicy,
) {

    /**
     * Where one person kept a source: the list's name, whether it was their
     * default one, and whether they had it folded. A list travels with the
     * sources in it; one with nothing in it is not carried, and a person's
     * default list is made again, named after them, when they first open Feeds.
     */
    data class Placement(val user: String, val list: String, val isDefault: Boolean, val collapsed: Boolean, val shared: Boolean = false)

    /** Who had read an entry, whether they bookmarked it, and where they stopped in it where it is a podcast episode. */
    data class State(val user: String, val readAt: OffsetDateTime?, val bookmarked: Boolean, val position: Int? = null)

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
        /** A podcast episode's audio, as the item held it; a file from before podcasts carries none. */
        val media: io.mszymanski.orknux.server.feed.FeedMedia? = null,
        /** Whether its server marks it NSFW; a file from before carries none. */
        val sensitive: Boolean = false,
    )

    /** One source, as it travels. */
    data class Source(
        val kind: FeedSourceKind,
        val name: String,
        val url: String?,
        val siteUrl: String?,
        val workflow: String?,
        val fetchMinutes: Int?,
        val searchQuery: String?,
        val searchNews: Boolean,
        /** A MASTODON, LEMMY, PIXELFED, PEERTUBE or PIEFED source's server, and the hashtag, account, community, channel or tag on it. */
        val fediverseInstance: String?,
        val fediverseTarget: String?,
        val mastodonTimeline: FeedMastodonTimeline?,
        val lemmySort: FeedLemmySort?,
        /** What a PEERTUBE source lists; a file from before PeerTube carries none. */
        val peertubeListing: FeedPeertubeListing? = null,
        /** What on its server a LEMMY or PIEFED source reads, and whether it reads posts marked NSFW; a file from before carries neither, and read a community. */
        val lemmyReads: io.mszymanski.orknux.server.feed.FeedLemmyReads? = null,
        val fediverseSensitive: Boolean = false,
        val createdBy: String,
        val items: List<Item>,
        /**
         * Whether everybody in the workspace saw it. Every source travels -
         * a copy or an export is the whole workspace, as its chats are - and
         * arrives as private or as shared as it was. A file from before the
         * choice carries none and was a server where every source was shared.
         */
        val shared: Boolean = true,
        /** Where each person had put it in their lists. */
        val placements: List<Placement> = emptyList(),
    )

    /** Every source in [workspaceId], by name, with its entries newest first. */
    fun read(workspaceId: Long): List<Source> {
        val workflowNames = assignments.findByWorkspaceId(workspaceId, Pageable.unpaged()).content
            .associate { it.workflow.id to it.workflow.name }
        val listed = lists.findByWorkspaceId(workspaceId).associateBy { it.id }
        val all = sources.findByWorkspaceIdOrderByNameAsc(workspaceId)
        val placed = all.mapNotNull { it.id }.chunked(500).flatMap { placements.findByIdSourceIdIn(it) }.groupBy { it.id.sourceId }
        return all.map { source ->
            val held = items.findBySourceIdOrderByPublishedAtDescIdDesc(requireNotNull(source.id))
            val byItem = held.mapNotNull { it.id }.chunked(500).flatMap { states.findByIdItemIdIn(it) }.groupBy { it.id.itemId }
            Source(
                kind = source.kind,
                name = source.name,
                url = source.url,
                siteUrl = source.siteUrl,
                workflow = source.workflowId?.let { workflowNames[it] },
                fetchMinutes = source.fetchMinutes,
                searchQuery = source.searchQuery,
                searchNews = source.searchNews,
                fediverseInstance = source.fediverseInstance,
                fediverseTarget = source.fediverseTarget,
                mastodonTimeline = source.mastodonTimeline,
                lemmySort = source.lemmySort,
                peertubeListing = source.peertubeListing,
                lemmyReads = source.lemmyReads,
                fediverseSensitive = source.fediverseSensitive,
                createdBy = source.createdBy,
                shared = source.shared,
                placements = placed[source.id].orEmpty().mapNotNull { at ->
                    listed[at.listId]?.let { Placement(at.id.userName, it.name, it.isDefault, it.collapsed, it.shared) }
                }.let { put ->
                    // Where its adder put it nowhere it sits in their default list, which decides who sees it: carried as a place too.
                    if (put.any { it.user == source.createdBy }) {
                        put
                    } else {
                        put + listOfNotNull(
                            listed.values.firstOrNull { it.isDefault && it.userName == source.createdBy }
                                ?.let { Placement(source.createdBy, it.name, true, it.collapsed, it.shared) },
                        )
                    }
                },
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
                        states = byItem[item.id].orEmpty().map { State(it.id.userName, it.readAt, it.bookmarked, it.positionSeconds) },
                        media = item.mediaUrl?.let { url ->
                            io.mszymanski.orknux.server.feed.FeedMedia(
                                url, item.mediaType, item.mediaBytes, item.durationSeconds, item.episode, item.season, item.explicitContent,
                            )
                        },
                        sensitive = item.sensitive,
                    )
                },
            )
        }
    }

    /**
     * [given] written into [into]. A workflow source whose workflow did not
     * come cannot read anything and is left out, and so is a Reddit source,
     * which nothing reads any more. Each is said once in [notes]. Read marks and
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
            if (source.kind == FeedSourceKind.REDDIT) {
                notes += "the feed ${source.name} was left out: Reddit is no longer read"
                return@forEach
            }
            /*
             * What it reads, read as the screen reads it before keeping a
             * source. A file is anybody's JSON: a Mastodon source with no
             * timeline met the table's CHECK, and the refusal undid the whole
             * import rather than leaving this one source out.
             */
            val reads = try {
                readsOf(source)
            } catch (wrong: FeedSourceInvalidException) {
                notes += "the feed ${source.name} was left out: ${wrong.message}"
                return@forEach
            }
            /*
             * A copy or an import is a door like Add: a source the
             * installation's feed policy refuses is left out and said, as a
             * Reddit one is, rather than arriving stopped.
             */
            policy.verdict(
                io.mszymanski.orknux.server.feed.FeedPolicySubject(source.kind, source.url, reads.instance, reads.target),
            ).message?.let { blocked ->
                notes += "the feed ${source.name} was left out: ${blocked.replaceFirstChar { it.lowercase() }}"
                return@forEach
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
                    fediverseInstance = reads.instance,
                    fediverseTarget = reads.target,
                    mastodonTimeline = reads.timeline,
                    lemmySort = reads.sort,
                    peertubeListing = reads.listing,
                    lemmyReads = reads.lemmyReads,
                    fediverseSensitive = reads.sensitive,
                    createdBy = ownerOf(source.createdBy, by),
                    shared = source.shared,
                ),
            )
            val owner = ownerOf(source.createdBy, by)
            /*
             * A source is as visible as the list its adder keeps it in. A file
             * from before lists carries no place but says shared: it goes in
             * its adder's Shared feeds, as the upgrade put such sources, so it
             * is still seen by everybody.
             */
            val carried = source.placements.distinctBy { ownerOf(it.user, by) }
                .let { put -> if (source.shared && put.none { ownerOf(it.user, by) == owner }) put + Placement(source.createdBy, LEGACY_LIST, false, false, true) else put }
            carried.forEach { at ->
                val user = ownerOf(at.user, by)
                val list = listIn(into, user, at)
                if (user == owner && list.shared != made.shared) {
                    made.shared = list.shared
                    sources.save(made)
                }
                // A default list is where an unplaced source sits already; a row would say nothing more.
                if (!list.isDefault) {
                    placements.save(
                        io.mszymanski.orknux.server.feed.FeedListSource(
                            io.mszymanski.orknux.server.feed.FeedListSourceId(user, requireNotNull(made.id)),
                            requireNotNull(list.id),
                        ),
                    )
                }
            }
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
                        mediaUrl = item.media?.url,
                        mediaType = item.media?.type,
                        mediaBytes = item.media?.bytes,
                        durationSeconds = item.media?.durationSeconds,
                        episode = item.media?.episode,
                        season = item.media?.season,
                        explicitContent = item.media?.explicit,
                        sensitive = item.sensitive,
                    ).also { it.type = io.mszymanski.orknux.server.feed.FeedItemTypes.of(it, made.kind) },
                )
                item.states.distinctBy { ownerOf(it.user, by) }.forEach { state ->
                    states.save(
                        FeedItemState(
                            id = FeedItemStateId(requireNotNull(saved.id), ownerOf(state.user, by)),
                            readAt = state.readAt,
                            bookmarked = state.bookmarked,
                            // A place to resume from means something only where there is audio to resume.
                            positionSeconds = state.position?.takeIf { item.media != null && it > 0 },
                        ),
                    )
                }
            }
            count += 1
        }
        return count
    }

    /** [user]'s list in [into] that [at] names - their default one, or one of theirs by name - made where there is none yet. */
    private fun listIn(into: Long, user: String, at: Placement): io.mszymanski.orknux.server.feed.FeedList {
        val held = lists.findByWorkspaceIdAndUserName(into, user)
        return held.firstOrNull { if (at.isDefault) it.isDefault else !it.isDefault && it.name == at.list }
            ?: lists.save(io.mszymanski.orknux.server.feed.FeedList(workspaceId = into, userName = user, name = at.list, isDefault = at.isDefault, collapsed = at.collapsed, shared = at.shared))
    }

    /** What a fediverse source reads, as it is kept; nothing for the other kinds. */
    private data class Reads(
        val instance: String? = null,
        val target: String? = null,
        val timeline: FeedMastodonTimeline? = null,
        val sort: FeedLemmySort? = null,
        val listing: FeedPeertubeListing? = null,
        val lemmyReads: io.mszymanski.orknux.server.feed.FeedLemmyReads? = null,
        val sensitive: Boolean = false,
    )

    /**
     * What [source] reads, made what the table will hold, or
     * [FeedSourceInvalidException] saying what it lacks. A Mastodon, Lemmy,
     * Pixelfed or PeerTube source goes through the same reading of a server and a timeline or
     * community that adding one does; the others need what their kind reads.
     */
    private fun readsOf(source: Source): Reads = when (source.kind) {
        FeedSourceKind.MASTODON -> FeedMastodon.listingOf(source.fediverseInstance, source.mastodonTimeline, source.fediverseTarget)
            .let { Reads(instance = it.instance, target = it.target, timeline = it.timeline) }
        FeedSourceKind.LEMMY, FeedSourceKind.PIEFED -> FeedLemmy.listingOf(source.fediverseInstance, source.fediverseTarget, source.lemmySort, source.kind, source.lemmyReads, source.fediverseSensitive)
            .let { Reads(instance = it.instance, target = it.community, sort = it.sort, lemmyReads = it.reads, sensitive = it.sensitive) }
        FeedSourceKind.PIXELFED -> FeedPixelfed.listingOf(source.fediverseInstance, source.mastodonTimeline, source.fediverseTarget)
            .let { Reads(instance = it.instance, target = it.target, timeline = it.timeline) }
        FeedSourceKind.PEERTUBE -> FeedPeertube.listingOf(source.fediverseInstance, source.peertubeListing, source.fediverseTarget)
            .let { Reads(instance = it.instance, target = it.target, listing = it.listing) }
        FeedSourceKind.RSS -> if (source.url.isNullOrBlank()) throw FeedSourceInvalidException("it has no address to read") else Reads()
        FeedSourceKind.SEARCH -> if (source.searchQuery.isNullOrBlank()) throw FeedSourceInvalidException("it has nothing to search for") else Reads()
        FeedSourceKind.WORKFLOW, FeedSourceKind.REDDIT -> Reads()
    }

    companion object {
        /** The shared list the upgrade made each adder of a source the whole workspace saw before lists: V738. */
        const val LEGACY_LIST = "Shared feeds"

        /**
         * Who something belongs to here: as it was, unless it was the
         * open-access user's - a server nobody signs in to - whose things
         * become those of the person bringing them in, who would otherwise
         * never see them.
         */
        fun ownerOf(owner: String, by: String): String = if (owner == OPEN_ACCESS_USERNAME) by else owner
    }
}
