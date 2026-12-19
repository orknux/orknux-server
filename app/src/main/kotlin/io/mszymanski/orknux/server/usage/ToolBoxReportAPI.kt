package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.server.box.BoxSession
import io.mszymanski.orknux.server.llm.CHARS_PER_TOKEN
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionFrame
import io.mszymanski.orknux.server.llm.LlmSessionEvent
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.SessionFrames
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
 *
 * **What a tool costs in tokens is estimated, not counted.** No provider says
 * which part of a prompt was one tool's answer, so a call's result is counted
 * from its characters at [CHARS_PER_TOKEN] - the figure the rest of the product
 * turns characters into tokens with - rounded up per call. The result is the
 * one the transcript keeps, which is the one a later turn carries; a payload
 * [io.mszymanski.orknux.server.llm.SessionValueTrim] shortened is counted
 * shortened. Those are input: the model reads every answer again on each later
 * round. The other side is what the model *wrote* to make the call - its
 * arguments, output tokens - counted the same way from the arguments the
 * transcript keeps, which are redacted and may be shortened, so a call that
 * carried a secret or a very long argument is counted as it was kept. What the tool's declaration costs is read off the frames of the
 * sessions behind a row - the tool array as it was sent - and is what every
 * request carrying it pays again; null where none of those sessions kept a
 * frame declaring it (a workflow step, a tool reached through `tool_run`).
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
        /** Tools only: how many characters the call answered with; null for a box, or a call that has not answered. */
        val resultChars: Int? = null,
        /** Tools only: how many characters of arguments the model wrote to make the call; null for a box. */
        val argumentChars: Int? = null,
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
        return report(kept, filter, page, size, order, ascending, origins, declaredIn(kept.map { it.sessionId }.toSet()))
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
        return report(boxUses(filter), filter, page, size, order, ascending, emptyMap(), null)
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
                        waiting.forEach { made += Use(sessionId, it.actor, line.actor, it.at, workspaceId, resultChars = it.result?.length, argumentChars = it.content?.length ?: 0) }
                        waiting.clear()
                        speaking = line.actor
                    }
                    else -> if (speaking == null) waiting += line else made += Use(sessionId, line.actor, speaking, line.at, workspaceId, resultChars = line.result?.length, argumentChars = line.content?.length ?: 0)
                }
            }
            made + waiting.map { Use(sessionId, it.actor, null, it.at, workspaceId, resultChars = it.result?.length, argumentChars = it.content?.length ?: 0) }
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

    /**
     * What each of [sessionIds]' frames declared: the session's tool array as
     * it was last made, each tool to its declaration's estimated tokens, with
     * when the frame was made so the newest declaration wins. The summary is
     * left out, as a request leaves it out. A frame that cannot be read is
     * left out too: it is an estimate missing, not a report failing.
     */
    private fun declaredIn(sessionIds: Set<Long>): Map<Long, Declared> {
        if (sessionIds.isEmpty()) return emptyMap()
        return sessionIds.chunked(CHUNK).flatMap { chunk ->
            entities.createQuery("select f from LlmSessionFrame f where f.sessionId in :ids", LlmSessionFrame::class.java)
                .setParameter("ids", chunk).resultList
        }.mapNotNull { frame ->
            runCatching {
                frame.sessionId to Declared(
                    frame.updatedAt,
                    SessionFrames.decodeTools(frame.tools).associate { spec ->
                        spec.name to tokensOf(SessionFrames.encodeTools(listOf(spec.copy(summary = null))).length)
                    },
                )
            }.getOrNull()
        }.toMap()
    }

    /** One session's frame, read for the report: when it was made, and each tool it declares to its tokens. */
    private data class Declared(val at: OffsetDateTime, val tokens: Map<String, Long>)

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
        /** Tools only: the frames of the sessions behind the uses; null for boxes, which have no tokens to count. */
        declared: Map<Long, Declared>?,
    ): UseReportView {
        val ids = agentIds(uses.filter { it.agentId == null })
        val names = workspaces.findAllById(uses.mapNotNull { it.workspaceId }.toSet()).associate { it.id to it.name }
        // One row per tool (or box), agent and workspace: the same agent's name in two workspaces is two agents.
        val rows = uses.groupBy { Triple(it.subject, it.agent, it.workspaceId) }.map { (key, held) ->
            // An agent is linked where the row is one agent: one id across its uses, said by the line or found by name.
            val agents = held.mapNotNull { use -> use.agentId?.let { use.workspaceId to it } ?: use.workspaceId?.let { ws -> use.agent?.let { ids[ws to it]?.let { id -> ws to id } } } }.toSet()
            val origin = origins[key.first]
            val resultTokens = declared?.let { held.sumOf { use -> use.resultChars?.let(::tokensOf) ?: 0L } }
            val callTokens = declared?.let { held.sumOf { use -> use.argumentChars?.let(::tokensOf) ?: 0L } }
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
                resultTokens = resultTokens,
                averageResultTokens = resultTokens?.let { it.toDouble() / held.size },
                callTokens = callTokens,
                averageCallTokens = callTokens?.let { it.toDouble() / held.size },
                // The newest frame among the row's own sessions that declared the tool.
                definitionTokens = declared?.let { frames ->
                    held.map { it.sessionId }.distinct().mapNotNull { frames[it] }
                        .filter { key.first in it.tokens }.maxByOrNull { it.at }?.tokens?.get(key.first)
                },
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
            UseOrder.RESULT_TOKENS -> compareBy(nullsFirst()) { it.resultTokens }
            UseOrder.AVERAGE_RESULT_TOKENS -> compareBy(nullsFirst()) { it.averageResultTokens }
            UseOrder.DEFINITION_TOKENS -> compareBy(nullsFirst()) { it.definitionTokens }
            UseOrder.CALL_TOKENS -> compareBy(nullsFirst()) { it.callTokens }
            UseOrder.AVERAGE_CALL_TOKENS -> compareBy(nullsFirst()) { it.averageCallTokens }
        }
        val defaultDown = (order ?: UseOrder.USES) in setOf(
            UseOrder.USES, UseOrder.SESSIONS, UseOrder.LAST_AT,
            UseOrder.RESULT_TOKENS, UseOrder.AVERAGE_RESULT_TOKENS, UseOrder.DEFINITION_TOKENS,
            UseOrder.CALL_TOKENS, UseOrder.AVERAGE_CALL_TOKENS,
        )
        val turned = if (ascending ?: !defaultDown) column else column.reversed()
        val sorted = rows.sortedWith(turned.thenBy(text) { it.subject }.thenBy(nullsLast(text)) { it.agent }.thenBy(nullsLast(text)) { it.workspaceName })
        val take = (size ?: DEFAULT_PAGE).coerceIn(1, MAX_PAGE)
        val from = (page ?: 0).coerceAtLeast(0) * take
        return UseReportView(
            total = sorted.size,
            uses = uses.size,
            subjects = uses.map { it.subject }.distinct().size,
            agents = uses.mapNotNull { it.agent }.distinct().size,
            resultTokens = declared?.let { rows.sumOf { it.resultTokens ?: 0L } },
            callTokens = declared?.let { rows.sumOf { it.callTokens ?: 0L } },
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

        /** [chars] as tokens, rounded up: a call that answered anything put at least one into the conversation. */
        fun tokensOf(chars: Int): Long = (chars.toLong() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }
}

/** What a heading of the Tools or Boxes table orders by. */
enum class UseOrder { USES, SESSIONS, SUBJECT, AGENT, WORKSPACE, LAST_AT, RESULT_TOKENS, AVERAGE_RESULT_TOKENS, DEFINITION_TOKENS, CALL_TOKENS, AVERAGE_CALL_TOKENS }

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
    /** Tools only: the estimated tokens every call's result put into its conversation, across pages; null for boxes. */
    val resultTokens: Long? = null,
    /** Tools only: the estimated tokens the model wrote to make every call - its arguments, output - across pages; null for boxes. */
    val callTokens: Long? = null,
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
    /** Tools only: the estimated tokens the calls' results put into their conversations, in all and per call. */
    val resultTokens: Long? = null,
    val averageResultTokens: Double? = null,
    /** Tools only: the estimated tokens the tool's declaration adds to each request it is offered in; null where no frame says. */
    val definitionTokens: Long? = null,
    /** Tools only: the estimated tokens the model wrote to make the calls - their arguments, output - in all and per call. */
    val callTokens: Long? = null,
    val averageCallTokens: Double? = null,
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
