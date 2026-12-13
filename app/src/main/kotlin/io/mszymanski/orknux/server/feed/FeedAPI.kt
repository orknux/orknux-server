package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.ActingIn
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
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
 * Anybody who can see the workspace may add a source to it, as anybody may
 * draw a diagram in it. A source is its adder's alone until they share it with
 * the workspace, and every door here asks [FeedVisibility] what the person
 * asking sees and may change. Adding, renaming, sharing and removing a source
 * goes in the workspace's audit log; reading, bookmarking, summarizing and
 * putting a source in a list are a person's own and do not.
 *
 * Nothing that reaches the network - fetching a feed, an article, asking a
 * model - happens inside a transaction: on SQLite that would hold the
 * database's one writer for as long as somebody else's server took to answer.
 */
@io.mszymanski.orknux.server.modules.ModuleDoor(io.mszymanski.orknux.server.modules.OrknuxModule.FEEDS)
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
    private val placements: FeedListSourceRepository,
    private val summarizer: FeedSummaries,
    private val runs: ExecutionService,
    private val catalog: FeedCatalog,
    private val recommendations: FeedRecommendations,
    private val searches: FeedSearches,
    private val mastodonReader: FeedMastodon,
    private val lemmyReader: FeedLemmy,
    private val pixelfedReader: FeedPixelfed,
    private val peertubeReader: FeedPeertube,
    private val fediverseSuggestions: FeedFediverseSuggestions,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val visibility: FeedVisibility,
    private val lists: FeedListService,
    private val tuning: Tuning,
    private val policy: FeedPolicy,
    transactions: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactions)

    // ---- Sources ----

    @QueryMapping
    fun feedSources(@Argument workspaceId: Long): List<FeedSourceView> {
        access.requireVisible(workspaceId)
        return views(workspaceId, visibility.readable(workspaceId))
    }

    /**
     * Adds a source to the list it lands in - the one asked for, or the
     * person's default - and shares it where that list is shared, since a
     * shared list must not hold a source its readers cannot see.
     */
    @MutationMapping
    fun addFeedSource(@Argument input: AddFeedSourceInput): FeedSourceView {
        access.requireVisible(input.workspaceId)
        val into = visibility.viewer()?.let { user ->
            input.listId?.let { lists.target(input.workspaceId, user, it) } ?: lists.defaultOf(input.workspaceId, user)
        }
        // As visible as the list it lands in, whatever a client sends.
        return add(input.copy(shared = into?.shared == true))
    }

    private fun add(input: AddFeedSourceInput): FeedSourceView {
        val made = when (input.kind) {
            FeedSourceKind.RSS -> {
                val given = input.url?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("An RSS source needs the feed's address")
                // Read before anything is kept: an address that is not a feed, or one the installation's feed policy refuses, is refused here.
                val feed = reader.read(given, policy.rssGuard())
                writing.execute {
                    sources.findByWorkspaceIdAndUrl(input.workspaceId, feed.url).firstOrNull { visibility.canRead(it) }?.let { throw FeedSourceTakenException(it.name) }
                    val source = sources.save(
                        FeedSource(
                            workspaceId = input.workspaceId,
                            kind = FeedSourceKind.RSS,
                            name = nameOf(input.name ?: feed.title ?: hostOf(feed.url)),
                            url = feed.url.take(FeedSource.URL_LENGTH),
                            siteUrl = feed.siteUrl?.take(FeedSource.URL_LENGTH),
                            lastFetchedAt = OffsetDateTime.now(),
                            createdBy = who(),
                            shared = input.shared == true,
                        ),
                    )
                    service.merge(source, feed.entries)
                    source
                }!!
            }
            FeedSourceKind.SEARCH -> {
                val query = queryOf(input.query)
                // Run before anything is kept, as an RSS address is read: no search set up, or an index that refuses, is said here.
                val found = searches.entries(input.workspaceId, query, input.news == true)
                writing.execute {
                    val source = sources.save(
                        FeedSource(
                            workspaceId = input.workspaceId,
                            kind = FeedSourceKind.SEARCH,
                            name = nameOf(input.name ?: query),
                            searchQuery = query,
                            searchNews = input.news == true,
                            lastFetchedAt = OffsetDateTime.now(),
                            createdBy = who(),
                            shared = input.shared == true,
                        ),
                    )
                    service.merge(source, found)
                    source
                }!!
            }
            FeedSourceKind.MASTODON -> {
                val asked = input.mastodon ?: throw FeedSourceInvalidException("A Mastodon source needs a server and a timeline")
                val listing = FeedMastodon.listingOf(asked.instance, asked.timeline, asked.target)
                policy.require(FeedPolicySubject(FeedSourceKind.MASTODON, instance = listing.instance, target = listing.target))
                // Read before anything is kept, as an RSS address is: a server that says no, or a hashtag it refuses, is said here.
                val found = mastodonReader.entries(listing)
                posted(input, FeedSourceKind.MASTODON, input.name ?: FeedMastodon.nameOf(listing), found) {
                    it.fediverseInstance = listing.instance
                    it.mastodonTimeline = listing.timeline
                    it.fediverseTarget = listing.target
                }
            }
            FeedSourceKind.LEMMY -> {
                val asked = input.lemmy ?: throw FeedSourceInvalidException("A Lemmy source needs a server and a community")
                val listing = FeedLemmy.listingOf(asked.instance, asked.community, asked.sort, FeedSourceKind.LEMMY, asked.reads, asked.sensitive)
                policy.require(FeedPolicySubject(FeedSourceKind.LEMMY, instance = listing.instance, target = listing.community))
                val found = lemmyReader.entries(listing)
                posted(input, FeedSourceKind.LEMMY, input.name ?: FeedLemmy.nameOf(listing), found) { FeedLemmy.keep(listing, it) }
            }
            FeedSourceKind.PIEFED -> {
                val asked = input.piefed ?: throw FeedSourceInvalidException("A PieFed source needs a server and a community")
                val listing = FeedLemmy.listingOf(asked.instance, asked.community, asked.sort, FeedSourceKind.PIEFED, asked.reads, asked.sensitive)
                policy.require(FeedPolicySubject(FeedSourceKind.PIEFED, instance = listing.instance, target = listing.community))
                val found = lemmyReader.entries(listing)
                posted(input, FeedSourceKind.PIEFED, input.name ?: FeedLemmy.nameOf(listing), found) { FeedLemmy.keep(listing, it) }
            }
            FeedSourceKind.PIXELFED -> {
                val asked = input.pixelfed ?: throw FeedSourceInvalidException("A Pixelfed source needs a server and a hashtag or an account")
                val listing = FeedPixelfed.listingOf(asked.instance, asked.timeline, asked.target)
                policy.require(FeedPolicySubject(FeedSourceKind.PIXELFED, instance = listing.instance, target = listing.target))
                val found = pixelfedReader.entries(listing)
                posted(input, FeedSourceKind.PIXELFED, input.name ?: FeedPixelfed.nameOf(listing), found) {
                    it.fediverseInstance = listing.instance
                    it.mastodonTimeline = listing.timeline
                    it.fediverseTarget = listing.target
                }
            }
            FeedSourceKind.PEERTUBE -> {
                val asked = input.peertube ?: throw FeedSourceInvalidException("A PeerTube source needs a server and what to read on it")
                val listing = FeedPeertube.listingOf(asked.instance, asked.listing, asked.target)
                policy.require(FeedPolicySubject(FeedSourceKind.PEERTUBE, instance = listing.instance, target = listing.target))
                val found = peertubeReader.entries(listing)
                posted(input, FeedSourceKind.PEERTUBE, input.name ?: FeedPeertube.nameOf(listing), found) {
                    it.fediverseInstance = listing.instance
                    it.peertubeListing = listing.listing
                    it.fediverseTarget = listing.target
                }
            }
            FeedSourceKind.REDDIT -> throw FeedRedditRetiredException()
            FeedSourceKind.WORKFLOW -> writing.execute {
                val workflowId = input.workflowId ?: throw FeedSourceInvalidException("A workflow source needs a workflow")
                val assigned = workflows.assigned(input.workspaceId, workflowId) ?: throw FeedWorkflowNotFoundException(workflowId)
                sources.findByWorkspaceIdAndWorkflowId(input.workspaceId, workflowId).firstOrNull { visibility.canRead(it) }?.let { throw FeedSourceTakenException(it.name) }
                sources.save(
                    FeedSource(
                        workspaceId = input.workspaceId,
                        kind = FeedSourceKind.WORKFLOW,
                        name = nameOf(input.name ?: assigned.workflow.name),
                        workflowId = workflowId,
                        createdBy = who(),
                        shared = input.shared == true,
                    ),
                )
            }!!
        }
        audit.record(input.workspaceId, WorkspaceAuditCategory.WORKSPACE, named(made, "Feed source ${made.name} added", "A private feed source was added"))
        input.listId?.let { moveFeedSource(requireNotNull(made.id), it) }
        return view(sources.findByIdOrNull(requireNotNull(made.id)) ?: made)
    }

    /** A MASTODON, LEMMY, PIXELFED or PEERTUBE source kept with what [found] it reads now, in one transaction: what [addFeedSource] does for each. */
    private fun posted(
        input: AddFeedSourceInput,
        kind: FeedSourceKind,
        name: String,
        found: List<FeedEntry>,
        reads: (FeedSource) -> Unit,
    ): FeedSource = writing.execute {
        val source = FeedSource(
            workspaceId = input.workspaceId,
            kind = kind,
            name = nameOf(name),
            lastFetchedAt = OffsetDateTime.now(),
            createdBy = who(),
            shared = input.shared == true,
        )
        reads(source)
        val saved = sources.save(source)
        service.merge(saved, found)
        saved
    }!!

    @MutationMapping
    fun renameFeedSource(@Argument id: Long, @Argument name: String): FeedSourceView {
        val renamed = writing.execute {
            val held = editable(id)
            val was = held.name
            held.name = nameOf(name)
            if (held.name != was) audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, named(held, "Feed source $was renamed to ${held.name}", "A private feed source was renamed"))
            sources.save(held)
        }!!
        return view(renamed)
    }

    /**
     * Changes a source's name, its address, or both: the Edit dialog's door.
     *
     * A new address is read before anything is kept, as Add reads one, so an
     * address that is no feed is refused where somebody can fix it. What the
     * source already holds stays - its items and what anybody read or kept of
     * them - and the new feed's entries are merged in beside them, because a
     * feed that moved is usually the same feed at a new address, and its items
     * then carry the same ids. A workflow source has no address to change.
     */
    @MutationMapping
    fun updateFeedSource(
        @Argument id: Long,
        @Argument name: String?,
        @Argument url: String?,
        @Argument updateEvery: FeedUpdateEvery?,
        @Argument query: String?,
        @Argument news: Boolean?,
        @Argument mastodon: MastodonSourceInput?,
        @Argument lemmy: LemmySourceInput?,
        @Argument pixelfed: PixelfedSourceInput?,
        @Argument peertube: PeertubeSourceInput?,
        @Argument piefed: LemmySourceInput?,
    ): FeedSourceView {
        val asked = editable(id)
        if (pixelfed != null && asked.kind != FeedSourceKind.PIXELFED) throw FeedSourceInvalidException("Only a Pixelfed source reads Pixelfed")
        if (peertube != null && asked.kind != FeedSourceKind.PEERTUBE) throw FeedSourceInvalidException("Only a PeerTube source reads PeerTube")
        val newPixelfed = pixelfed?.let { FeedPixelfed.listingOf(it.instance, it.timeline, it.target) }
        val newPeertube = peertube?.let { FeedPeertube.listingOf(it.instance, it.listing, it.target) }
        if (mastodon != null && asked.kind != FeedSourceKind.MASTODON) throw FeedSourceInvalidException("Only a Mastodon source reads Mastodon")
        if (lemmy != null && asked.kind != FeedSourceKind.LEMMY) throw FeedSourceInvalidException("Only a Lemmy source reads Lemmy")
        val newMastodon = mastodon?.let { FeedMastodon.listingOf(it.instance, it.timeline, it.target) }
        val newLemmy = lemmy?.let { FeedLemmy.listingOf(it.instance, it.community, it.sort, FeedSourceKind.LEMMY, it.reads, it.sensitive) }
        if (piefed != null && asked.kind != FeedSourceKind.PIEFED) throw FeedSourceInvalidException("Only a PieFed source reads PieFed")
        val newPiefed = piefed?.let { FeedLemmy.listingOf(it.instance, it.community, it.sort, FeedSourceKind.PIEFED, it.reads, it.sensitive) }
        if ((query != null || news != null) && asked.kind != FeedSourceKind.SEARCH) {
            throw FeedSourceInvalidException("Only a web search source has a query")
        }
        val newQuery = query?.let(::queryOf)
        // A new server or address is asked of the installation's feed policy before anything is read, as Add asks.
        newMastodon?.let { policy.require(FeedPolicySubject(FeedSourceKind.MASTODON, instance = it.instance, target = it.target)) }
        newLemmy?.let { policy.require(FeedPolicySubject(FeedSourceKind.LEMMY, instance = it.instance, target = it.community)) }
        newPiefed?.let { policy.require(FeedPolicySubject(FeedSourceKind.PIEFED, instance = it.instance, target = it.community)) }
        newPixelfed?.let { policy.require(FeedPolicySubject(FeedSourceKind.PIXELFED, instance = it.instance, target = it.target)) }
        newPeertube?.let { policy.require(FeedPolicySubject(FeedSourceKind.PEERTUBE, instance = it.instance, target = it.target)) }
        val wanted = url?.trim()?.ifEmpty { null }
        if (wanted != null && asked.kind != FeedSourceKind.RSS) {
            throw FeedSourceInvalidException("A workflow source has no address: it reads its workflow's output")
        }
        if (updateEvery != null && asked.kind == FeedSourceKind.WORKFLOW) {
            throw FeedSourceInvalidException("A workflow source is read when its workflow runs, on the workflow's own schedule")
        }
        if (updateEvery != null && asked.kind == FeedSourceKind.REDDIT) throw FeedRedditRetiredException()
        // Read outside the transaction: a slow feed must not hold the database's one writer.
        val feed = if (wanted != null && wanted != asked.url) reader.read(wanted, policy.rssGuard()) else null
        val changed = writing.execute {
            val held = editable(id)
            var different = false
            name?.let(::nameOf)?.takeIf { it != held.name }?.let {
                held.name = it
                different = true
            }
            // A changed query keeps what the old one found: it is still news somebody may be reading.
            if (newQuery != null && newQuery != held.searchQuery) {
                held.searchQuery = newQuery
                different = true
            }
            if (news != null && news != held.searchNews) {
                held.searchNews = news
                different = true
            }
            // A Mastodon or Lemmy source's listing, changed whole; what it read before stays, as a search's does.
            if (newMastodon != null && newMastodon != FeedMastodon.listingOf(held)) {
                held.fediverseInstance = newMastodon.instance
                held.mastodonTimeline = newMastodon.timeline
                held.fediverseTarget = newMastodon.target
                different = true
            }
            if (newLemmy != null && newLemmy != FeedLemmy.listingOf(held)) {
                FeedLemmy.keep(newLemmy, held)
                different = true
            }
            if (newPiefed != null && newPiefed != FeedLemmy.listingOf(held)) {
                FeedLemmy.keep(newPiefed, held)
                different = true
            }
            if (newPixelfed != null && newPixelfed != FeedPixelfed.listingOf(held)) {
                held.fediverseInstance = newPixelfed.instance
                held.mastodonTimeline = newPixelfed.timeline
                held.fediverseTarget = newPixelfed.target
                different = true
            }
            if (newPeertube != null && newPeertube != FeedPeertube.listingOf(held)) {
                held.fediverseInstance = newPeertube.instance
                held.peertubeListing = newPeertube.listing
                held.fediverseTarget = newPeertube.target
                different = true
            }
            if (updateEvery != null && updateEvery.minutes != held.fetchMinutes) {
                held.fetchMinutes = updateEvery.minutes
                different = true
            }
            if (feed != null && feed.url != held.url) {
                sources.findByWorkspaceIdAndUrl(held.workspaceId, feed.url).firstOrNull { it.id != held.id && visibility.canRead(it) }?.let { throw FeedSourceTakenException(it.name) }
                held.url = feed.url.take(FeedSource.URL_LENGTH)
                held.siteUrl = feed.siteUrl?.take(FeedSource.URL_LENGTH)
                held.lastFetchedAt = OffsetDateTime.now()
                held.lastError = null
                service.merge(held, feed.entries)
                different = true
            }
            if (different) audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, named(held, "Feed source ${held.name} changed", "A private feed source was changed"))
            sources.save(held)
        }!!
        return view(changed)
    }

    @MutationMapping
    fun deleteFeedSource(@Argument id: Long): Boolean {
        writing.executeWithoutResult {
            val held = editable(id)
            val ids = items.idsOf(requireNotNull(held.id))
            placements.deleteBySourceId(requireNotNull(held.id))
            service.forget(ids)
            items.deleteAllById(ids)
            sources.delete(held)
            audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, named(held, "Feed source ${held.name} removed", "A private feed source was removed"))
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
        // A source the installation's feed policy stops is not read, and Refresh says why rather than nothing.
        policy.require(FeedPolicySubject.of(held))
        when (held.kind) {
            FeedSourceKind.RSS, FeedSourceKind.SEARCH, FeedSourceKind.MASTODON, FeedSourceKind.LEMMY, FeedSourceKind.PIXELFED, FeedSourceKind.PEERTUBE, FeedSourceKind.PIEFED -> service.fetch(id)
            // Not read any more; it says why on its row, and Refresh changes nothing.
            FeedSourceKind.REDDIT -> Unit
            FeedSourceKind.WORKFLOW -> {
                val workflowId = held.workflowId ?: throw FeedWorkflowNotFoundException(0)
                workflows.assigned(held.workspaceId, workflowId) ?: throw FeedWorkflowNotFoundException(workflowId)
                runs.startExecution(
                    StartExecutionInput(workspaceId = held.workspaceId, workflowId = workflowId, trigger = ExecutionTrigger.MANUAL),
                )
                audit.record(held.workspaceId, WorkspaceAuditCategory.WORKFLOW, named(held, "Workflow run started for feed ${held.name}", "Workflow run started for a private feed"))
            }
        }
        return view(sources.findByIdOrNull(id) ?: held)
    }

    @MutationMapping
    fun refreshFeeds(@Argument workspaceId: Long): List<FeedSourceView> {
        access.requireVisible(workspaceId)
        visibility.readable(workspaceId).filter { it.kind != FeedSourceKind.WORKFLOW }
            .forEach { service.fetch(requireNotNull(it.id)) }
        return views(workspaceId, visibility.readable(workspaceId))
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
                    shared = defaultShared(workspaceId),
                ),
            )
        }!!
        audit.record(workspaceId, WorkspaceAuditCategory.WORKFLOW, "Workflow $called created from the feed template")
        audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, named(made, "Feed source $called added", "A private feed source was added"))
        return view(made)
    }

    @QueryMapping
    fun feedPreview(@Argument workspaceId: Long, @Argument url: String): FeedPreviewView {
        access.requireVisible(workspaceId)
        val feed = reader.read(url, policy.rssGuard())
        return FeedPreviewView(feed.url, feed.title, feed.siteUrl, feed.entries.take(PREVIEW_TITLES).map { it.title })
    }

    @QueryMapping
    fun feedWorkflows(@Argument workspaceId: Long): List<FeedWorkflowView> {
        access.requireVisible(workspaceId)
        return workflows.choices(workspaceId)
    }

    // ---- Web search ----

    /** Whether the workspace can run a web search source: an engine and a key it can read. */
    @QueryMapping
    fun feedSearchConfigured(@Argument workspaceId: Long): Boolean {
        access.requireVisible(workspaceId)
        return searches.configured(workspaceId)
    }

    /** What [query] finds now, as a web search source would start; nothing is kept. */
    @QueryMapping
    fun feedSearchPreview(@Argument workspaceId: Long, @Argument query: String, @Argument news: Boolean?): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        return searches.entries(workspaceId, queryOf(query), news == true).map {
            FeedSearchResultView(it.title, it.link.orEmpty(), it.summary, it.publishedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        }
    }

    // ---- Mastodon and Lemmy ----

    /** What a Mastodon listing finds now, as a Mastodon source would start; nothing is kept. */
    @QueryMapping
    fun feedMastodonPreview(@Argument workspaceId: Long, @Argument mastodon: MastodonSourceInput): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        val listing = FeedMastodon.listingOf(mastodon.instance, mastodon.timeline, mastodon.target)
        policy.require(FeedPolicySubject(FeedSourceKind.MASTODON, instance = listing.instance, target = listing.target))
        return mastodonReader.entries(listing).map(::resultOf)
    }

    /** What a Lemmy community lists now, as a Lemmy source would start; nothing is kept. */
    @QueryMapping
    fun feedLemmyPreview(@Argument workspaceId: Long, @Argument lemmy: LemmySourceInput): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        val listing = FeedLemmy.listingOf(lemmy.instance, lemmy.community, lemmy.sort, FeedSourceKind.LEMMY, lemmy.reads, lemmy.sensitive)
        policy.require(FeedPolicySubject(FeedSourceKind.LEMMY, instance = listing.instance, target = listing.community))
        return lemmyReader.entries(listing).map(::resultOf)
    }

    /** What a PieFed community lists now, as a PieFed source would start; nothing is kept. */
    @QueryMapping
    fun feedPiefedPreview(@Argument workspaceId: Long, @Argument piefed: LemmySourceInput): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        val listing = FeedLemmy.listingOf(piefed.instance, piefed.community, piefed.sort, FeedSourceKind.PIEFED, piefed.reads, piefed.sensitive)
        policy.require(FeedPolicySubject(FeedSourceKind.PIEFED, instance = listing.instance, target = listing.community))
        return lemmyReader.entries(listing).map(::resultOf)
    }

    /** What a Pixelfed hashtag or account finds now, as a Pixelfed source would start; nothing is kept. */
    @QueryMapping
    fun feedPixelfedPreview(@Argument workspaceId: Long, @Argument pixelfed: PixelfedSourceInput): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        val listing = FeedPixelfed.listingOf(pixelfed.instance, pixelfed.timeline, pixelfed.target)
        policy.require(FeedPolicySubject(FeedSourceKind.PIXELFED, instance = listing.instance, target = listing.target))
        return pixelfedReader.entries(listing).map(::resultOf)
    }

    /** What a PeerTube listing finds now, as a PeerTube source would start; nothing is kept. */
    @QueryMapping
    fun feedPeertubePreview(@Argument workspaceId: Long, @Argument peertube: PeertubeSourceInput): List<FeedSearchResultView> {
        access.requireVisible(workspaceId)
        val listing = FeedPeertube.listingOf(peertube.instance, peertube.listing, peertube.target)
        policy.require(FeedPolicySubject(FeedSourceKind.PEERTUBE, instance = listing.instance, target = listing.target))
        return peertubeReader.entries(listing).map(::resultOf)
    }

    /** What a Lemmy, Mastodon, Pixelfed or PeerTube server suggests for a field as it is typed into; see [FeedFediverseSuggestions]. */
    @QueryMapping
    fun feedFediverseSuggestions(
        @Argument workspaceId: Long,
        @Argument what: FeedFediverseSuggestionWhat,
        @Argument instance: String,
        @Argument prefix: String?,
        @Argument kind: FeedSourceKind?,
        @Argument sensitive: Boolean?,
    ): List<FeedFediverseSuggestionView> {
        access.requireVisible(workspaceId)
        /*
         * A server the installation's feed policy refuses is not asked - an
         * offer, never a refusal, as the suggestions are: the preview and Add
         * say why - and a row naming such a server elsewhere is not offered.
         */
        val asked = kind ?: if (what == FeedFediverseSuggestionWhat.COMMUNITY) FeedSourceKind.LEMMY else FeedSourceKind.MASTODON
        val server = runCatching { FediverseApi.instanceOf(instance) }.getOrNull() ?: return emptyList()
        val judge = policy.judge()
        if (!judge(FeedPolicySubject(asked, instance = server)).allowed) return emptyList()
        return fediverseSuggestions.suggest(what, instance, prefix, kind, sensitive == true).filter { row ->
            judge(FeedPolicySubject(asked, instance = row.elsewhere?.let { "https://$it" } ?: server, target = row.value)).allowed
        }
    }

    private fun resultOf(entry: FeedEntry) =
        FeedSearchResultView(entry.title, entry.discussionUrl ?: entry.link.orEmpty(), entry.summary, entry.publishedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))

    // ---- Discover and OPML ----

    /** The directory of known feeds the dialog's Discover tab offers; see [FeedCatalog]. */
    @QueryMapping
    fun feedCatalog(@Argument workspaceId: Long): FeedCatalogView {
        access.requireVisible(workspaceId)
        // What the installation's feed policy refuses is not offered: a row whose Add would be refused is worse than no row.
        val judge = policy.judge()
        val whole = catalog.catalog()
        return whole.copy(
            groups = whole.groups.mapNotNull { group ->
                group.copy(
                    categories = group.categories.mapNotNull { category ->
                        category.copy(feeds = category.feeds.filter { judge(FeedPolicySubject(FeedSourceKind.RSS, url = it.url)).allowed })
                            .takeIf { it.feeds.isNotEmpty() }
                    },
                ).takeIf { it.categories.isNotEmpty() }
            },
        )
    }

    /** Feeds of the directory that share a topic or country with the workspace's own; see [FeedRecommendations]. */
    @QueryMapping
    fun feedRecommendations(@Argument workspaceId: Long, @Argument limit: Int?): List<FeedRecommendationView> {
        access.requireVisible(workspaceId)
        val judge = policy.judge()
        return recommendations.recommend(workspaceId, FeedRecommendations.MOST)
            .filter { judge(FeedPolicySubject(FeedSourceKind.RSS, url = it.url)).allowed }
            .take((limit ?: FeedRecommendations.DEFAULT_LIMIT).coerceIn(1, FeedRecommendations.MOST))
    }

    /** What an OPML file lists, each feed marked as the import would treat it, so somebody can choose before anything is kept. */
    @QueryMapping
    fun feedOpml(@Argument workspaceId: Long, @Argument opml: String): List<FeedOpmlEntryView> {
        access.requireVisible(workspaceId)
        val held = visibility.readable(workspaceId).mapNotNull { it.url }.toSet()
        val seen = mutableSetOf<String>()
        val judge = policy.judge()
        return opmlFeeds(opml).map { feed ->
            val problem = when {
                !FeedOpml.isWebAddress(feed.url) -> FeedOpmlSkipReason.INVALID_ADDRESS
                feed.url in held -> FeedOpmlSkipReason.ALREADY_A_SOURCE
                !judge(FeedPolicySubject(FeedSourceKind.RSS, url = feed.url)).allowed -> FeedOpmlSkipReason.BLOCKED
                !seen.add(feed.url) -> FeedOpmlSkipReason.DUPLICATE
                else -> null
            }
            FeedOpmlEntryView(feed.title, feed.url, feed.siteUrl, feed.category, problem)
        }
    }

    /**
     * Adds the feeds an OPML file lists - those in [urls], or every one where
     * it is left out - as RSS sources, in one transaction.
     *
     * Unlike Add, nothing is fetched first: a file of two hundred feeds read
     * one after another would hold the request for minutes, and one feed that
     * is down would say nothing about the rest. Each source is kept as it is
     * named and read by the clock, or by Refresh, like any other; one that
     * turns out not to be a feed says so on its row.
     */
    @MutationMapping
    fun importFeedOpml(@Argument workspaceId: Long, @Argument opml: String, @Argument urls: List<String>?): FeedOpmlImportView {
        access.requireVisible(workspaceId)
        val listed = opmlFeeds(opml)
        val wanted = urls?.toSet()
        val skipped = mutableListOf<FeedOpmlSkippedView>()
        val added = writing.execute {
            val held = visibility.readable(workspaceId).mapNotNull { it.url }.toSet()
            val now = mutableSetOf<String>()
            val judge = policy.judge()
            listed.filter { wanted == null || it.url in wanted }.mapNotNull { feed ->
                val problem = when {
                    !FeedOpml.isWebAddress(feed.url) -> FeedOpmlSkipReason.INVALID_ADDRESS
                    feed.url in held -> FeedOpmlSkipReason.ALREADY_A_SOURCE
                    !judge(FeedPolicySubject(FeedSourceKind.RSS, url = feed.url)).allowed -> FeedOpmlSkipReason.BLOCKED
                    feed.url in now -> FeedOpmlSkipReason.DUPLICATE
                    else -> null
                }
                if (problem != null) {
                    skipped += FeedOpmlSkippedView(feed.title, feed.url, problem)
                    return@mapNotNull null
                }
                now += feed.url
                sources.save(
                    FeedSource(
                        workspaceId = workspaceId,
                        kind = FeedSourceKind.RSS,
                        name = nameOf(feed.title.takeUnless { it == feed.url } ?: hostOf(feed.url)),
                        url = feed.url,
                        siteUrl = feed.siteUrl?.takeIf(FeedOpml::isWebAddress),
                        createdBy = who(),
                        shared = defaultShared(workspaceId),
                    ),
                )
            }
        }!!
        if (added.isNotEmpty()) {
            audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "${added.size} ${if (added.size == 1) "feed" else "feeds"} imported from OPML")
        }
        return FeedOpmlImportView(views(workspaceId, added), skipped)
    }

    /** The workspace's RSS sources as an OPML file; a workflow source has no address another reader could follow. */
    @QueryMapping
    fun feedOpmlExport(@Argument workspaceId: Long): String {
        access.requireVisible(workspaceId)
        val rss = visibility.readable(workspaceId).filter { it.kind == FeedSourceKind.RSS }
        return FeedOpml.write("Orknux feeds", rss)
    }

    private fun opmlFeeds(opml: String): List<OpmlFeed> {
        val most = tuning[Tunable.FEED_OPML_MB]
        if (opml.toByteArray(Charsets.UTF_8).size > most * 1024L * 1024L) throw FeedOpmlTooLargeException(most)
        val found = FeedOpml.read(opml)
        val cap = tuning[Tunable.FEED_OPML_FEEDS]
        if (found.size > cap) throw FeedOpmlTooManyException(cap)
        return found
    }

    // ---- Items ----

    @QueryMapping
    fun feedItems(
        @Argument workspaceId: Long,
        @Argument sourceId: Long?,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument query: String?,
        @Argument sourceIds: List<Long>?,
        @Argument type: FeedItemType?,
        @Argument bookmarked: Boolean?,
    ): FeedItemPageView {
        access.requireVisible(workspaceId)
        val among = among(workspaceId, sourceId, sourceIds)
        val at = (page ?: 0).coerceAtLeast(0)
        val wanted = (size ?: DEFAULT_PAGE).coerceIn(1, MOST_PAGE)
        // Pinned is the asker's own: their bookmarks, with every other filter still applied.
        val shown = pageOf(workspaceId, among, at, wanted, query, type, if (bookmarked == true) who() else null)
        return FeedItemPageView(itemViews(workspaceId, shown.take(wanted)), at, wanted, hasMore = shown.size > wanted)
    }

    @QueryMapping
    fun feedArticle(@Argument itemId: Long): FeedArticle {
        val held = item(itemId)
        // An entry of a source the installation's feed policy stops is read as it was kept, without asking its page again.
        val stopped = sources.findByIdOrNull(held.sourceId)?.let { !policy.verdict(FeedPolicySubject.of(it)).allowed } == true
        val read = articles.of(held, fetch = !stopped)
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
    fun markFeedRead(@Argument workspaceId: Long, @Argument sourceId: Long?, @Argument sourceIds: List<Long>?, @Argument type: FeedItemType?): Int {
        access.requireVisible(workspaceId)
        val among = among(workspaceId, sourceId, sourceIds)
        return writing.execute {
            val ids = among.flatMap { source ->
                when (type) {
                    null -> items.idsOf(source)
                    // An entry not typed yet is listed as news, so it is marked with the news.
                    FeedItemType.NEWS -> items.idsOf(source, type) + items.untypedIdsOf(source)
                    else -> items.idsOf(source, type)
                }
            }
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

    /**
     * The files the reading pane can play [itemId]'s video from, largest
     * first: a PeerTube video's own files, asked of its server when the entry
     * is opened rather than kept, since a server re-encodes and moves them; an
     * RSS entry's video enclosure as it is. Empty where there is nothing to
     * play here - a live video, a server that says no - and the pane keeps
     * its Watch link.
     */
    @QueryMapping
    fun feedVideo(@Argument itemId: Long): List<FeedVideoFile> {
        val held = item(itemId)
        val url = held.mediaUrl
        if (url != null && held.mediaType?.startsWith("video/") == true) return listOf(FeedVideoFile(url, 0, "", held.mediaType ?: "video/mp4"))
        val source = sources.findByIdOrNull(held.sourceId) ?: return emptyList()
        if (source.kind != FeedSourceKind.PEERTUBE) return emptyList()
        // A server the installation's feed policy stops is not asked; the pane keeps its Watch link.
        if (!policy.verdict(FeedPolicySubject.of(source)).allowed) return emptyList()
        val page = held.discussionUrl ?: held.link ?: return emptyList()
        return try {
            peertubeReader.filesOf(source.fediverseInstance.orEmpty(), page)
        } catch (_: FediverseRefusedException) {
            emptyList()
        }
    }

    /**
     * Where the person asking stopped in an episode, so the player resumes
     * there wherever they open it next. Played to the end, it is read and has
     * nowhere to resume from.
     */
    @MutationMapping
    fun saveFeedEpisodePosition(@Argument id: Long, @Argument seconds: Int, @Argument finished: Boolean?): FeedItemView {
        val held = item(id)
        if (held.mediaUrl == null) throw FeedNotAnEpisodeException(id)
        writing.executeWithoutResult {
            val state = stateOf(id)
            if (finished == true) {
                state.positionSeconds = null
                state.readAt = state.readAt ?: OffsetDateTime.now()
            } else {
                state.positionSeconds = seconds.coerceAtLeast(0).takeIf { it > 0 }
            }
            states.save(state)
        }
        return itemViews(held.workspaceId, listOf(held)).single()
    }

    // ---- Summaries ----

    @QueryMapping
    fun feedSummary(
        @Argument itemId: Long,
        @Argument answeredBy: String,
        @Argument language: String,
        @Argument depth: FeedSummaryDepth?,
    ): String? {
        item(itemId)
        return summaries.findByItemIdAndAnsweredByAndLanguageAndDepth(itemId, answeredBy, languageOf(language), depth ?: FeedSummaryDepth.DETAILED)?.summary
    }

    @MutationMapping
    fun summarizeFeedItem(
        @Argument itemId: Long,
        @Argument answeredBy: String,
        @Argument language: String,
        @Argument again: Boolean?,
        @Argument depth: FeedSummaryDepth?,
    ): String {
        // Left out by a client older than the choice, which asked for what there was: the long one.
        val long = depth ?: FeedSummaryDepth.DETAILED
        val held = item(itemId)
        val answerer = FeedAnswerer.parse(answeredBy) ?: throw FeedSummaryAnswererInvalidException(answeredBy)
        summarizer.requireUsable(held.workspaceId, answerer)
        val said = languageOf(language)
        if (again != true) summaries.findByItemIdAndAnsweredByAndLanguageAndDepth(itemId, answerer.key, said, long)?.let { return it.summary }
        // The same text the pane shows, so the summary is of what the person is reading.
        val article = feedArticle(itemId)
        val text = article.text.ifBlank { held.summary.orEmpty() }
        val summary = summarizer.article(held.workspaceId, answerer, said, long, held.title, text)
        writing.executeWithoutResult {
            val kept = summaries.findByItemIdAndAnsweredByAndLanguageAndDepth(itemId, answerer.key, said, long)
                ?: FeedItemSummary(itemId = itemId, answeredBy = answerer.key, language = said, depth = long, summary = summary)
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
        @Argument depth: FeedSummaryDepth?,
    ): String {
        access.requireVisible(workspaceId)
        val answerer = FeedAnswerer.parse(answeredBy) ?: throw FeedSummaryAnswererInvalidException(answeredBy)
        val names = visibility.readable(workspaceId).associate { it.id to it.name }
        // Only what the person asking may read: an id of somebody's private source is passed over, not summarized.
        val lines = items.findAllById(itemIds.take(MOST_PAGE)).filter { it.workspaceId == workspaceId && it.sourceId in names }
            .sortedByDescending { it.publishedAt }
            .map { listOfNotNull(names[it.sourceId], it.title, it.summary?.take(DIGEST_LINE)).joinToString(" - ") }
        return summarizer.digest(workspaceId, answerer, languageOf(language), depth ?: FeedSummaryDepth.DETAILED, lines)
    }

    // ---- Reading ----

    private fun pageOf(
        workspaceId: Long,
        among: Collection<Long>,
        page: Int,
        size: Int,
        query: String? = null,
        type: FeedItemType? = null,
        bookmarkedBy: String? = null,
    ): List<FeedItem> {
        // Pages of the asked size, and the first row of the next page to know there is one.
        val rows = service.page(workspaceId, null, page, size, query, among = among, type = type, bookmarkedBy = bookmarkedBy)
        val next = service.page(workspaceId, null, page + 1, size, query, among = among, type = type, bookmarkedBy = bookmarkedBy).take(1)
        return rows + next
    }

    /**
     * The sources a list of items is read from: [sourceId], or those of
     * [sourceIds] - a list of the sidebar's - or, with neither, every source
     * the person asking sees. One they do not see is refused as not there,
     * whoever's it is, so a private source's id says nothing.
     */
    private fun among(workspaceId: Long, sourceId: Long?, sourceIds: List<Long>?): Set<Long> {
        val readable = visibility.readable(workspaceId).mapNotNull { it.id }.toSet()
        val asked = listOfNotNull(sourceId) + sourceIds.orEmpty()
        asked.firstOrNull { it !in readable }?.let { throw FeedSourceNotFoundException(it) }
        return if (sourceId == null && sourceIds == null) readable else asked.toSet()
    }

    /** Puts a source the person asking sees in one of their lists, or back where it sits unplaced where [listId] is null. */
    @MutationMapping
    fun moveFeedSource(@Argument sourceId: Long, @Argument listId: Long?): FeedSourceView {
        val held = source(sourceId)
        val user = visibility.viewer() ?: throw FeedListInvalidException("Lists are a signed-in person's own")
        listId?.let { lists.target(held.workspaceId, user, it) }
        lists.move(user, sourceId, listId)
        // Its adder moving it takes it to the new list's visibility; anybody else filing it changes only their view.
        if (held.createdBy == user) lists.settle(held)
        return view(sources.findByIdOrNull(sourceId) ?: held)
    }

    private fun views(workspaceId: Long, held: List<FeedSource>): List<FeedSourceView> {
        val counts = items.countPerSource(workspaceId).associate { (it[0] as Number).toLong() to (it[1] as Number).toInt() }
        val read = states.readPerSource(workspaceId, who()).associate { (it[0] as Number).toLong() to (it[1] as Number).toInt() }
        val episodes = items.episodesPerSource(workspaceId).associate { (it[0] as Number).toLong() to (it[1] as Number).toInt() }
        val names = workflows.names(workspaceId)
        val fallback = tuning[Tunable.FEED_FETCH_MINUTES]
        val viewer = visibility.viewer()
        val placed = lists.placed(workspaceId, viewer, held)
        val judge = policy.judge()
        return held.map { source ->
            val id = requireNotNull(source.id)
            val count = counts[id] ?: 0
            FeedSourceView(source, count, (count - (read[id] ?: 0)).coerceAtLeast(0), source.workflowId?.let(names::get), fallback).copy(
                canEdit = visibility.canEdit(source, viewer),
                listId = placed[id],
                podcast = FeedPodcast.isPodcast(episodes[id] ?: 0, count),
                blocked = FeedSourceBlockView.of(judge(FeedPolicySubject.of(source))),
            )
        }
    }

    private fun view(source: FeedSource): FeedSourceView = views(source.workspaceId, listOf(source)).single()

    private fun itemViews(workspaceId: Long, held: List<FeedItem>): List<FeedItemView> {
        if (held.isEmpty()) return emptyList()
        val names = visibility.readable(workspaceId).associate { it.id to it.name }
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
                discussionUrl = item.discussionUrl,
                points = item.points,
                commentCount = item.commentCount,
                media = item.mediaUrl?.let { url ->
                    FeedMediaView(url, item.mediaType, item.mediaBytes, item.durationSeconds, item.episode, item.season, item.explicitContent)
                },
                position = state?.positionSeconds,
                sensitive = item.sensitive,
                type = item.type ?: FeedItemType.NEWS,
            )
        }
    }

    private fun stateOf(itemId: Long): FeedItemState =
        states.findByIdOrNull(FeedItemStateId(itemId, who())) ?: FeedItemState(FeedItemStateId(itemId, who()))

    /**
     * What the audit log says of [source]: [shared] naming it, once everybody
     * in the workspace may see it; [private] otherwise - the log is read by
     * the whole workspace, and a private source's name is its adder's reading.
     */
    private fun named(source: FeedSource, shared: String, private: String): String = if (source.shared) shared else private

    /** Whether the asking person's default list - where a source with no list asked for lands - is shared, so what lands there is. */
    private fun defaultShared(workspaceId: Long): Boolean = visibility.viewer()?.let { lists.defaultOf(workspaceId, it).shared } == true

    /** A source the person asking sees; somebody else's private one answers as not there. */
    private fun source(id: Long): FeedSource {
        val held = sources.findByIdOrNull(id) ?: throw FeedSourceNotFoundException(id)
        if (!access.canSee(held.workspaceId) || !visibility.canRead(held)) throw FeedSourceNotFoundException(id)
        return held
    }

    /** A source the person asking may change: theirs, or a shared one in a workspace they administer. */
    private fun editable(id: Long): FeedSource {
        val held = source(id)
        if (!visibility.canEdit(held)) throw FeedSourceReadOnlyException(held.name)
        return held
    }

    /** An item of a source the person asking sees; one of somebody else's private source answers as not there. */
    private fun item(id: Long): FeedItem {
        val held = items.findByIdOrNull(id) ?: throw FeedItemNotFoundException(id)
        if (!access.canSee(held.workspaceId)) throw FeedItemNotFoundException(id)
        if (sources.findByIdOrNull(held.sourceId)?.let { visibility.canRead(it) } != true) throw FeedItemNotFoundException(id)
        return held
    }

    private fun nameOf(name: String): String =
        name.trim().replace(Regex("\\s+"), " ").take(FeedSource.NAME_LENGTH).ifEmpty { throw FeedSourceInvalidException("A source needs a name") }

    private fun queryOf(query: String?): String =
        query?.trim()?.replace(Regex("\\s+"), " ")?.take(FeedSource.QUERY_LENGTH)?.ifEmpty { null }
            ?: throw FeedSourceInvalidException("A web search source needs something to search for")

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
    /** A SEARCH source's query, and whether it asks for recent news only. */
    val query: String? = null,
    val news: Boolean? = null,
    /** What a MASTODON source reads. */
    val mastodon: MastodonSourceInput? = null,
    /** What a LEMMY source reads. */
    val lemmy: LemmySourceInput? = null,
    /** What a PIXELFED source reads. */
    val pixelfed: PixelfedSourceInput? = null,
    /** What a PEERTUBE source reads. */
    val peertube: PeertubeSourceInput? = null,
    /** What a PIEFED source reads: a community, as a Lemmy one. */
    val piefed: LemmySourceInput? = null,
    /** Not in the schema: set by [FeedAPI.addFeedSource] from the list the source lands in, whatever was sent. */
    val shared: Boolean? = null,
    /** The person's list to put it in; left out, it sits in their default list. */
    val listId: Long? = null,
)

/** What a Mastodon source reads, as the dialogs and the preview send it and a source answers it. */
data class MastodonSourceInput(
    /** The server, as typed or pasted: `mastodon.social`, or its address. */
    val instance: String? = null,
    val timeline: FeedMastodonTimeline? = null,
    /** A hashtag on TAG (`#rust`), an account on ACCOUNT (`@name@server`); left out on the timelines. */
    val target: String? = null,
)

/** What a Pixelfed source reads, as the dialogs and the preview send it and a source answers it: a Mastodon listing of TAG or ACCOUNT. */
data class PixelfedSourceInput(
    /** The server, as typed or pasted: `pixelfed.social`, or its address. */
    val instance: String? = null,
    val timeline: FeedMastodonTimeline? = null,
    /** A hashtag on TAG (`#photography`), an account on ACCOUNT (`@name@server`). */
    val target: String? = null,
)

/** What a PeerTube source reads, as the dialogs and the preview send it and a source answers it. */
data class PeertubeSourceInput(
    /** The server, as typed or pasted: `framatube.org`, or its address. */
    val instance: String? = null,
    val listing: FeedPeertubeListing? = null,
    /** A channel or account (`name@server`) or a tag (`#linux`); left out on LOCAL and TRENDING. */
    val target: String? = null,
)

/** What a Lemmy source reads, as the dialogs and the preview send it and a source answers it. */
data class LemmySourceInput(
    /** The server, as typed or pasted: `lemmy.world`, or its address. */
    val instance: String? = null,
    /** `technology`, `technology@lemmy.ml`, or the community's address; a PieFed feed's or topic's name; left out for a listing of the whole server. */
    val community: String? = null,
    val sort: FeedLemmySort? = null,
    /** What on the server: COMMUNITY where left out. */
    val reads: FeedLemmyReads? = null,
    /** Whether posts the server marks NSFW are read too; false where left out. */
    val sensitive: Boolean? = null,
)

/** A LEMMY or PIEFED source's listing as it is answered: the community empty, never null, where a listing of the whole server takes none. */
private fun lemmyView(source: FeedSource): LemmySourceInput {
    val listing = FeedLemmy.listingOf(source)
    return LemmySourceInput(listing.instance, listing.community.orEmpty(), listing.sort, listing.reads, listing.sensitive)
}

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
    /** How often the clock reads an RSS source; DEFAULT on a workflow source, which its workflow's schedule reads. */
    val updateEvery: FeedUpdateEvery = FeedUpdateEvery.DEFAULT,
    /** The installation's `feed.fetch.minutes`, what DEFAULT means, for the dialog to say. */
    val defaultUpdateMinutes: Int = 0,
    /** A SEARCH source's query, and whether it asks for news only. */
    val query: String? = null,
    val news: Boolean = false,
    /** What a MASTODON or a LEMMY source reads. */
    val mastodon: MastodonSourceInput? = null,
    val lemmy: LemmySourceInput? = null,
    val pixelfed: PixelfedSourceInput? = null,
    val peertube: PeertubeSourceInput? = null,
    val piefed: LemmySourceInput? = null,
    /** Whether everybody in the workspace sees it, and who added it - whose it is. */
    val shared: Boolean = false,
    val owner: String = "",
    /** Whether the person asking may change or remove it. */
    val canEdit: Boolean = false,
    /** Which of the asking person's lists it sits in; null for somebody else's shared source they have not placed. */
    val listId: Long? = null,
    /** Whether it reads as a podcast: half or more of its items are episodes ([FeedPodcast.isPodcast]). */
    val podcast: Boolean = false,
    /** Why the installation's feed policy stops it being read; null where it does not. */
    val blocked: FeedSourceBlockView? = null,
) {
    constructor(source: FeedSource, itemCount: Int, unreadCount: Int, workflowName: String?, defaultUpdateMinutes: Int) : this(
        id = requireNotNull(source.id),
        workspaceId = source.workspaceId,
        kind = source.kind,
        name = source.name,
        url = source.url,
        siteUrl = source.siteUrl,
        workflowId = source.workflowId,
        workflowName = workflowName,
        lastFetchedAt = source.lastFetchedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        // A Reddit source is not read any more and says so, whatever its last read said.
        lastError = if (source.kind == FeedSourceKind.REDDIT) REDDIT_RETIRED else source.lastError,
        itemCount = itemCount,
        unreadCount = unreadCount,
        updateEvery = FeedUpdateEvery.of(source.fetchMinutes),
        defaultUpdateMinutes = defaultUpdateMinutes,
        query = source.searchQuery,
        news = source.searchNews,
        mastodon = if (source.kind == FeedSourceKind.MASTODON) {
            MastodonSourceInput(source.fediverseInstance, source.mastodonTimeline, source.fediverseTarget)
        } else {
            null
        },
        lemmy = if (source.kind == FeedSourceKind.LEMMY) lemmyView(source) else null,
        pixelfed = if (source.kind == FeedSourceKind.PIXELFED) PixelfedSourceInput(source.fediverseInstance, source.mastodonTimeline, source.fediverseTarget) else null,
        peertube = if (source.kind == FeedSourceKind.PEERTUBE) PeertubeSourceInput(source.fediverseInstance, source.peertubeListing, source.fediverseTarget) else null,
        piefed = if (source.kind == FeedSourceKind.PIEFED) lemmyView(source) else null,
        shared = source.shared,
        owner = source.createdBy,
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
    /** Where it is discussed, where that is not [link]: a Lemmy post's page. */
    val discussionUrl: String? = null,
    val points: Int? = null,
    val commentCount: Int? = null,
    /** A podcast episode's audio; null on everything else. */
    val media: FeedMediaView? = null,
    /** Where the person asking stopped in the episode, in seconds; null where they never played it, or finished it. */
    val position: Int? = null,
    /** Whether its server marks it NSFW; the pane hides its pictures until asked. */
    val sensitive: Boolean = false,
    /** What it is to look at; see [FeedItemTypes]. */
    val type: FeedItemType = FeedItemType.NEWS,
)

/** A podcast episode's audio and what its iTunes tags say. */
data class FeedMediaView(
    val url: String,
    val type: String?,
    val bytes: Long?,
    val durationSeconds: Int?,
    val episode: Int?,
    val season: Int?,
    val explicit: Boolean?,
)

data class FeedItemPageView(val items: List<FeedItemView>, val page: Int, val size: Int, val hasMore: Boolean)

data class FeedPreviewView(val url: String, val title: String?, val siteUrl: String?, val titles: List<String>)

/** One result a web search source would turn into an item. */
data class FeedSearchResultView(val title: String, val url: String, val snippet: String?, val publishedAt: String?)

/** Why an OPML feed was not added (`FeedOpmlSkipReason`). */
enum class FeedOpmlSkipReason { ALREADY_A_SOURCE, DUPLICATE, INVALID_ADDRESS, BLOCKED }

data class FeedOpmlEntryView(val title: String, val url: String, val siteUrl: String?, val category: String?, val problem: FeedOpmlSkipReason?) {
    val added: Boolean get() = problem == FeedOpmlSkipReason.ALREADY_A_SOURCE
}

data class FeedOpmlSkippedView(val title: String, val url: String, val reason: FeedOpmlSkipReason)

data class FeedOpmlImportView(val added: List<FeedSourceView>, val skipped: List<FeedOpmlSkippedView>)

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
