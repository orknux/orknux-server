package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.ActingIn
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.workflow.execution.ExecutionService
import io.mszymanski.orknux.workflow.execution.ExecutionTrigger
import io.mszymanski.orknux.workflow.execution.StartExecutionInput
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Explore -> Feeds: a workspace's sources and their items, and the one door
 * every change to them comes through.
 *
 * Anybody who can see the workspace may read its feeds and add to them, as
 * anybody may draw a diagram in it. Adding, renaming and removing a source is
 * the workspace's business and goes in its audit log; reading, bookmarking and
 * summarizing are a person's own and do not.
 *
 * Nothing that reaches the network - fetching a feed, an article, asking a
 * model - happens inside a transaction: on SQLite that would hold the
 * database's one writer for as long as somebody else's server took to answer.
 */
@Controller
class FeedAPI(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val states: FeedItemStateRepository,
    private val summaries: FeedItemSummaryRepository,
    private val service: FeedService,
    private val reader: FeedReader,
    private val articles: FeedArticles,
    private val workflows: FeedWorkflows,
    private val summarizer: FeedSummaries,
    private val runs: ExecutionService,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    transactions: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactions)

    // ---- Sources ----

    @QueryMapping
    fun feedSources(@Argument workspaceId: Long): List<FeedSourceView> {
        access.requireVisible(workspaceId)
        return views(workspaceId, sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
    }

    @MutationMapping
    fun addFeedSource(@Argument input: AddFeedSourceInput): FeedSourceView {
        access.requireVisible(input.workspaceId)
        val made = when (input.kind) {
            FeedSourceKind.RSS -> {
                val given = input.url?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("An RSS source needs the feed's address")
                // Read before anything is kept: an address that is not a feed is refused here, where somebody can fix it.
                val feed = reader.read(given)
                writing.execute {
                    sources.findByWorkspaceIdAndUrl(input.workspaceId, feed.url)?.let { throw FeedSourceTakenException(it.name) }
                    val source = sources.save(
                        FeedSource(
                            workspaceId = input.workspaceId,
                            kind = FeedSourceKind.RSS,
                            name = nameOf(input.name ?: feed.title ?: hostOf(feed.url)),
                            url = feed.url.take(FeedSource.URL_LENGTH),
                            siteUrl = feed.siteUrl?.take(FeedSource.URL_LENGTH),
                            lastFetchedAt = OffsetDateTime.now(),
                            createdBy = who(),
                        ),
                    )
                    service.merge(source, feed.entries)
                    source
                }!!
            }
            FeedSourceKind.WORKFLOW -> writing.execute {
                val workflowId = input.workflowId ?: throw FeedSourceInvalidException("A workflow source needs a workflow")
                val assigned = workflows.assigned(input.workspaceId, workflowId) ?: throw FeedWorkflowNotFoundException(workflowId)
                sources.findByWorkspaceIdAndWorkflowId(input.workspaceId, workflowId)?.let { throw FeedSourceTakenException(it.name) }
                sources.save(
                    FeedSource(
                        workspaceId = input.workspaceId,
                        kind = FeedSourceKind.WORKFLOW,
                        name = nameOf(input.name ?: assigned.workflow.name),
                        workflowId = workflowId,
                        createdBy = who(),
                    ),
                )
            }!!
        }
        audit.record(input.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Feed source ${made.name} added")
        return view(made)
    }

    @MutationMapping
    fun renameFeedSource(@Argument id: Long, @Argument name: String): FeedSourceView {
        val renamed = writing.execute {
            val held = source(id)
            val was = held.name
            held.name = nameOf(name)
            if (held.name != was) audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Feed source $was renamed to ${held.name}")
            sources.save(held)
        }!!
        return view(renamed)
    }

    @MutationMapping
    fun deleteFeedSource(@Argument id: Long): Boolean {
        writing.executeWithoutResult {
            val held = source(id)
            val ids = items.idsOf(requireNotNull(held.id))
            service.forget(ids)
            items.deleteAllById(ids)
            sources.delete(held)
            audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Feed source ${held.name} removed")
        }
        return true
    }

    /**
     * Reads a source now. An RSS source is fetched and merged before this
     * answers. A workflow source starts a run of its workflow's draft - a
     * person pressing Refresh is running it by hand, as Run on the workflow's
     * page does - and its items arrive when that run finishes: at once on the
     * inline engine, when Temporal gets to it otherwise.
     */
    @MutationMapping
    fun refreshFeedSource(@Argument id: Long): FeedSourceView {
        val held = source(id)
        when (held.kind) {
            FeedSourceKind.RSS -> service.fetch(id)
            FeedSourceKind.WORKFLOW -> {
                val workflowId = held.workflowId ?: throw FeedWorkflowNotFoundException(0)
                workflows.assigned(held.workspaceId, workflowId) ?: throw FeedWorkflowNotFoundException(workflowId)
                runs.startExecution(
                    StartExecutionInput(workspaceId = held.workspaceId, workflowId = workflowId, trigger = ExecutionTrigger.MANUAL),
                )
                audit.record(held.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Workflow run started for feed ${held.name}")
            }
        }
        return view(sources.findByIdOrNull(id) ?: held)
    }

    @MutationMapping
    fun refreshFeeds(@Argument workspaceId: Long): List<FeedSourceView> {
        access.requireVisible(workspaceId)
        sources.findByWorkspaceIdOrderByNameAsc(workspaceId).filter { it.kind == FeedSourceKind.RSS }
            .forEach { service.fetch(requireNotNull(it.id)) }
        return views(workspaceId, sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
    }

    /** A template workflow and a source reading it; see [FeedWorkflows.create]. */
    @MutationMapping
    fun createFeedWorkflow(@Argument workspaceId: Long, @Argument name: String, @Argument topic: String?): FeedSourceView {
        access.requireVisible(workspaceId)
        val called = nameOf(name)
        val made = writing.execute {
            if (workflows.nameTaken(workspaceId, called)) throw FeedSourceInvalidException("A workflow called $called already exists")
            val assignment = workflows.create(workspaceId, called, topic)
            sources.save(
                FeedSource(
                    workspaceId = workspaceId,
                    kind = FeedSourceKind.WORKFLOW,
                    name = called,
                    workflowId = assignment.workflow.id,
                    createdBy = who(),
                ),
            )
        }!!
        audit.record(workspaceId, WorkspaceAuditCategory.WORKFLOW, "Workflow $called created from the feed template")
        audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "Feed source $called added")
        return view(made)
    }

    @QueryMapping
    fun feedPreview(@Argument workspaceId: Long, @Argument url: String): FeedPreviewView {
        access.requireVisible(workspaceId)
        val feed = reader.read(url)
        return FeedPreviewView(feed.url, feed.title, feed.siteUrl, feed.entries.take(PREVIEW_TITLES).map { it.title })
    }

    @QueryMapping
    fun feedWorkflows(@Argument workspaceId: Long): List<FeedWorkflowView> {
        access.requireVisible(workspaceId)
        return workflows.choices(workspaceId)
    }

    // ---- Items ----

    @QueryMapping
    fun feedItems(@Argument workspaceId: Long, @Argument sourceId: Long?, @Argument page: Int?, @Argument size: Int?): FeedItemPageView {
        access.requireVisible(workspaceId)
        sourceId?.let { id -> if (sources.findByIdOrNull(id)?.workspaceId != workspaceId) throw FeedSourceNotFoundException(id) }
        val at = (page ?: 0).coerceAtLeast(0)
        val wanted = (size ?: DEFAULT_PAGE).coerceIn(1, MOST_PAGE)
        val shown = pageOf(workspaceId, sourceId, at, wanted)
        return FeedItemPageView(itemViews(workspaceId, shown.take(wanted)), at, wanted, hasMore = shown.size > wanted)
    }

    @QueryMapping
    fun feedArticle(@Argument itemId: Long): FeedArticle {
        val held = item(itemId)
        val read = articles.of(held)
        if (!read.fromFeed && held.article != null) {
            writing.executeWithoutResult {
                items.findByIdOrNull(itemId)?.let {
                    it.article = held.article
                    it.articleText = held.articleText
                    items.save(it)
                }
            }
        }
        return read
    }

    @MutationMapping
    fun markFeedItemRead(@Argument id: Long, @Argument read: Boolean): FeedItemView {
        val held = item(id)
        writing.executeWithoutResult {
            val state = stateOf(id)
            state.readAt = if (read) state.readAt ?: OffsetDateTime.now() else null
            states.save(state)
        }
        return itemViews(held.workspaceId, listOf(held)).single()
    }

    @MutationMapping
    fun markFeedRead(@Argument workspaceId: Long, @Argument sourceId: Long?): Int {
        access.requireVisible(workspaceId)
        sourceId?.let { id -> if (sources.findByIdOrNull(id)?.workspaceId != workspaceId) throw FeedSourceNotFoundException(id) }
        return writing.execute {
            val ids = if (sourceId == null) items.idsIn(workspaceId) else items.idsOf(sourceId)
            val user = who()
            val held = ids.chunked(CHUNK).flatMap { states.findByIdUserNameAndIdItemIdIn(user, it) }.associateBy { it.id.itemId }
            val now = OffsetDateTime.now()
            var marked = 0
            ids.forEach { id ->
                val state = held[id] ?: FeedItemState(FeedItemStateId(id, user))
                if (state.readAt == null) {
                    state.readAt = now
                    states.save(state)
                    marked++
                }
            }
            marked
        }!!
    }

    @MutationMapping
    fun bookmarkFeedItem(@Argument id: Long, @Argument bookmarked: Boolean): FeedItemView {
        val held = item(id)
        writing.executeWithoutResult {
            val state = stateOf(id)
            state.bookmarked = bookmarked
            states.save(state)
        }
        return itemViews(held.workspaceId, listOf(held)).single()
    }

    // ---- Summaries ----

    @QueryMapping
    fun feedSummary(@Argument itemId: Long, @Argument answeredBy: String, @Argument language: String): String? {
        item(itemId)
        return summaries.findByItemIdAndAnsweredByAndLanguage(itemId, answeredBy, languageOf(language))?.summary
    }

    @MutationMapping
    fun summarizeFeedItem(
        @Argument itemId: Long,
        @Argument answeredBy: String,
        @Argument language: String,
        @Argument again: Boolean?,
    ): String {
        val held = item(itemId)
        val answerer = FeedAnswerer.parse(answeredBy) ?: throw FeedSummaryAnswererInvalidException(answeredBy)
        summarizer.requireUsable(held.workspaceId, answerer)
        val said = languageOf(language)
        if (again != true) summaries.findByItemIdAndAnsweredByAndLanguage(itemId, answerer.key, said)?.let { return it.summary }
        // The same text the pane shows, so the summary is of what the person is reading.
        val article = feedArticle(itemId)
        val text = article.text.ifBlank { held.summary.orEmpty() }
        val summary = summarizer.article(held.workspaceId, answerer, said, held.title, text)
        writing.executeWithoutResult {
            val kept = summaries.findByItemIdAndAnsweredByAndLanguage(itemId, answerer.key, said)
                ?: FeedItemSummary(itemId = itemId, answeredBy = answerer.key, language = said, summary = summary)
            kept.summary = summary
            kept.createdAt = OffsetDateTime.now()
            summaries.save(kept)
        }
        return summary
    }

    @MutationMapping
    fun summarizeFeedItems(
        @Argument workspaceId: Long,
        @Argument itemIds: List<Long>,
        @Argument answeredBy: String,
        @Argument language: String,
    ): String {
        access.requireVisible(workspaceId)
        val answerer = FeedAnswerer.parse(answeredBy) ?: throw FeedSummaryAnswererInvalidException(answeredBy)
        val names = sources.findByWorkspaceIdOrderByNameAsc(workspaceId).associate { it.id to it.name }
        val lines = items.findAllById(itemIds.take(MOST_PAGE)).filter { it.workspaceId == workspaceId }
            .sortedByDescending { it.publishedAt }
            .map { listOfNotNull(names[it.sourceId], it.title, it.summary?.take(DIGEST_LINE)).joinToString(" - ") }
        return summarizer.digest(workspaceId, answerer, languageOf(language), lines)
    }

    // ---- Reading ----

    private fun pageOf(workspaceId: Long, sourceId: Long?, page: Int, size: Int): List<FeedItem> {
        // Pages of the asked size, and the first row of the next page to know there is one.
        val rows = service.page(workspaceId, sourceId, page, size)
        val next = service.page(workspaceId, sourceId, page + 1, size).take(1)
        return rows + next
    }

    private fun views(workspaceId: Long, held: List<FeedSource>): List<FeedSourceView> {
        val counts = items.countPerSource(workspaceId).associate { (it[0] as Number).toLong() to (it[1] as Number).toInt() }
        val read = states.readPerSource(workspaceId, who()).associate { (it[0] as Number).toLong() to (it[1] as Number).toInt() }
        val names = workflows.names(workspaceId)
        return held.map { source ->
            val id = requireNotNull(source.id)
            val count = counts[id] ?: 0
            FeedSourceView(source, count, (count - (read[id] ?: 0)).coerceAtLeast(0), source.workflowId?.let(names::get))
        }
    }

    private fun view(source: FeedSource): FeedSourceView = views(source.workspaceId, listOf(source)).single()

    private fun itemViews(workspaceId: Long, held: List<FeedItem>): List<FeedItemView> {
        if (held.isEmpty()) return emptyList()
        val names = sources.findByWorkspaceIdOrderByNameAsc(workspaceId).associate { it.id to it.name }
        val mine = states.findByIdUserNameAndIdItemIdIn(who(), held.mapNotNull { it.id }).associateBy { it.id.itemId }
        return held.map { item ->
            val state = mine[item.id]
            FeedItemView(
                id = requireNotNull(item.id),
                sourceId = item.sourceId,
                sourceName = names[item.sourceId].orEmpty(),
                title = item.title,
                link = item.link,
                summary = item.summary,
                author = item.author,
                imageUrl = item.imageUrl,
                publishedAt = item.publishedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                read = state?.readAt != null,
                bookmarked = state?.bookmarked == true,
            )
        }
    }

    private fun stateOf(itemId: Long): FeedItemState =
        states.findByIdOrNull(FeedItemStateId(itemId, who())) ?: FeedItemState(FeedItemStateId(itemId, who()))

    private fun source(id: Long): FeedSource {
        val held = sources.findByIdOrNull(id) ?: throw FeedSourceNotFoundException(id)
        if (!access.canSee(held.workspaceId)) throw FeedSourceNotFoundException(id)
        return held
    }

    private fun item(id: Long): FeedItem {
        val held = items.findByIdOrNull(id) ?: throw FeedItemNotFoundException(id)
        if (!access.canSee(held.workspaceId)) throw FeedItemNotFoundException(id)
        return held
    }

    private fun nameOf(name: String): String =
        name.trim().replace(Regex("\\s+"), " ").take(FeedSource.NAME_LENGTH).ifEmpty { throw FeedSourceInvalidException("A source needs a name") }

    private fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull() ?: url

    private fun languageOf(language: String): String = if (language.lowercase().startsWith("pl")) "pl" else "en"

    private fun who(): String = signedIn()?.name ?: ActingIn.actor() ?: "orknux"

    private fun signedIn() = SecurityContextHolder.getContext().authentication
        ?.takeIf { it.isAuthenticated && it !is AnonymousAuthenticationToken }

    private companion object {
        const val DEFAULT_PAGE = 50
        const val MOST_PAGE = 200
        const val PREVIEW_TITLES = 5
        const val DIGEST_LINE = 200
        const val CHUNK = 500
    }
}

data class AddFeedSourceInput(
    val workspaceId: Long,
    val kind: FeedSourceKind,
    val name: String? = null,
    val url: String? = null,
    val workflowId: Long? = null,
)

data class FeedSourceView(
    val id: Long,
    val workspaceId: Long,
    val kind: FeedSourceKind,
    val name: String,
    val url: String?,
    val siteUrl: String?,
    val workflowId: Long?,
    val workflowName: String?,
    val lastFetchedAt: String?,
    val lastError: String?,
    val itemCount: Int,
    val unreadCount: Int,
) {
    constructor(source: FeedSource, itemCount: Int, unreadCount: Int, workflowName: String?) : this(
        id = requireNotNull(source.id),
        workspaceId = source.workspaceId,
        kind = source.kind,
        name = source.name,
        url = source.url,
        siteUrl = source.siteUrl,
        workflowId = source.workflowId,
        workflowName = workflowName,
        lastFetchedAt = source.lastFetchedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastError = source.lastError,
        itemCount = itemCount,
        unreadCount = unreadCount,
    )
}

data class FeedItemView(
    val id: Long,
    val sourceId: Long,
    val sourceName: String,
    val title: String,
    val link: String?,
    val summary: String?,
    val author: String?,
    val imageUrl: String?,
    val publishedAt: String,
    val read: Boolean,
    val bookmarked: Boolean,
)

data class FeedItemPageView(val items: List<FeedItemView>, val page: Int, val size: Int, val hasMore: Boolean)

data class FeedPreviewView(val url: String, val title: String?, val siteUrl: String?, val titles: List<String>)

class FeedSourceNotFoundException(val id: Long) : RuntimeException("Feed source $id not found"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class FeedItemNotFoundException(val id: Long) : RuntimeException("Feed item $id not found"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class FeedWorkflowNotFoundException(val id: Long) :
    RuntimeException("Workflow $id is not one of this workspace's, so a feed cannot read it"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class FeedSourceInvalidException(reason: String) : RuntimeException(reason)

class FeedSourceTakenException(val name: String) :
    RuntimeException("This workspace already reads that as the source $name"), Refusal {
    override val arguments get() = mapOf("name" to name)
}
