package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.server.box.BoxSession
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionEvent
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import jakarta.persistence.EntityManager
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * Admin > Reports > Tools and Boxes: which agents used which tool, and which
 * agents opened which box, over the usage report's period and workspace - one
 * row per pair, and the sessions behind it a page at a time.
 *
 * Both are read from what a session already keeps rather than from a table of
 * their own. A box session names its box, its agent and the conversation it
 * belongs to. A tool call is a line of the transcript signed by the tool; the
 * agent that made it is the one whose setup line came before it in that
 * session - a session several agents take turns in says so by a setup line at
 * each turn - or, where the period begins after that line, the agent that
 * answers next.
 */
@Controller
class ToolBoxReportAPI(
    private val access: WorkspaceAccess,
    private val entities: EntityManager,
    private val workspaces: WorkspaceRepository,
    /** The plugins' tools, for which plugin brought a tool the report lists. */
    private val plugins: io.mszymanski.orknux.server.agent.PluginToolCaller,
) {

    /**
     * One tool call or box opened: which session, in which workspace, which
     * tool or box, which agent - by name, and by id where the line says it -
     * and when. [boxRef] is the box's, for a box.
     */
    private data class Use(
        val sessionId: Long,
        val subject: String,
        val agent: String?,
        val at: OffsetDateTime,
        val workspaceId: Long? = null,
        val agentId: Long? = null,
        val boxRef: String? = null,
    )

    @QueryMapping
    @Transactional(readOnly = true)
    fun toolReport(
        @Argument filter: UsageReportFilter?,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument order: UseOrder?,
        @Argument ascending: Boolean?,
    ): UseReportView {
        access.requireAdmin()
        val uses = toolUses(filter)
        val origins = originsOf(uses)
        val kept = filter?.origin?.takeIf { it.isNotBlank() }?.let { wanted -> uses.filter { origins.getValue(it.subject).key == wanted } } ?: uses
        return report(kept, filter, page, size, order, ascending, origins)
            .copy(origins = origins.values.groupBy { it.key }.map { (key, held) -> UseOriginView(key, held.first().label, uses.count { origins.getValue(it.subject).key == key }) }
                .sortedWith(compareBy({ ORIGIN_ORDER.indexOf(it.key.substringBefore(':')) }, { it.label.lowercase() })))
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun toolReportSessions(
        @Argument filter: UsageReportFilter?,
        @Argument subject: String,
        @Argument agent: String?,
        @Argument workspaceId: Long?,
        @Argument page: Int?,
        @Argument size: Int?,
    ): UseSessionPageView {
        access.requireAdmin()
        return sessions(toolUses(filter).filter { it.subject == subject && it.agent == agent && (workspaceId == null || it.workspaceId == workspaceId) }, page, size)
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun boxReport(
        @Argument filter: UsageReportFilter?,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument order: UseOrder?,
        @Argument ascending: Boolean?,
    ): UseReportView {
        access.requireAdmin()
        return report(boxUses(filter), filter, page, size, order, ascending, emptyMap())
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun boxReportSessions(
        @Argument filter: UsageReportFilter?,
        @Argument subject: String,
        @Argument agent: String?,
        @Argument workspaceId: Long?,
        @Argument page: Int?,
        @Argument size: Int?,
    ): UseSessionPageView {
        access.requireAdmin()
        return sessions(boxUses(filter).filter { it.subject == subject && it.agent == agent && (workspaceId == null || it.workspaceId == workspaceId) }, page, size)
    }

    /** The sessions of the workspace asked for, or of every workspace; null where no workspace narrows it. */
    private fun sessionsIn(workspaceId: Long?, ids: Collection<Long>): Map<Long, LlmSession> {
        if (ids.isEmpty()) return emptyMap()
        return ids.chunked(CHUNK).flatMap { chunk ->
            entities.createQuery("select s from LlmSession s where s.id in :ids", LlmSession::class.java)
                .setParameter("ids", chunk).resultList
        }.filter { workspaceId == null || it.workspaceId == workspaceId }.associateBy { requireNotNull(it.id) }
    }

    private fun toolUses(filter: UsageReportFilter?): List<Use> {
        val period = UsageReportAPI.Period.of(filter)
        // The calls, and the lines that say who was speaking: a setup line at each turn, and the answers.
        val lines = entities.createQuery(
            "select e from LlmSessionEvent e where e.kind in :kinds and e.at >= :from and e.at < :to order by e.sessionId, e.id",
            LlmSessionEvent::class.java,
        )
            .setParameter("kinds", listOf(LlmSessionEventKind.TOOL, LlmSessionEventKind.AGENT_DETAILS, LlmSessionEventKind.AGENT))
            .setParameter("from", period.from)
            .setParameter("to", period.to)
            .resultList
        val kept = sessionsIn(filter?.workspaceId, lines.map { it.sessionId }.toSet())
        return lines.filter { it.sessionId in kept }.groupBy { it.sessionId }.flatMap { (sessionId, held) ->
            val workspaceId = kept[sessionId]?.workspaceId
            var speaking: String? = null
            val made = mutableListOf<Use>()
            val waiting = mutableListOf<LlmSessionEvent>()
            held.forEach { line ->
                when (line.kind) {
                    LlmSessionEventKind.AGENT_DETAILS -> speaking = line.actor
                    // Calls made before any setup line in the period are the next answer's.
                    LlmSessionEventKind.AGENT -> if (speaking == null) {
                        waiting.forEach { made += Use(sessionId, it.actor, line.actor, it.at, workspaceId) }
                        waiting.clear()
                        speaking = line.actor
                    }
                    else -> if (speaking == null) waiting += line else made += Use(sessionId, line.actor, speaking, line.at, workspaceId)
                }
            }
            made + waiting.map { Use(sessionId, it.actor, null, it.at, workspaceId) }
        }.filter { matches(filter, it) }
    }

    private fun boxUses(filter: UsageReportFilter?): List<Use> {
        val period = UsageReportAPI.Period.of(filter)
        val opened = entities.createQuery(
            "select b from BoxSession b where b.createdAt >= :from and b.createdAt < :to",
            BoxSession::class.java,
        )
            .setParameter("from", period.from)
            .setParameter("to", period.to)
            .resultList
            .filter { filter?.workspaceId == null || it.workspaceId == filter.workspaceId }
        return opened.map { Use(it.llmSessionId, it.boxName, it.agentName, it.createdAt, it.workspaceId, it.agentId, it.boxRef) }.filter { matches(filter, it) }
    }

    /**
     * The search narrows by the tool's or box's own name, and nothing else. It
     * used to match the agent's name too, so "agent" kept every tool any agent
     * called "... Agent" had used - which reads as a search that does nothing.
     */
    private fun matches(filter: UsageReportFilter?, use: Use): Boolean {
        val said = filter?.search?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        return use.subject.contains(said, ignoreCase = true)
    }

    /**
     * Where each tool the uses name comes from - a workspace's own, a plugin's,
     * an MCP server's or the server's own - decided as the MCP token form
     * decides it: an MCP server's tool says so by its `__`, a plugin's is one a
     * loaded plugin declares, a workspace's is one of the workspace's tools,
     * and the rest are built in. A workspace's tool keeps its id, for a link.
     */
    private fun originsOf(uses: List<Use>): Map<String, Origin> {
        // By the plugin's own name, read once per plugin: its tools share one load of it.
        val fromPlugins = runCatching {
            val all = plugins.all()
            val named = all.distinctBy { it.pluginKey }.associate { it.pluginKey to (runCatching { it.plugin.name }.getOrNull() ?: it.pluginKey) }
            all.associate { it.name to (it.pluginKey to named.getValue(it.pluginKey)) }
        }.getOrDefault(emptyMap())
        val names = uses.map { it.subject }.toSet()
        val inWorkspaces = uses.mapNotNull { it.workspaceId }.toSet()
        val own = if (inWorkspaces.isEmpty()) emptyList() else entities.createQuery(
            "select t from AgentTool t where t.workspaceId in :ws",
            io.mszymanski.orknux.server.agent.AgentTool::class.java,
        ).setParameter("ws", inWorkspaces).resultList.filter { it.name in names }
        return names.associateWith { name ->
            val tool = own.firstOrNull { it.name == name }
            when {
                name.contains("__") -> Origin("MCP_SERVER", "MCP servers")
                name in fromPlugins -> fromPlugins.getValue(name).let { (key, label) -> Origin("PLUGIN:$key", label) }
                tool != null -> Origin("WORKSPACE", "Workspace tools", tool.id, tool.workspaceId)
                else -> Origin("BUILT_IN", "Built in")
            }
        }
    }

    /** Where a tool comes from: [key] is what the filter sends back, [label] what it shows. */
    private data class Origin(val key: String, val label: String, val toolId: Long? = null, val toolWorkspaceId: Long? = null)

    /** Each agent the uses name, by workspace and name, to its id where that is one agent. */
    private fun agentIds(uses: List<Use>): Map<Pair<Long, String>, Long> {
        val wanted = uses.mapNotNull { use -> use.workspaceId?.let { ws -> use.agent?.let { ws to it } } }.toSet()
        if (wanted.isEmpty()) return emptyMap()
        return entities.createQuery("select a from Agent a where a.workspaceId in :ws", io.mszymanski.orknux.server.agent.Agent::class.java)
            .setParameter("ws", wanted.map { it.first }.toSet()).resultList
            .filter { (it.workspaceId to it.name) in wanted }
            .groupBy { it.workspaceId to it.name }
            .filterValues { it.size == 1 }
            .mapValues { (_, held) -> requireNotNull(held.single().id) }
    }

    private fun report(
        uses: List<Use>,
        filter: UsageReportFilter?,
        page: Int?,
        size: Int?,
        order: UseOrder?,
        ascending: Boolean?,
        origins: Map<String, Origin>,
    ): UseReportView {
        val ids = agentIds(uses.filter { it.agentId == null })
        val names = workspaces.findAllById(uses.mapNotNull { it.workspaceId }.toSet()).associate { it.id to it.name }
        // One row per tool (or box), agent and workspace: the same agent's name in two workspaces is two agents.
        val rows = uses.groupBy { Triple(it.subject, it.agent, it.workspaceId) }.map { (key, held) ->
            // An agent is linked where the row is one agent: one id across its uses, said by the line or found by name.
            val agents = held.mapNotNull { use -> use.agentId?.let { use.workspaceId to it } ?: use.workspaceId?.let { ws -> use.agent?.let { ids[ws to it]?.let { id -> ws to id } } } }.toSet()
            val origin = origins[key.first]
            UseRowView(
                subject = key.first,
                agent = key.second,
                uses = held.size,
                sessions = held.map { it.sessionId }.distinct().size,
                lastAt = held.maxOf { it.at }.format(ISO),
                workspaceId = key.third,
                workspaceName = key.third?.let { names[it] },
                agentId = agents.singleOrNull()?.second,
                agentWorkspaceId = agents.singleOrNull()?.first,
                boxRef = held.mapNotNull { it.boxRef }.distinct().singleOrNull(),
                origin = origin?.key,
                originLabel = origin?.label,
                toolId = origin?.toolId,
                toolWorkspaceId = origin?.toolWorkspaceId,
            )
        }
        val text = String.CASE_INSENSITIVE_ORDER
        val column: Comparator<UseRowView> = when (order ?: UseOrder.USES) {
            UseOrder.USES -> compareBy { it.uses }
            UseOrder.SESSIONS -> compareBy { it.sessions }
            UseOrder.SUBJECT -> compareBy(text) { it.subject }
            UseOrder.AGENT -> compareBy(nullsLast(text)) { it.agent }
            UseOrder.WORKSPACE -> compareBy(nullsLast(text)) { it.workspaceName }
            UseOrder.LAST_AT -> compareBy { it.lastAt }
        }
        val defaultDown = (order ?: UseOrder.USES) in setOf(UseOrder.USES, UseOrder.SESSIONS, UseOrder.LAST_AT)
        val turned = if (ascending ?: !defaultDown) column else column.reversed()
        val sorted = rows.sortedWith(turned.thenBy(text) { it.subject }.thenBy(nullsLast(text)) { it.agent }.thenBy(nullsLast(text)) { it.workspaceName })
        val take = (size ?: DEFAULT_PAGE).coerceIn(1, MAX_PAGE)
        val from = (page ?: 0).coerceAtLeast(0) * take
        return UseReportView(
            total = sorted.size,
            uses = uses.size,
            subjects = uses.map { it.subject }.distinct().size,
            agents = uses.mapNotNull { it.agent }.distinct().size,
            rows = sorted.drop(from).take(take),
            origins = emptyList(),
        )
    }

    private fun sessions(uses: List<Use>, page: Int?, size: Int?): UseSessionPageView {
        val bySession = uses.groupBy { it.sessionId }
        val held = sessionsIn(null, bySession.keys)
        val names = workspaces.findAllById(held.values.map { it.workspaceId }.toSet()).associate { it.id to it.name }
        // The most recently used first, so the newest are on the first page.
        val ordered = bySession.entries.sortedByDescending { (_, list) -> list.maxOf { it.at } }
        val take = (size ?: SESSION_PAGE).coerceIn(1, MAX_PAGE)
        val from = (page ?: 0).coerceAtLeast(0) * take
        return UseSessionPageView(
            total = ordered.size,
            items = ordered.drop(from).take(take).map { (sessionId, list) ->
                val session = held[sessionId]
                UseSessionView(
                    sessionId = sessionId,
                    workspaceId = session?.workspaceId,
                    workspaceName = session?.workspaceId?.let { names[it] },
                    title = session?.let { it.title ?: it.sessionKey },
                    uses = list.size,
                    lastAt = list.maxOf { it.at }.format(ISO),
                )
            },
        )
    }

    private companion object {
        const val DEFAULT_PAGE = 25
        const val SESSION_PAGE = 5
        const val MAX_PAGE = 200
        /** The order the type filter lists where tools come from. */
        val ORIGIN_ORDER = listOf("BUILT_IN", "WORKSPACE", "PLUGIN", "MCP_SERVER")
        /** How many ids one `in` list carries: well under what either database takes. */
        const val CHUNK = 500
        val ISO: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    }
}

/** What a heading of the Tools or Boxes table orders by. */
enum class UseOrder { USES, SESSIONS, SUBJECT, AGENT, WORKSPACE, LAST_AT }

data class UseReportView(
    /** Rows - tool or box and agent pairs - across pages. */
    val total: Int,
    /** Calls made, or box sessions opened, in all. */
    val uses: Int,
    /** How many tools or boxes. */
    val subjects: Int,
    /** How many agents. */
    val agents: Int,
    val rows: List<UseRowView>,
    /** Tools only: where the period's tools come from, for the type filter - each with its calls, before the filter. */
    val origins: List<UseOriginView>,
)

/** One place tools come from: [key] to filter by, [label] to show, and the calls made to its tools. */
data class UseOriginView(val key: String, val label: String, val uses: Int)

data class UseRowView(
    /** The tool's or the box's name. */
    val subject: String,
    /** The agent's name; null where the transcript does not say. */
    val agent: String?,
    val uses: Int,
    val sessions: Int,
    val lastAt: String,
    /** The workspace the uses were in; null for a session since removed. */
    val workspaceId: Long? = null,
    val workspaceName: String? = null,
    /** The agent's id and workspace, where the row is one agent that still exists; for a link. */
    val agentId: Long? = null,
    val agentWorkspaceId: Long? = null,
    /** Boxes only: the box's ref, for a link. */
    val boxRef: String? = null,
    /** Tools only: where the tool comes from, as [UseOriginView.key], and in words. */
    val origin: String? = null,
    val originLabel: String? = null,
    /** Tools only: a workspace's own tool's id and workspace, for a link. */
    val toolId: Long? = null,
    val toolWorkspaceId: Long? = null,
)

data class UseSessionPageView(val total: Int, val items: List<UseSessionView>)

data class UseSessionView(
    val sessionId: Long,
    /** Null for a session since removed. */
    val workspaceId: Long?,
    val workspaceName: String?,
    val title: String?,
    val uses: Int,
    val lastAt: String,
)
