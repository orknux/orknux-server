package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The feeds page, for an agent: which sources the workspace reads, and their
 * latest items - those the person behind the call sees, which for an agent
 * working with nobody signed in is the sources shared with the workspace - enough to answer "what is new" or to summarise the morning's
 * news. Reading is offered to a scope that may not write; what a person has
 * read is theirs, not an agent's to mark.
 *
 * Adding a source is offered where writing is, so that a workspace's feeds can
 * be made again on another server - and only with somebody signed in behind
 * the call: a source goes into a person's list, as the page's Add puts it, and
 * an agent working alone has no list to put it in.
 */
@Service
class FeedTools(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val feeds: io.mszymanski.orknux.server.feed.FeedService,
    private val visibility: io.mszymanski.orknux.server.feed.FeedVisibility,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
    private val policy: io.mszymanski.orknux.server.feed.FeedPolicy,
    /** The feeds page's own Add, for its access check, its read of the feed and its audit entry. Lazy: it is a controller. */
    @param:org.springframework.context.annotation.Lazy private val feedApi: io.mszymanski.orknux.server.feed.FeedAPI,
    /** The person's lists, which a source is put in; and the list page's own Add, for a list they do not have yet. */
    private val lists: io.mszymanski.orknux.server.feed.FeedListService,
    @param:org.springframework.context.annotation.Lazy private val listApi: io.mszymanski.orknux.server.feed.FeedListAPI,
    /** The workspace's workflows, for a WORKFLOW source's by name. */
    private val workflows: io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository,
    private val setup: WorkspaceSetupTools,
    private val access: io.mszymanski.orknux.server.security.WorkspaceAccess,
) {

    fun specs(scope: OrknuxScope): List<ToolSpec> = reading() + if (scope.mayWrite) listOf(adding(), sharing()) else emptyList()

    private fun sharing() = ToolSpec(
        name = SHARE_LIST,
        description = "Shares one of your feed lists with the workspace, or makes it private again, as the Feeds page's " +
            "list menu does: the sources you put in it go with it either way. $LISTS answers your lists, and whether each is shared.",
        parameters = listOf(
            ToolParameterSpec("list", "Which of your lists: its name or id, from $LISTS.", required = true),
            ToolParameterSpec("shared", "true shares it with everybody in the workspace; false makes it yours alone.", required = true, schema = mapOf("type" to "boolean")),
        ),
    )

    private fun adding() = ToolSpec(
        name = CREATE_SOURCE,
        description = "Adds a source to the workspace's feeds (Explore -> Feeds), as the page's Add does: an RSS feed, a " +
            "web search, a workflow, or a Mastodon, Lemmy, Pixelfed, PeerTube or PieFed listing. It is read before it " +
            "is kept, so an address that is no feed is refused here. It goes into your list of that name - made if you " +
            "have none - or your default list, and is as shared as that list is. $SOURCES answers a source under the names this takes.",
        parameters = setup.parametersOf(INPUT, leaveOut = setOf("workspaceId", "workflowId", "listId")) + listOf(
            ToolParameterSpec("workflow", "A WORKFLOW source's workflow: its name or id.", required = false),
            ToolParameterSpec("list", "Which of your lists to put it in, by name; made if you have none of that name. Left out, your default list.", required = false),
            ToolParameterSpec(
                "updateEvery",
                "How often it is read; left out, the installation's default. Not for a WORKFLOW source, which its workflow's runs fill.",
                required = false,
                schema = mapOf("type" to "string", "enum" to io.mszymanski.orknux.server.feed.FeedUpdateEvery.entries.map { it.name }),
            ),
        ),
    )

    private fun reading(): List<ToolSpec> = listOf(
        ToolSpec(
            name = LISTS,
            description = "Your feed lists in this workspace (Explore -> Feeds), then the lists other people share with it: " +
                "each list's name, whether it is shared, whether it is your default, whose it is, and the names of the " +
                "sources in it you may read. ${CREATE_SOURCE} puts a source in a list by its name, and $SHARE_LIST shares one.",
            parameters = emptyList(),
        ),
        ToolSpec(
            name = SOURCES,
            description = "The workspace's news feeds (Explore -> Feeds): each source's name, whether it is an RSS feed, a workflow or a web search (with its query), how many items it holds and whether its last read failed.",
            parameters = emptyList(),
        ),
        ToolSpec(
            name = ITEMS,
            description = "The latest items of the workspace's feeds, newest first: source, title, link, date and the feed's own line about each - of one source, holding some words, published in a stretch of time, or any of those together. Read the article itself at its link with whatever web tool you hold.",
            parameters = listOf(
                ToolParameterSpec("source", "A source's name or id, for that source only; every source when absent.", required = false),
                ToolParameterSpec("query", "Words an item must all hold, in any case, in its title, summary, author or article text - the Feeds page's search; every item when absent.", required = false),
                ToolParameterSpec("since", "Only items published at or after this: a date (`2026-12-01`, from its start, UTC), a date and time with its offset (`2026-12-01T08:00:00+01:00`), or how long ago (`24h`, `7d`, `90m`, `2w`); no lower bound when absent.", required = false),
                ToolParameterSpec("until", "Only items published before this, in the same forms; a date runs to its end, so `since` and `until` both `2026-12-01` is that one day; no upper bound when absent.", required = false),
                ToolParameterSpec("limit", "How many items; $SOME by default, $MOST at most.", required = false),
            ),
        ),
    )

    fun handles(name: String): Boolean = name in NAMES

    fun run(scope: OrknuxScope, name: String, arguments: String): String = when (name) {
        SOURCES -> list(scope)
        CREATE_SOURCE -> if (!scope.mayWrite) {
            refuse("This conversation may read what is here, but not change it")
        } else {
            access.actingIn(scope.workspaceId, scope.actor) { add(scope, arguments) }
        }
        ITEMS -> latest(scope, runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull() ?: mapper.createObjectNode())
        LISTS -> access.actingIn(scope.workspaceId, scope.actor) { feedLists(scope) }
        SHARE_LIST -> if (!scope.mayWrite) {
            refuse("This conversation may read what is here, but not change it")
        } else {
            access.actingIn(scope.workspaceId, scope.actor) { share(scope, arguments) }
        }
        else -> refuse("There is no tool called $name")
    }

    private fun list(scope: OrknuxScope): String {
        val judge = policy.judge()
        return list(scope, judge)
    }

    private fun list(scope: OrknuxScope, judge: (io.mszymanski.orknux.server.feed.FeedPolicySubject) -> io.mszymanski.orknux.server.feed.FeedPolicyVerdict): String {
        val viewer = visibility.viewer()
        val workflowNames = workflowsOf(scope).associate { it.workflow.id to it.workflow.name }
        return mapper.writeValueAsString(
        mapOf(
            "sources" to visibility.readable(scope.workspaceId).map { source ->
                // What orknux_create_feed_source takes besides what is below, under its names: the listing a Mastodon,
                // Lemmy, Pixelfed, PeerTube or PieFed source reads, and whether a search asks for news.
                setup.echoed(
                    io.mszymanski.orknux.server.feed.FeedSourceView(source, 0, 0, null, 0),
                    INPUT,
                    leaveOut = setOf("workspaceId", "workflowId", "listId"),
                    writeOnly = emptySet(),
                ) + mapOf(
                    "workflow" to source.workflowId?.let(workflowNames::get),
                    "updateEvery" to io.mszymanski.orknux.server.feed.FeedUpdateEvery.of(source.fetchMinutes).name,
                    // The list it sits in, where it is the asker's own; another person's lists are theirs.
                    "list" to source.takeIf { viewer != null && it.createdBy == viewer }?.let { runCatching { lists.home(it).name }.getOrNull() },
                ) + mapOf(
                    // Why the installation's feed policy stops it being read; absent where it does not. Its items stay.
                    "blocked" to judge(io.mszymanski.orknux.server.feed.FeedPolicySubject.of(source)).message,
                    "id" to source.id,
                    "name" to source.name,
                    "kind" to source.kind.name,
                    // Whether everybody in the workspace reads it, or only the person who added it.
                    "shared" to source.shared,
                    "url" to source.url,
                    "query" to source.searchQuery,
                    // A Mastodon, Lemmy, Pixelfed, PeerTube or PieFed source's server, and the hashtag, account, community or channel it reads there.
                    "server" to source.fediverseInstance,
                    // A Lemmy or PieFed source reading a whole listing of its server names that listing instead: local, all or popular.
                    "reads" to (source.fediverseTarget ?: source.lemmyReads?.name?.lowercase()),
                    "items" to items.countBySourceId(requireNotNull(source.id)),
                    "lastRead" to source.lastFetchedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    "lastError" to if (source.kind == io.mszymanski.orknux.server.feed.FeedSourceKind.REDDIT) {
                        io.mszymanski.orknux.server.feed.REDDIT_RETIRED
                    } else {
                        source.lastError
                    },
                )
            },
            "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
        ),
        )
    }

    /** The Feeds page's own list of lists: the asker's, then those shared by others; nobody signed in has none. */
    private fun feedLists(scope: OrknuxScope): String {
        val held = listApi.feedLists(scope.workspaceId)
        val names = visibility.readable(scope.workspaceId).associate { it.id to it.name }
        return mapper.writeValueAsString(
            mapOf(
                "lists" to held.map { list ->
                    mapOf(
                        "id" to list.id,
                        "name" to list.name,
                        "shared" to list.shared,
                        "default" to list.isDefault,
                        "mine" to list.mine,
                        "owner" to list.ownerName,
                        "sources" to list.sourceIds.mapNotNull { names[it] },
                    )
                },
                "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
            ),
        )
    }

    /** The page's share and unshare, through its controller, for its access check and its audit entry. */
    private fun share(scope: OrknuxScope, arguments: String): String {
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        val viewer = visibility.viewer()
            ?: return refuse("A feed list is a person's, and nobody is signed in behind this call to own one")
        val asked = node.get("list")?.takeUnless { it.isNull }?.asString()?.trim()?.ifEmpty { null }
            ?: return refuse("Which list? Give its name or id, from $LISTS.")
        val shared = node.get("shared")?.let { if (it.isBoolean) it.booleanValue() else it.asString().trim().toBooleanStrictOrNull() }
            ?: return refuse("Shared or not? Give shared as true or false.")
        val mine = lists.of(scope.workspaceId, viewer)
        val list = mine.firstOrNull { it.id.toString() == asked } ?: mine.firstOrNull { it.name.equals(asked, ignoreCase = true) }
            ?: return refuse("You have no feed list called $asked here - $LISTS lists yours")
        val changed = listApi.updateFeedList(requireNotNull(list.id), null, null, shared)
        return mapper.writeValueAsString(
            mapOf(
                "list" to changed.name,
                "id" to changed.id,
                "shared" to changed.shared,
                "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
            ),
        )
    }

    private fun workflowsOf(scope: OrknuxScope) =
        workflows.findByWorkspaceId(scope.workspaceId, org.springframework.data.domain.PageRequest.of(0, OrknuxTools.MANY)).content

    /** The page's Add, through its controller, into the asker's list of the name given; then how often, through the page's Edit. */
    private fun add(scope: OrknuxScope, arguments: String): String {
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        val viewer = visibility.viewer()
            ?: return refuse("A feed source goes into a person's list, and nobody is signed in behind this call to own it")
        fun said(name: String) = node.get(name)?.takeUnless { it.isNull }?.asString()?.trim()?.ifEmpty { null }
        val every = said("updateEvery")?.let { asked ->
            io.mszymanski.orknux.server.feed.FeedUpdateEvery.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: return refuse("There is no updateEvery called $asked; it is one of " + io.mszymanski.orknux.server.feed.FeedUpdateEvery.entries.joinToString(", ") { it.name })
        }
        val workflowId = said("workflow")?.let { asked ->
            workflowsOf(scope).firstOrNull { it.workflow.id.toString() == asked || it.workflow.name.equals(asked, ignoreCase = true) }?.workflow?.id
                ?: return refuse("There is no workflow called $asked here")
        }
        if (said("kind") == null) return refuse("What kind of source? Give its kind.")
        // Read, checked and bound before a list is made for it, so a refusal of the arguments leaves nothing behind.
        val raw = setup.raw(scope, node, INPUT, leaveOut = setOf("workspaceId", "workflowId", "listId")) +
            mapOf("workspaceId" to scope.workspaceId, "workflowId" to workflowId)
        setup.bind(io.mszymanski.orknux.server.feed.AddFeedSourceInput::class.java, raw.filterValues { it != null })
        val made = said("list")?.let { asked ->
            lists.of(scope.workspaceId, viewer).firstOrNull { it.name.equals(asked, ignoreCase = true) }?.id
        }.let { held ->
            val madeList = if (held == null && said("list") != null) listApi.createFeedList(scope.workspaceId, requireNotNull(said("list"))).id else null
            try {
                feedApi.addFeedSource(
                    setup.bind(io.mszymanski.orknux.server.feed.AddFeedSourceInput::class.java, (raw + ("listId" to (held ?: madeList))).filterValues { it != null }),
                ) to (madeList != null)
            } catch (failure: Exception) {
                // A feed that could not be read is not a reason to have made somebody a list.
                madeList?.let { runCatching { listApi.deleteFeedList(it) } }
                throw failure
            }
        }
        val madeList = made.second
        val read = if (every != null && every != io.mszymanski.orknux.server.feed.FeedUpdateEvery.DEFAULT) {
            feedApi.updateFeedSource(made.first.id, null, null, every, null, null, null, null, null, null, null)
        } else {
            made.first
        }
        return mapper.writeValueAsString(
            mapOf(
                "created" to read.name,
                "id" to read.id,
                "kind" to read.kind.name,
                "shared" to read.shared,
                "list" to read.listId?.let { id -> lists.of(scope.workspaceId, viewer).firstOrNull { it.id == id }?.name },
                "listMade" to madeList,
                "updateEvery" to read.updateEvery.name,
                "items" to read.itemCount,
                "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
            ),
        )
    }

    private fun latest(scope: OrknuxScope, asked: JsonNode): String {
        // What the person behind the call sees - an agent with nobody signed in, the shared sources alone.
        val held = visibility.readable(scope.workspaceId)
        val named = asked.path("source").let { if (it.isNumber) it.asLong().toString() else if (it.isString) it.stringValue().trim() else null }
            ?.ifEmpty { null }
        val source = named?.let { wanted ->
            held.firstOrNull { it.id.toString() == wanted || it.name.equals(wanted, ignoreCase = true) }
                ?: return refuse("There is no feed source called $wanted here; $SOURCES lists them")
        }
        val limit = asked.path("limit").let { if (it.isNumber) it.asInt() else it.asString("").toIntOrNull() } ?: SOME
        val query = asked.path("query").takeIf { it.isString }?.stringValue()
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        val since = asked.path("since").asString("").trim().ifEmpty { null }?.let { said ->
            momentOf(said, now, endOfDay = false) ?: return refuse(unreadable("since", said))
        }
        val until = asked.path("until").asString("").trim().ifEmpty { null }?.let { said ->
            momentOf(said, now, endOfDay = true) ?: return refuse(unreadable("until", said))
        }
        if (since != null && until != null && !since.isBefore(until)) {
            return refuse("since (${since.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}) is not before until (${until.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}), so no item can be between them")
        }
        val listed = feeds.page(scope.workspaceId, source?.id, 0, limit.coerceIn(1, MOST), query, since, until, among = held.mapNotNull { it.id })
        val names = held.associate { it.id to it.name }
        return mapper.writeValueAsString(
            mapOf(
                // What the bounds were read as, so a model can say which stretch it looked at.
                "since" to since?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                "until" to until?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                "items" to listed.map { item ->
                    mapOf(
                        "source" to names[item.sourceId],
                        "title" to item.title,
                        "link" to item.link,
                        "published" to item.publishedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        "author" to item.author,
                        "summary" to item.summary,
                    )
                },
            ),
        )
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    private fun unreadable(field: String, said: String) =
        "$field \"$said\" is not a time: give a date (2026-12-01), a date and time with its offset (2026-12-01T08:00:00Z), or how long ago (24h, 7d, 90m, 2w)"

    companion object {
        const val SOURCES = "orknux_feeds"
        const val ITEMS = "orknux_feed_items"
        const val CREATE_SOURCE = "orknux_create_feed_source"
        const val LISTS = "orknux_feed_lists"
        const val SHARE_LIST = "orknux_share_feed_list"
        val NAMES = setOf(SOURCES, ITEMS, CREATE_SOURCE, LISTS, SHARE_LIST)

        /** What a source is added with, in the schema; read for the parameters and the read's names. */
        private const val INPUT = "AddFeedSourceInput"
        private const val SOME = 20
        private const val MOST = 100

        private val AGO = Regex("""^(\d{1,6})\s*([mhdw])$""", RegexOption.IGNORE_CASE)

        /**
         * A bound as an agent writes one: how long ago, a date, or a date and
         * time. A date is a whole day in UTC - its start as a lower bound and
         * the next day's start as an upper one, so a day given as both is that
         * day. A date and time without an offset is read as UTC.
         */
        fun momentOf(said: String, now: OffsetDateTime, endOfDay: Boolean): OffsetDateTime? {
            AGO.find(said)?.let { match ->
                val count = match.groupValues[1].toLong()
                return when (match.groupValues[2].lowercase()) {
                    "m" -> now.minusMinutes(count)
                    "h" -> now.minusHours(count)
                    "d" -> now.minusDays(count)
                    else -> now.minusWeeks(count)
                }
            }
            runCatching { return OffsetDateTime.parse(said) }
            runCatching { return LocalDateTime.parse(said).atOffset(ZoneOffset.UTC) }
            runCatching {
                val day = LocalDate.parse(said)
                return (if (endOfDay) day.plusDays(1) else day).atStartOfDay().atOffset(ZoneOffset.UTC)
            }
            return null
        }
    }
}
