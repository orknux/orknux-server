package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.box.BoxKind
import io.mszymanski.orknux.server.box.BoxRepository
import io.mszymanski.orknux.server.box.BoxSession
import io.mszymanski.orknux.server.box.BoxSessionRepository
import io.mszymanski.orknux.server.box.BoxTools
import io.mszymanski.orknux.server.box.LOCAL_BOX_LABEL
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionEvent
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.SessionFamily
import io.mszymanski.orknux.server.llm.SessionVisibility
import io.mszymanski.orknux.server.workspace.AuditRedaction
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * What a chat's conversation has set going, for the panel on the right of the
 * chat: the agents it asked and the box sessions it worked in.
 *
 * A long agent chat with many box commands and an ask or two has no overview
 * otherwise - the calls are in the thread, one card each, and which of the asked
 * agents is still working is a question the session page answers one at a time.
 * Everything here is read off rows the conversation already writes; nothing is
 * asked of a box or a model, because the panel is read every few seconds while a
 * turn runs.
 *
 * The chat's owner only, as every door onto a chat is; somebody else's chat is
 * refused as one that is not there.
 */
@Controller
class ChatSidePanelAPI(
    private val chats: ChatService,
    private val ownership: ChatOwnership,
    private val sessions: LlmSessionRepository,
    private val events: LlmSessionEventRepository,
    private val calls: ChatSideToolCalls,
    private val family: SessionFamily,
    private val visibility: SessionVisibility,
    private val boxSessions: BoxSessionRepository,
    private val boxes: BoxRepository,
    private val agents: AgentRepository,
    private val models: LlmModelRepository,
    private val providers: ModelProviderRepository,
    private val settings: InstallationSettings,
    /** Lazily, as [io.mszymanski.orknux.server.llm.LlmSessionAPI] reaches it: it is the bigger bean. */
    private val asks: org.springframework.beans.factory.ObjectProvider<AgentRunTools>,
    private val mapper: ObjectMapper,
) {

    @QueryMapping
    @Transactional(readOnly = true)
    fun chatSidePanel(@Argument chatId: Long): ChatSidePanelView {
        val chat = chats.session(chatId) ?: throw ChatSessionNotFoundException(chatId)
        ownership.requireOwn(chat)
        val root = chat.llmSessionId?.let { sessions.findByIdOrNull(it) }
            ?: return ChatSidePanelView(emptyList(), emptyList())
        val rootId = requireNotNull(root.id)
        return ChatSidePanelView(subagents = subagentsOf(rootId), boxes = boxesOf(root))
    }

    // ------------------------------------------------------------- subagents

    /** Every session started under the chat's, at any depth, in the order they were started. */
    private fun subagentsOf(root: Long): List<ChatSubagentView> {
        val reader = visibility.reader()
        val below = descendants(root, depth = 1).filter { (child, _) -> visibility.mayRead(child, reader) }
        if (below.isEmpty()) return emptyList()
        val ids = below.mapNotNull { (child, _) -> child.id }
        val open = events.unfinishedAmong(ids).toSet()
        val window = settings.sessionsActiveWindowSeconds().toLong()
        return below.map { (child, depth) -> subagent(child, depth, requireNotNull(child.id) in open, window) }
    }

    private fun descendants(parent: Long, depth: Int): List<Pair<LlmSession, Int>> {
        if (depth > MOST_DEPTH) return emptyList()
        return sessions.findByParentSessionIdOrderByCreatedAtAscIdAsc(parent).flatMap { child ->
            listOf(child to depth) + descendants(requireNotNull(child.id), depth + 1)
        }
    }

    private fun subagent(session: LlmSession, depth: Int, unfinished: Boolean, window: Long): ChatSubagentView {
        val id = requireNotNull(session.id)
        val details = session.agentDetails?.let { runCatching { mapper.readTree(it) }.getOrNull() }
        val agentName = details?.path("agent")?.let(::text)?.takeIf { it.isNotBlank() }
        val modelName = details?.path("model")?.let(::text)?.takeIf { it.isNotBlank() }
        val agentId = details?.path("agentId")?.takeIf { it.isNumber }?.asLong()
        val provider = providerOf(agentId, modelName)
        val newest = events.latest(id, STEP_KINDS, PageRequest.of(0, DOING_ROWS))
        val status = statusOf(session, unfinished, window, newest)
        val doing = doingOf(id, status, newest)
        return ChatSubagentView(
            sessionId = id,
            title = session.title ?: session.sessionKey,
            agentName = agentName,
            modelName = modelName,
            providerName = provider?.name,
            providerType = provider?.type ?: modelName?.let { providerTypeByName(session.workspaceId, it) },
            icon = agentId?.let { agents.findByIdOrNull(it) }?.icon?.takeIf { it.isNotBlank() },
            status = status,
            doing = doing?.text,
            doingKind = doing?.kind,
            depth = depth,
            startedAt = session.createdAt.toString(),
            lastActivityAt = session.lastEventAt?.toString(),
            inputTokens = session.spentInputTokens,
            outputTokens = session.spentOutputTokens,
            url = "/workspace/${session.workspaceId}/sessions/$id",
        )
    }

    /**
     * Whether an asked agent is working, waiting, or how it ended.
     *
     * Working and waiting are read off the future this process holds for the
     * ask, as `agent_asks` reads them. With none - an ask answered, one a
     * restart took, or a session opened under the chat by something other than
     * an ask - a line still open is believed only while something was written
     * within the installation's active window, the half of the sessions list's
     * rule that does not need a run or a task: a line a dead turn left open
     * would otherwise read working for ever. Past that, the last thing the
     * session said decides between failed, stopped and done, by the same
     * sentences `agent_asks` reads.
     */
    private fun statusOf(session: LlmSession, unfinished: Boolean, window: Long, newest: List<LlmSessionEvent>): ChatSubagentStatus {
        val id = requireNotNull(session.id)
        val runs = asks.getObject()
        if (runs.working(id)) return if (runs.waitsForSlot(id)) ChatSubagentStatus.WAITING else ChatSubagentStatus.WORKING
        val recent = (session.lastEventAt ?: session.createdAt).isAfter(OffsetDateTime.now().minusSeconds(window))
        if (recent && (unfinished || session.lastEventAt == null)) return ChatSubagentStatus.WORKING
        val last = lastEnding(id, newest)
        if (last?.kind == LlmSessionEventKind.SYSTEM) {
            val said = last.content.orEmpty()
            if (said.contains(COULD_NOT_ANSWER)) return ChatSubagentStatus.FAILED
            if (said.startsWith(AgentRunTools.STOPPED_BY)) return ChatSubagentStatus.STOPPED
        }
        return ChatSubagentStatus.DONE
    }

    /**
     * The newest answer or machinery note: among the rows already read where
     * one is, and asked for only where the newest few are all calls and
     * thinking - a session that ended in a burst of calls.
     */
    private fun lastEnding(id: Long, newest: List<LlmSessionEvent>): LlmSessionEvent? =
        newest.firstOrNull { it.kind in ENDINGS } ?: events.latest(id, ENDINGS, PageRequest.of(0, 1)).firstOrNull()

    /** One line and what kind of step it is the line of. */
    data class Doing(val text: String, val kind: ChatSubagentStepKind)

    /**
     * What the panel says under an asked agent's name: what it is doing now,
     * or how it ended.
     *
     * Working, it is the newest call still waiting for its tool - a round of
     * parallel calls is several, and the newest is the one just made - and
     * otherwise the newest step of any kind: the call just answered, the
     * reasoning going on, the answer it has started giving. Waiting, it is
     * nothing, because nothing has happened yet and the interface says so in
     * its own words. Ended, it is the start of the answer, or the sentence the
     * machinery left when there was none.
     *
     * Read off the newest [DOING_ROWS] lines, which the status has already
     * asked for, so the line costs no query of its own in the usual case.
     */
    private fun doingOf(id: Long, status: ChatSubagentStatus, newest: List<LlmSessionEvent>): Doing? {
        val event = when (status) {
            ChatSubagentStatus.WAITING -> return null
            ChatSubagentStatus.WORKING ->
                newest.firstOrNull { it.kind == LlmSessionEventKind.TOOL && it.result == null } ?: newest.firstOrNull()
            ChatSubagentStatus.DONE ->
                newest.firstOrNull { it.kind == LlmSessionEventKind.AGENT }
                    ?: events.latest(id, listOf(LlmSessionEventKind.AGENT), PageRequest.of(0, 1)).firstOrNull()
                    ?: lastEnding(id, newest)
            ChatSubagentStatus.FAILED, ChatSubagentStatus.STOPPED -> lastEnding(id, newest)
        } ?: return null
        val step = stepOf(event, running = status == ChatSubagentStatus.WORKING, most = MOST_DOING)
        val text = if (step.kind == ChatSubagentStepKind.TOOL) {
            listOfNotNull(step.title, step.summary).joinToString(TOOL_SEPARATOR)
        } else {
            step.summary
        }
        return text?.takeIf { it.isNotBlank() }?.let { Doing(clip(it, MOST_DOING), step.kind) }
    }

    /**
     * The newest steps an asked agent took, oldest of them first, for the
     * panel's row opened out. Only asked for by a row somebody opened, so the
     * panel's every-few-seconds read does not pay for it.
     *
     * The chat's owner was checked by [chatSidePanel], which is the only way
     * to a [ChatSubagentView]; a step is only `running` on an agent that is
     * working, because a line a dead turn left open is not running.
     */
    @SchemaMapping(typeName = "ChatSubagent", field = "recent")
    @Transactional(readOnly = true)
    fun recent(subagent: ChatSubagentView, @Argument limit: Int?): List<ChatSubagentStepView> =
        stepsOf(subagent.sessionId, subagent.status, limit)

    /**
     * The same steps for one asked agent alone, which is what the panel asks
     * for a row opened out: through [chatSidePanel] it would be every row's
     * status read again to get one row's steps.
     *
     * Only for a session under this chat's that its owner may read; any other
     * is answered as a chat that is not there, as every refusal here is.
     */
    @QueryMapping
    @Transactional(readOnly = true)
    fun chatSubagentSteps(@Argument chatId: Long, @Argument sessionId: Long, @Argument limit: Int?): List<ChatSubagentStepView> {
        val chat = chats.session(chatId) ?: throw ChatSessionNotFoundException(chatId)
        ownership.requireOwn(chat)
        val root = chat.llmSessionId?.let { sessions.findByIdOrNull(it) } ?: throw ChatSessionNotFoundException(chatId)
        val reader = visibility.reader()
        val (session, _) = descendants(requireNotNull(root.id), depth = 1)
            .firstOrNull { (child, _) -> child.id == sessionId && visibility.mayRead(child, reader) }
            ?: throw ChatSessionNotFoundException(chatId)
        val unfinished = events.unfinishedAmong(listOf(sessionId)).isNotEmpty()
        val window = settings.sessionsActiveWindowSeconds().toLong()
        val newest = events.latest(sessionId, STEP_KINDS, PageRequest.of(0, DOING_ROWS))
        return stepsOf(sessionId, statusOf(session, unfinished, window, newest), limit)
    }

    private fun stepsOf(sessionId: Long, status: ChatSubagentStatus, limit: Int?): List<ChatSubagentStepView> {
        val wanted = (limit ?: DEFAULT_RECENT).coerceIn(1, MOST_RECENT)
        val running = status == ChatSubagentStatus.WORKING
        return events.latest(sessionId, STEP_KINDS, PageRequest.of(0, wanted))
            .map { stepOf(it, running, MOST_SUMMARY) }
            .asReversed()
    }

    /**
     * One line of a session as a step: a call by its tool's name and its most
     * telling argument, anything else by its kind and the start of its text -
     * the end of reasoning still going, which is where the thinking is.
     *
     * Never a secret, as far as reading can promise: a call's arguments were
     * redacted when they were written, and are read here by a short list of
     * keys that say what a call was about ([TELLING]) and redacted again, so a
     * row written before the redaction existed and a field named `password`
     * both stay out. What the agent wrote is put through the narrow
     * redaction, the known token shapes, as its output is everywhere else.
     */
    private fun stepOf(event: LlmSessionEvent, running: Boolean, most: Int): ChatSubagentStepView {
        val open = running && event.unfinished
        return when (event.kind) {
            LlmSessionEventKind.TOOL -> ChatSubagentStepView(
                ChatSubagentStepKind.TOOL, event.actor, argumentOf(event.content, most), event.at.toString(), open,
            )
            LlmSessionEventKind.AGENT -> ChatSubagentStepView(
                ChatSubagentStepKind.ANSWER, "Answer", prose(event.content, most, fromEnd = false), event.at.toString(), false,
            )
            LlmSessionEventKind.THINKING -> ChatSubagentStepView(
                ChatSubagentStepKind.THINKING, "Thinking", prose(event.content, most, fromEnd = open), event.at.toString(), open,
            )
            else -> ChatSubagentStepView(
                ChatSubagentStepKind.NOTE, "Note", prose(event.content, most, fromEnd = false), event.at.toString(), false,
            )
        }
    }

    /** The first of [TELLING] a call's arguments hold, as one line. */
    private fun argumentOf(content: String?, most: Int): String? {
        val arguments = content?.let { runCatching { mapper.readTree(it) }.getOrNull() }?.takeIf { it.isObject } ?: return null
        for (key in TELLING) {
            val value = arguments.path(key)
            val said = when {
                value.isString -> value.stringValue()
                value.isNumber || value.isBoolean -> value.toString()
                value.isArray -> value.mapNotNull { text(it) }.joinToString(" ")
                else -> null
            }
            val line = said?.let(::flat)?.takeIf { it.isNotEmpty() } ?: continue
            return clip(AuditRedaction.redact(line), most)
        }
        return null
    }

    private fun prose(content: String?, most: Int, fromEnd: Boolean): String? {
        val line = content?.let(::flat)?.takeIf { it.isNotEmpty() }?.let(AuditRedaction::redactObvious) ?: return null
        if (line.length <= most) return line
        return if (fromEnd) ELLIPSIS + line.takeLast(most - 1).trimStart() else clip(line, most)
    }

    private fun flat(text: String): String = text.replace(WHITESPACE, " ").trim()

    private fun clip(text: String, most: Int): String =
        if (text.length <= most) text else text.take(most - 1).trimEnd() + ELLIPSIS

    /**
     * The provider of the model the session's setup names: the agent's own
     * model's, where that is still the model of that name. A model a workflow
     * node chose instead, or one renamed since, has no provider said rather
     * than a guessed one.
     */
    private fun providerOf(agentId: Long?, modelName: String?): ModelProvider? {
        val agent = agentId?.let { agents.findByIdOrNull(it) } ?: return null
        val model = agent.modelId?.let { models.findByIdOrNull(it) } ?: return null
        if (modelName != null && model.name != modelName) return null
        return providers.findByIdOrNull(model.providerId)
    }

    /**
     * The kind of provider a recorded model name is served by in the
     * workspace, for a row whose agent has gone - a temporary agent dismissed -
     * or moved to another model since. Only where every model of that name
     * there agrees: the face is a guess the name can settle, never one it
     * has to pick between.
     */
    private fun providerTypeByName(workspaceId: Long, modelName: String): ProviderType? =
        providers.findByWorkspaceId(workspaceId, Sort.unsorted())
            .filter { provider -> models.findByProviderIdAndName(requireNotNull(provider.id), modelName) != null }
            .map { it.type }
            .distinct()
            .singleOrNull()

    // ------------------------------------------------------------------ boxes

    /**
     * The box sessions the conversation's family opened, grouped by box - the
     * box most recently opened on first - with each one's last command and
     * whether a command is still running in it.
     *
     * The status is the one last recorded, not the box's live word: asking a
     * box for every session on every refresh is what this panel must not do.
     * The session page's Box panel asks it.
     */
    private fun boxesOf(root: LlmSession): List<ChatBoxView> {
        val members = family.of(requireNotNull(root.id))
        val rows = boxSessions.findByLlmSessionIdInOrderByCreatedAtDescIdDesc(members)
        if (rows.isEmpty()) return emptyList()
        val commands = commandsIn(members)
        return rows.groupBy { it.boxRef }.map { (ref, held) ->
            val first = held.first()
            ChatBoxView(
                id = ref,
                name = first.boxName,
                label = labelOf(first),
                url = "/workspace/${root.workspaceId}/boxes/$ref",
                sessions = held.map { row -> boxSession(row, root, commands[row.id]) },
            )
        }
    }

    private fun boxSession(row: BoxSession, root: LlmSession, seen: Commands?): ChatBoxSessionView = ChatBoxSessionView(
        id = requireNotNull(row.id),
        status = row.status,
        active = row.open,
        openedAt = row.createdAt.toString(),
        lastUsedAt = row.lastUsedAt?.toString(),
        openedBy = row.agentName,
        lastCommand = seen?.last,
        lastCommandAt = seen?.lastAt,
        commandRunning = row.open && seen?.running == true,
        url = "/workspace/${root.workspaceId}/sessions/${root.id}?box=${row.id}",
    )

    private fun labelOf(row: BoxSession): String? =
        if (row.boxKind == BoxKind.LOCAL) LOCAL_BOX_LABEL else row.boxId?.let { boxes.findByIdOrNull(it) }?.label

    /** What the transcripts say about one box session's commands. */
    private class Commands(var last: String? = null, var lastAt: String? = null, var running: Boolean = false)

    /**
     * Each box session's last command and whether one is running, read off the
     * conversation's own calls to `orkbox_exec` and `orkbox_execution` rather
     * than off the box. A call with no result yet
     * is one being waited on; a result that says `running` is a command left
     * going, until a later look at the same execution says otherwise. The newest
     * [MOST_CALLS] only: a long conversation's earlier commands decide nothing
     * the newer ones do not.
     */
    private fun commandsIn(members: List<Long>): Map<Long, Commands> {
        val newest = calls.newest(members, ACTORS, PageRequest.of(0, MOST_CALLS))
        val found = mutableMapOf<Long, Commands>()
        val executions = mutableMapOf<Pair<Long, String>, String>()
        val waiting = mutableSetOf<Long>()
        // Oldest first, so a later look at an execution overrides an earlier one.
        newest.asReversed().forEach { event ->
            val (tool, arguments) = unwrapped(event) ?: return@forEach
            val box = arguments.path("session").let { if (it.isNumber) it.asLong() else text(it)?.trim()?.toLongOrNull() } ?: return@forEach
            val held = found.getOrPut(box) { Commands() }
            if (tool == BoxTools.EXEC) {
                held.last = commandOf(arguments) ?: held.last
                held.lastAt = event.at.toString()
            }
            val result = event.result
            if (result == null) {
                waiting += box
                return@forEach
            }
            waiting -= box
            val execution = text(arguments.path("execution"))?.takeIf { it.isNotBlank() }
                ?: EXECUTION.find(result)?.groupValues?.get(1)
                ?: return@forEach
            STATUS.find(result)?.groupValues?.get(1)?.let { executions[box to execution] = it }
        }
        executions.forEach { (key, status) -> if (status == RUNNING) found[key.first]?.running = true }
        waiting.forEach { found[it]?.running = true }
        return found
    }

    /**
     * The box tool a call was to and its arguments. A call made through
     * `tool_run` is recorded under the real tool's name already ([ToolRun]),
     * so nothing here unwraps one.
     */
    private fun unwrapped(event: LlmSessionEvent): Pair<String, JsonNode>? {
        val read = event.content?.let { runCatching { mapper.readTree(it) }.getOrNull() }?.takeIf { it.isObject } ?: return null
        return event.actor to read
    }

    /** A field's text where it is a string, null otherwise - `stringValue` throws on anything else. */
    private fun text(node: JsonNode): String? = if (node.isString) node.stringValue() else null

    private fun commandOf(arguments: JsonNode): String? {
        text(arguments.path("command"))?.takeIf { it.isNotBlank() }?.let { return it.take(MOST_COMMAND) }
        val argv = arguments.path("argv").takeIf { it.isArray }?.mapNotNull { text(it) }.orEmpty()
        return argv.takeIf { it.isNotEmpty() }?.joinToString(" ")?.take(MOST_COMMAND)
    }

    private companion object {
        const val MOST_DEPTH = 5
        const val MOST_CALLS = 400
        const val MOST_COMMAND = 300
        const val RUNNING = "running"

        /** The sentence a failed ask's transcript ends with; see `AgentRunTools.answerOf`. */
        const val COULD_NOT_ANSWER = " could not answer: "

        val ENDINGS = listOf(LlmSessionEventKind.AGENT, LlmSessionEventKind.SYSTEM)

        /** The lines that are steps: not what was put to the agent, not its setup, not a compaction. */
        val STEP_KINDS = listOf(
            LlmSessionEventKind.TOOL,
            LlmSessionEventKind.AGENT,
            LlmSessionEventKind.THINKING,
            LlmSessionEventKind.NOTE,
            LlmSessionEventKind.SYSTEM,
        )

        /** How many of the newest lines the doing line is read from; a round of parallel calls fits. */
        const val DOING_ROWS = 6
        const val MOST_DOING = 120
        const val MOST_SUMMARY = 200
        const val DEFAULT_RECENT = 6
        const val MOST_RECENT = 50
        const val TOOL_SEPARATOR = " · "
        const val ELLIPSIS = "…"
        val WHITESPACE = Regex("\\s+")

        /**
         * The argument keys that say what a call was about, most telling first.
         * A list of what to show rather than of what to hide: a key not on it is
         * never read, whatever it holds.
         */
        val TELLING = listOf(
            "command", "argv", "cmd", "path", "file", "filePath", "query", "q", "url", "uri", "name",
            "pattern", "title", "question", "task", "prompt", "message", "text", "id",
        )
        val ACTORS = listOf(BoxTools.EXEC, BoxTools.EXECUTION)

        /** The first of each in a result: `BoxTools.executed` writes session, execution and status before any output. */
        val EXECUTION = Regex("\"execution\"\\s*:\\s*\"([^\"]+)\"")
        val STATUS = Regex("\"status\"\\s*:\\s*\"([a-z_]+)\"")
    }
}

/**
 * The calls a chat's side panel reads, newest first and bounded. A repository
 * of its own rather than another method on the transcript's: what it asks is
 * this panel's question and nobody else's.
 */
interface ChatSideToolCalls : Repository<LlmSessionEvent, Long> {
    @Query(
        """
        select e from LlmSessionEvent e
        where e.sessionId in :sessionIds
          and e.kind = io.mszymanski.orknux.server.llm.LlmSessionEventKind.TOOL
          and e.actor in :actors
        order by e.id desc
        """,
    )
    fun newest(sessionIds: Collection<Long>, actors: Collection<String>, page: Pageable): List<LlmSessionEvent>
}

/** How an asked agent stands, as the panel's dot says it. */
enum class ChatSubagentStatus { WORKING, WAITING, DONE, FAILED, STOPPED }

data class ChatSidePanelView(val subagents: List<ChatSubagentView>, val boxes: List<ChatBoxView>)

data class ChatSubagentView(
    val sessionId: Long,
    val title: String,
    val agentName: String?,
    val modelName: String?,
    val providerName: String?,
    val status: ChatSubagentStatus,
    /** One line of what it is doing now, or how it ended; see `ChatSidePanelAPI.doingOf`. */
    val doing: String?,
    val doingKind: ChatSubagentStepKind?,
    val depth: Int,
    val startedAt: String,
    val lastActivityAt: String?,
    val inputTokens: Long,
    val outputTokens: Long,
    val url: String,
    /** The kind of [providerName]; also found by the model's name where the agent has gone. */
    val providerType: ProviderType? = null,
    /** The agent's own icon, where it chose one and is still there. */
    val icon: String? = null,
)

/** What one line of an asked agent's session was, as its row opened out lists it. */
enum class ChatSubagentStepKind { TOOL, ANSWER, THINKING, NOTE }

data class ChatSubagentStepView(
    val kind: ChatSubagentStepKind,
    /** The tool's name, or the kind's English word. */
    val title: String,
    val summary: String?,
    val at: String,
    val running: Boolean,
)

data class ChatBoxView(
    val id: String,
    val name: String,
    val label: String?,
    val url: String,
    val sessions: List<ChatBoxSessionView>,
)

data class ChatBoxSessionView(
    val id: Long,
    val status: String,
    val active: Boolean,
    val openedAt: String,
    val lastUsedAt: String?,
    val openedBy: String?,
    val lastCommand: String?,
    val lastCommandAt: String?,
    val commandRunning: Boolean,
    val url: String,
)
