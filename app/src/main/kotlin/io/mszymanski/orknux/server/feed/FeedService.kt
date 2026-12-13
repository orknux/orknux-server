package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.workflow.execution.ExecutionStatus
import io.mszymanski.orknux.workflow.execution.RunEnded
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** A workflow's output that is not a list of feed items, in words. */
class FeedOutputInvalidException(reason: String) : RuntimeException(reason)

/**
 * Reading sources into items: an RSS source by fetching it, a search, Mastodon,
 * Lemmy, Pixelfed or PeerTube source by asking for what it lists now, a workflow source by reading
 * what a run of its workflow returned.
 *
 * Both end in [merge], which is the one rule for what arriving twice means: an
 * entry is matched to the item already held by its guid and updated, never
 * listed again, and a source past its Tunable cap loses its oldest items.
 *
 * Nothing here checks who is asking - the clock and a finished run have nobody
 * behind them; [FeedAPI] checks access before it calls in, as the module rule
 * has every controller do.
 */
@Service
class FeedService(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val states: FeedItemStateRepository,
    private val summaries: FeedItemSummaryRepository,
    private val reader: FeedReader,
    private val searches: FeedSearches,
    private val mastodon: FeedMastodon,
    private val lemmy: FeedLemmy,
    private val pixelfed: FeedPixelfed,
    private val peertube: FeedPeertube,
    private val executions: WorkflowExecutionRepository,
    private val mapper: ObjectMapper,
    transactions: PlatformTransactionManager,
    private val tuning: Tuning = Tuning.DEFAULTS,
    /** The installation's feed policy: a source it stops is not read, by the clock or by anybody. */
    private val policy: FeedPolicy? = null,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Its own transaction: a feed that fails to merge must not roll back whatever called it, a run's ending least of all. */
    private val alone = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /**
     * Fetches an RSS source and merges what it holds. The fetch happens outside
     * any transaction - a slow feed must not hold the database's one writer on
     * SQLite - and the merge in one of its own. A failure is written on the
     * source rather than thrown: the clock has nobody to tell.
     */
    fun fetch(sourceId: Long): FeedSource? {
        val source = sources.findByIdOrNull(sourceId) ?: return null
        /*
         * Stopped by the installation's feed policy: not asked, and nothing
         * written on it - its row says why from the policy itself
         * ([FeedSourceBlockView]), so lifting the rule needs nothing undone.
         */
        if (policy?.verdict(FeedPolicySubject.of(source))?.allowed == false) return source
        if (source.kind == FeedSourceKind.SEARCH) return search(source)
        if (source.kind == FeedSourceKind.MASTODON) return posts(source) { mastodon.entries(FeedMastodon.listingOf(source)) }
        if (source.kind == FeedSourceKind.LEMMY || source.kind == FeedSourceKind.PIEFED) return posts(source) { lemmy.entries(FeedLemmy.listingOf(source)) }
        if (source.kind == FeedSourceKind.PIXELFED) return posts(source) { pixelfed.entries(FeedPixelfed.listingOf(source)) }
        if (source.kind == FeedSourceKind.PEERTUBE) return posts(source) { peertube.entries(FeedPeertube.listingOf(source)) }
        // Reddit is no longer read; the source keeps what it read and says why (REDDIT_RETIRED).
        if (source.kind == FeedSourceKind.REDDIT) return source
        if (source.kind != FeedSourceKind.RSS) return source
        val url = source.url ?: return source
        val read = runCatching { reader.read(url) }
        return alone.execute {
            val held = sources.findByIdOrNull(sourceId) ?: return@execute null
            read.onSuccess { feed ->
                merge(held, feed.entries)
                if (held.siteUrl == null) held.siteUrl = feed.siteUrl?.take(FeedSource.URL_LENGTH)
                held.lastError = null
            }.onFailure { failed ->
                held.lastError = (failed.message ?: failed.javaClass.simpleName).take(FeedSource.ERROR_LENGTH)
                log.info("Feed {} not read: {}", url, failed.message)
            }
            held.lastFetchedAt = OffsetDateTime.now()
            sources.save(held)
        }
    }

    /**
     * Runs a SEARCH source's query and merges what it finds, as [fetch] reads
     * an RSS one: the search outside any transaction, the merge in its own, a
     * failure - no key, an index that refused - written on the source.
     */
    private fun search(source: FeedSource): FeedSource? {
        val id = requireNotNull(source.id)
        val query = source.searchQuery ?: return source
        val found = runCatching { searches.entries(source.workspaceId, query, source.searchNews) }
        return alone.execute {
            val held = sources.findByIdOrNull(id) ?: return@execute null
            found.onSuccess { entries ->
                merge(held, entries)
                held.lastError = null
            }.onFailure { failed ->
                held.lastError = (failed.message ?: failed.javaClass.simpleName).take(FeedSource.ERROR_LENGTH)
                log.info("Search source {} not run: {}", id, failed.message)
            }
            held.lastFetchedAt = OffsetDateTime.now()
            sources.save(held)
        }
    }

    /**
     * Reads a MASTODON, LEMMY, PIXELFED or PEERTUBE source with [read], as [search] runs a search
     * one: the server asked outside any transaction, a refusal - a server that
     * said no, or asked to wait - written on the source.
     */
    private fun posts(source: FeedSource, read: () -> List<FeedEntry>): FeedSource? {
        val id = requireNotNull(source.id)
        val found = runCatching(read)
        return alone.execute {
            val held = sources.findByIdOrNull(id) ?: return@execute null
            found.onSuccess { entries ->
                merge(held, entries)
                held.lastError = null
            }.onFailure { failed ->
                held.lastError = (failed.message ?: failed.javaClass.simpleName).take(FeedSource.ERROR_LENGTH)
                log.info("{} source {} not read: {}", held.kind, id, failed.message)
            }
            held.lastFetchedAt = OffsetDateTime.now()
            sources.save(held)
        }
    }

    /** Every RSS, search, Mastodon, Lemmy, Pixelfed and PeerTube source whose interval has passed; what the clock calls. */
    fun tick() {
        val now = OffsetDateTime.now()
        CLOCKED.flatMap { sources.findByKind(it) }
            .filter { isDue(it, now) }
            .forEach { source -> runCatching { fetch(requireNotNull(source.id)) }.onFailure { log.warn("Feed {} could not be read", source.id, it) } }
    }

    /**
     * Whether the clock should read [source] at [now]: its own interval, or the
     * installation's where it chose none; never where it is set to Off, which
     * leaves it to Refresh. A source never read is due at once.
     */
    fun isDue(source: FeedSource, now: OffsetDateTime): Boolean {
        // A workflow source is read when a run of it ends, on the workflow's own schedule; a Reddit one is not read at all.
        if (source.kind !in CLOCKED) return false
        val minutes = source.fetchMinutes ?: tuning[Tunable.FEED_FETCH_MINUTES]
        if (minutes <= 0) return false
        val last = source.lastFetchedAt ?: return true
        return !last.isAfter(now.minusMinutes(minutes.toLong()))
    }

    /**
     * A run finished: where its workflow feeds a source in its workspace, what
     * it returned becomes that source's items. After the run's own transaction,
     * so a merge that fails cannot fail the run.
     */
    @TransactionalEventListener(fallbackExecution = true)
    fun ended(event: RunEnded) {
        runCatching {
            alone.executeWithoutResult {
                val run = executions.findByIdOrNull(event.executionId) ?: return@executeWithoutResult
                if (run.status != ExecutionStatus.COMPLETED) return@executeWithoutResult
                sources.findByWorkflowId(run.workflowId)
                    .filter { it.workspaceId == run.workspaceId && it.kind == FeedSourceKind.WORKFLOW }
                    .forEach { source -> fromOutput(source, run.output) }
            }
        }.onFailure { log.warn("Could not read run {} into its feed", event.executionId, it) }
    }

    /** Merges a run's output into [source], or writes on it why that output is not a list of items. */
    fun fromOutput(source: FeedSource, output: String?) {
        source.lastFetchedAt = OffsetDateTime.now()
        try {
            if (output.isNullOrBlank()) {
                throw FeedOutputInvalidException(
                    "The run returned nothing. Mark the node whose answer is the list of items as the workflow's output.",
                )
            }
            merge(source, entriesOf(output))
            source.lastError = null
        } catch (invalid: FeedOutputInvalidException) {
            source.lastError = invalid.message?.take(FeedSource.ERROR_LENGTH)
        }
        sources.save(source)
    }

    /**
     * The items a workflow returned. The contract, which the template's prompt
     * states and the manual repeats: a JSON array of objects, or an object
     * holding one under `items`, each with at least a `title`; and optionally
     * `link` (or `url`), `summary` (or `description`), `content`, `published`
     * (ISO-8601, a date, or epoch seconds), `author`, `image` and `id` (or
     * `guid`). A model's answer often comes in a fenced block or after a
     * sentence, so the JSON is looked for rather than required to be the whole.
     */
    fun entriesOf(output: String): List<FeedEntry> {
        val json = jsonIn(output) ?: throw FeedOutputInvalidException(
            "The workflow's output is not JSON. It has to be a list of items, each with at least a title.",
        )
        val list = when {
            json.isArray -> json
            json.isObject && json.path("items").isArray -> json.path("items")
            else -> throw FeedOutputInvalidException(
                "The workflow's output is not a list of items: it has to be a JSON array, or an object with an \"items\" array.",
            )
        }
        val now = OffsetDateTime.now()
        val entries = list.values().mapIndexedNotNull { index, node ->
            if (!node.isObject) return@mapIndexedNotNull null
            val title = text(node, "title") ?: return@mapIndexedNotNull null
            val link = (text(node, "link") ?: text(node, "url"))?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            val content = text(node, "content")
            FeedEntry(
                guid = FeedText.guidOf(text(node, "id") ?: text(node, "guid"), link, title),
                title = FeedText.clip(FeedText.plain(title), FeedItem.TITLE_LENGTH),
                link = link?.take(FeedSource.URL_LENGTH),
                summary = (text(node, "summary") ?: text(node, "description"))?.let { FeedText.clip(FeedText.plain(it), FeedText.SUMMARY_LENGTH) },
                content = content?.let { FeedText.sanitize(if (it.contains('<')) it else htmlOf(it), link ?: "https://invalid/") },
                author = text(node, "author")?.take(FeedItem.AUTHOR_LENGTH),
                imageUrl = text(node, "image")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.take(FeedSource.URL_LENGTH),
                // Kept in the order given where the output says no dates: a second apart, the first newest.
                publishedAt = dateOf(node.path("published")) ?: dateOf(node.path("date")) ?: now.minusSeconds(index.toLong()),
            )
        }
        if (entries.isEmpty() && !list.isEmpty) {
            throw FeedOutputInvalidException("None of the ${list.size()} items the workflow returned has a title, so none could be listed.")
        }
        return entries
    }

    /**
     * Matches [entries] to the items [source] holds by guid: an item seen
     * before is updated where the source changed it, a new one is added, and
     * none is ever listed twice. Then the oldest beyond the cap go, with what
     * anybody had read or bookmarked of them and the summaries kept for them.
     * Answers how many were new.
     */
    fun merge(source: FeedSource, entries: List<FeedEntry>): Int {
        val sourceId = requireNotNull(source.id)
        // The first of two entries sharing a guid within one read wins; a feed listing one twice is still one item.
        val unique = entries.distinctBy { it.guid }
        val held = unique.map { it.guid }.chunked(CHUNK)
            .flatMap { items.findBySourceIdAndGuidIn(sourceId, it) }
            .associateBy { it.guid }
        val now = OffsetDateTime.now()
        var added = 0
        unique.forEach { entry ->
            val item = held[entry.guid]
            if (item == null) {
                items.save(
                    FeedItem(
                        sourceId = sourceId,
                        workspaceId = source.workspaceId,
                        guid = entry.guid,
                        title = entry.title.take(FeedItem.TITLE_LENGTH),
                        link = entry.link?.take(FeedSource.URL_LENGTH),
                        summary = entry.summary,
                        content = entry.content,
                        author = entry.author,
                        imageUrl = entry.imageUrl?.take(FeedSource.URL_LENGTH),
                        publishedAt = entry.publishedAt ?: now,
                        fetchedAt = now,
                        discussionUrl = entry.discussionUrl?.take(FeedSource.URL_LENGTH),
                        points = entry.points,
                        commentCount = entry.comments,
                        sensitive = entry.sensitive,
                    ).also {
                        episodeOf(it, entry.media)
                        it.type = FeedItemTypes.of(it, source.kind)
                    },
                )
                added++
            } else {
                val changed = item.title != entry.title || item.summary != entry.summary || item.content != entry.content || item.link != entry.link
                item.title = entry.title.take(FeedItem.TITLE_LENGTH)
                item.summary = entry.summary
                item.content = entry.content
                if (item.link != entry.link) {
                    item.link = entry.link?.take(FeedSource.URL_LENGTH)
                    // The page it was read from is not the page it points at now.
                    item.article = null
                    item.articleText = null
                }
                item.author = entry.author ?: item.author
                item.imageUrl = entry.imageUrl?.take(FeedSource.URL_LENGTH) ?: item.imageUrl
                // A feed that leaves its dates out says nothing about when an item was published; the first sighting stands.
                entry.publishedAt?.let { item.publishedAt = it }
                // A post's score and comments move on every read; what was read last is what is shown.
                entry.discussionUrl?.let { item.discussionUrl = it.take(FeedSource.URL_LENGTH) }
                entry.points?.let { item.points = it }
                entry.comments?.let { item.commentCount = it }
                // A moderator may mark a post NSFW after it was first read.
                item.sensitive = entry.sensitive
                // A show that re-encodes or moves its audio says so on its next read; an episode is never taken away.
                entry.media?.let { episodeOf(item, it) }
                // A post edited into a picture post, or given its video, is listed as what it is now.
                item.type = FeedItemTypes.of(item, source.kind)
                if (changed) item.fetchedAt = now
                items.save(item)
            }
        }
        prune(sourceId)
        return added
    }

    /** What [media] says of a podcast episode, written on [item]; nothing where the entry carries no audio. */
    private fun episodeOf(item: FeedItem, media: FeedMedia?) {
        if (media == null) return
        item.mediaUrl = media.url
        item.mediaType = media.type
        item.mediaBytes = media.bytes
        item.durationSeconds = media.durationSeconds ?: item.durationSeconds
        item.episode = media.episode
        item.season = media.season
        item.explicitContent = media.explicit
    }

    /** The oldest of a source's items past the cap, and everything kept about them. */
    private fun prune(sourceId: Long) {
        val kept = tuning[Tunable.FEED_ITEMS_KEPT]
        if (items.countBySourceId(sourceId) <= kept) return
        val gone = items.findBySourceIdOrderByPublishedAtDescIdDesc(sourceId).drop(kept)
        forget(gone.mapNotNull { it.id })
        items.deleteAll(gone)
    }

    /** What is kept about these items besides themselves: read marks and summaries. */
    fun forget(ids: Collection<Long>) {
        ids.chunked(CHUNK).forEach {
            states.deleteByItemIds(it)
            summaries.deleteByItemIds(it)
        }
    }

    private fun jsonIn(output: String): JsonNode? {
        val trimmed = output.trim()
        runCatching { mapper.readTree(trimmed) }.getOrNull()?.takeIf { it.isArray || it.isObject }?.let { return it }
        // Fenced, or after a sentence: from the first bracket to its last partner.
        val fenced = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(trimmed)?.groupValues?.get(1)
        fenced?.let { inner -> runCatching { mapper.readTree(inner.trim()) }.getOrNull()?.takeIf { it.isArray || it.isObject }?.let { return it } }
        val start = trimmed.indexOfFirst { it == '[' || it == '{' }.takeIf { it >= 0 } ?: return null
        val end = trimmed.lastIndexOf(if (trimmed[start] == '[') ']' else '}').takeIf { it > start } ?: return null
        return runCatching { mapper.readTree(trimmed.substring(start, end + 1)) }.getOrNull()?.takeIf { it.isArray || it.isObject }
    }

    private fun text(node: JsonNode, field: String): String? =
        node.path(field).takeIf { it.isTextual }?.stringValue()?.trim()?.ifEmpty { null }

    private fun dateOf(node: JsonNode): OffsetDateTime? = when {
        node.isNumber -> Instant.ofEpochSecond(node.asLong()).atOffset(ZoneOffset.UTC)
        node.isTextual -> node.stringValue().trim().let { said ->
            runCatching { OffsetDateTime.parse(said) }.getOrNull()
                ?: runCatching { ZonedDateTime.parse(said, DateTimeFormatter.RFC_1123_DATE_TIME).toOffsetDateTime() }.getOrNull()
                ?: runCatching { LocalDate.parse(said).atStartOfDay().atOffset(ZoneOffset.UTC) }.getOrNull()
        }
        else -> null
    }

    private fun htmlOf(text: String): String =
        text.split(Regex("\\n\\s*\\n")).joinToString("") { "<p>${org.jsoup.nodes.Entities.escape(it.trim())}</p>" }

    /**
     * The newest items first, a page at a time; [sourceId] null is every source
     * of the workspace. [query] narrows it to the items holding every one of its
     * words, in any case, in the title, the summary, the author or the article
     * as it was read - the same newest-first pages, so the list scrolls the same.
     * [since] and [until] keep the items published in that time, [since]
     * included and [until] not, either end open when null. [among], where it
     * is given, keeps the items of those sources only - what the person asking
     * may read, or the sources of one of their lists - and none where it is empty.
     * [type] keeps the items of that [FeedItemType] only.
     */
    fun page(
        workspaceId: Long,
        sourceId: Long?,
        page: Int,
        size: Int,
        query: String? = null,
        since: OffsetDateTime? = null,
        until: OffsetDateTime? = null,
        among: Collection<Long>? = null,
        type: FeedItemType? = null,
        /** Only what this person bookmarked - the list's Pinned filter. */
        bookmarkedBy: String? = null,
    ): List<FeedItem> {
        if (among != null && among.isEmpty()) return emptyList()
        val words = wordsOf(query)
        if (words.isNotEmpty() || since != null || until != null || among != null || type != null || bookmarkedBy != null) {
            val order = Sort.by(Sort.Order.desc("publishedAt"), Sort.Order.desc("id"))
            return items.findAll(narrowed(workspaceId, sourceId, words, since, until, among, type, bookmarkedBy), PageRequest.of(page, size, order)).content
        }
        val request = PageRequest.of(page, size)
        return if (sourceId == null) {
            items.findByWorkspaceIdOrderByPublishedAtDescIdDesc(workspaceId, request)
        } else {
            items.findBySourceIdOrderByPublishedAtDescIdDesc(sourceId, request)
        }
    }

    private fun narrowed(
        workspaceId: Long,
        sourceId: Long?,
        words: List<String>,
        since: OffsetDateTime?,
        until: OffsetDateTime?,
        among: Collection<Long>?,
        type: FeedItemType?,
        bookmarkedBy: String? = null,
    ): Specification<FeedItem> =
        Specification { root, query, cb ->
            val where = mutableListOf(cb.equal(root.get<Long>("workspaceId"), workspaceId))
            sourceId?.let { where += cb.equal(root.get<Long>("sourceId"), it) }
            among?.let { where += root.get<Long>("sourceId").`in`(it) }
            type?.let {
                val typed = cb.equal(root.get<FeedItemType>("type"), it)
                // An entry not typed yet reads as news until FeedItemTypeSweep reaches it.
                where += if (it == FeedItemType.NEWS) cb.or(typed, cb.isNull(root.get<FeedItemType>("type"))) else typed
            }
            bookmarkedBy?.let { user ->
                val marked = query!!.subquery(Long::class.java)
                val state = marked.from(FeedItemState::class.java)
                val id = state.get<FeedItemStateId>("id")
                marked.select(id.get("itemId")).where(cb.equal(id.get<String>("userName"), user), cb.isTrue(state.get("bookmarked")))
                where += root.get<Long>("id").`in`(marked)
            }
            since?.let { where += cb.greaterThanOrEqualTo(root.get("publishedAt"), it) }
            until?.let { where += cb.lessThan(root.get("publishedAt"), it) }
            for (word in words) {
                val like = "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
                where += cb.or(
                    *SEARCHED.map { field -> cb.like(cb.lower(root.get<String>(field)), like, '\\') }.toTypedArray(),
                )
            }
            cb.and(*where.toTypedArray())
        }

    private companion object {
        /** The kinds the clock reads: those somebody else publishes, and a search. */
        val CLOCKED = listOf(FeedSourceKind.RSS, FeedSourceKind.SEARCH, FeedSourceKind.MASTODON, FeedSourceKind.LEMMY, FeedSourceKind.PIXELFED, FeedSourceKind.PEERTUBE, FeedSourceKind.PIEFED)

        /** What a search looks in: what the list shows of an item, and the article once it was read. */
        val SEARCHED = listOf("title", "summary", "author", "articleText")

        /** A search's words, lower case; at most a handful, so a pasted paragraph is not a query of a hundred LIKEs. */
        fun wordsOf(query: String?): List<String> =
            query.orEmpty().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct().take(8)

        /** How many guids one IN clause carries; SQLite's limit on parameters is the reason there is one. */
        const val CHUNK = 500
    }
}
