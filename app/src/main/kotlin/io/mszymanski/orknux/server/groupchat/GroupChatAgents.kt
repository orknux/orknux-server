package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.connector.model.Brief
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.connector.model.ModelChatClient
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.ChatSendStart
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ItemLinks
import io.mszymanski.orknux.server.chat.RoundWatch
import io.mszymanski.orknux.server.chat.SessionSheds
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.SessionEventDue
import io.mszymanski.orknux.server.llm.SessionInbox
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.usage.PromptSource
import io.mszymanski.orknux.server.usage.Prompter
import io.mszymanski.orknux.server.usage.Prompting
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.core.context.SecurityContext
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ConcurrentHashMap

/**
 * The agents of a group chat: which of them answers a message, one at a time,
 * and what a page sees while one works.
 *
 * ## Who answers
 *
 * A message is heard by every agent in the group chat but its writer. An agent
 * named in it with @ answers it, whatever its setting. One set to
 * [GroupChatReplies.JUDGES] that was not named is asked first whether the
 * message is for it - one short call to its own model, with the latest few
 * messages and the question, answered YES or NO with no tools and the least
 * thinking the model allows - and takes a turn only on YES. That is the
 * cheap, bounded half. The other half is in the turn itself: an agent that
 * finds it has nothing to add after all answers `PASS`, which is not put in
 * the thread or shown to anybody.
 *
 * Only a person's message is judged. An agent's message reaches another agent
 * only by naming it.
 *
 * ## Why they cannot talk for ever
 *
 * Two agents that each name the other would answer each other until somebody
 * noticed the bill. So a person's message fills an allowance -
 * [Tunable.GROUP_CHAT_AGENT_REPLIES] - and every turn an agent takes because
 * *another agent* named it spends one. At nought, an agent named by an agent
 * is not woken, and the agents wait for a person again. Answering a person
 * costs nothing from it: those turns are bounded already, by how many agents
 * are in the room, since each is queued once however often it is named.
 *
 * ## One at a time
 *
 * The agents of one group chat answer in turn, never at once, each reading
 * what the one before it said - as people in a room do, and so that the
 * second answer can build on the first instead of repeating it. A message
 * written while one works queues whoever it wakes behind it.
 */
@Service
class GroupChatAgents(
    private val chats: GroupChats,
    private val members: GroupChatMemberRepository,
    private val agents: AgentRepository,
    private val briefing: AgentBriefing,
    @param:org.springframework.context.annotation.Lazy private val conversation: ChatService,
    private val models: ModelChatClient,
    private val recorder: LlmSessionRecorder,
    private val sessions: LlmSessionRepository,
    private val sessionEvents: LlmSessionEventRepository,
    private val inbox: SessionInbox,
    private val sessionSheds: SessionSheds,
    private val hub: GroupChatHub,
    private val tuning: Tuning,
    private val links: ItemLinks,
) {

    /** An agent's turn being worked on, kept so a page that arrives in the middle sees it, and so Stop can reach it. */
    class Working(val agentId: Long, val name: String, val sessionId: Long?, val hangup: Hangup = Hangup()) {
        /** What the round has done so far, in the order it was told: what a click on "is working" shows. */
        val frames: MutableList<Map<String, Any?>> = java.util.Collections.synchronizedList(mutableListOf())
    }

    /**
     * Why an agent is queued: [named] agents answer without being asked
     * whether to, and a [woken] one answers although the thread's last line is
     * its own - what it is answering is in its session's inbox, not the thread.
     */
    private data class Ask(val named: Boolean, val woken: Boolean = false)

    /** One group chat's queue of agents to answer, its allowance, and the turn being worked on. */
    private class Round {
        /** Agent id to why it is to answer. */
        val queue = LinkedHashMap<Long, Ask>()
        var agentRepliesLeft = 0
        var running = false
        var working: Working? = null
        /** Who set the agents going, for the turns' audit lines and for whose usage they are. */
        var asker: SecurityContext? = null
    }

    private val rounds = ConcurrentHashMap<Long, Round>()

    private fun round(groupId: Long) = rounds.computeIfAbsent(groupId) { Round() }

    /** The turn being worked on in [groupId], if any. */
    fun working(groupId: Long): Working? = rounds[groupId]?.let { synchronized(it) { it.working } }

    /**
     * Something was said in [groupId]: decides which agents answer it, and
     * starts them if none is running. Called by whoever wrote it, inside the
     * request that wrote it, so the person's security context is the one the
     * turns run under.
     */
    fun heard(groupId: Long, said: GroupSaid) {
        val round = round(groupId)
        val group = chats.group(groupId) ?: return
        val agentMembers = chats.membersOf(groupId).filter { it.agentId != null }
        if (agentMembers.isEmpty()) return
        val named = agentMembers.map { member -> agents.findByIdOrNull(requireNotNull(member.agentId)) }
        val mentioned = GroupChats.mentioned(said.content, named.map { it?.name.orEmpty() })
        val fromPerson = said.userId != null
        synchronized(round) {
            if (fromPerson) {
                round.agentRepliesLeft = tuning[Tunable.GROUP_CHAT_AGENT_REPLIES]
                round.asker = SecurityContextHolder.getContext()
            }
            agentMembers.forEachIndexed { at, member ->
                val agentId = requireNotNull(member.agentId)
                if (agentId == said.agentId || named[at] == null) return@forEachIndexed
                when {
                    at in mentioned && fromPerson -> round.queue[agentId] = Ask(named = true, woken = round.queue[agentId]?.woken == true)
                    at in mentioned -> {
                        // An agent naming an agent spends the allowance; at nought it is not woken.
                        if (round.queue[agentId]?.named == true || (round.working?.agentId == agentId)) return@forEachIndexed
                        if (round.agentRepliesLeft <= 0) {
                            hub.post(groupId, "held", mapOf("agentId" to agentId.toString(), "name" to named[at]?.name))
                            return@forEachIndexed
                        }
                        round.agentRepliesLeft--
                        round.queue[agentId] = Ask(named = true, woken = round.queue[agentId]?.woken == true)
                    }
                    fromPerson && member.replies == GroupChatReplies.JUDGES -> round.queue.putIfAbsent(agentId, Ask(named = false))
                }
            }
            startIfIdle(group, round)
        }
    }

    /**
     * Wakes [agentId] in [groupId] for a turn of its own: something it set, or
     * was sent, has arrived. Queued even while that agent is mid-turn - the
     * turn may have read its inbox for the last time already, and the sweep
     * announces an event once, so one dropped here was never answered.
     */
    fun wake(groupId: Long, agentId: Long) {
        val group = chats.group(groupId) ?: return
        val round = round(groupId)
        synchronized(round) {
            round.queue[agentId] = Ask(named = round.queue[agentId]?.named == true, woken = true)
            startIfIdle(group, round)
        }
    }

    /**
     * A group chat being deleted: its queue and allowance dropped, the turn
     * being worked on stopped, and its agents' sessions - which hold what every
     * member said there - deleted with it, inside the caller's transaction.
     */
    fun forget(group: GroupChat) {
        val groupId = requireNotNull(group.id)
        rounds.remove(groupId)?.let { round ->
            synchronized(round) {
                round.queue.clear()
                round.working?.hangup?.hangUp()
            }
        }
        sessions.findByWorkspaceIdAndSessionKeyStartingWith(group.workspaceId, "$SESSION_PREFIX:$groupId:agent-")
            .filter { ofFamily(it.sessionKey) == groupId }
            .forEach { session ->
                sessionEvents.deleteBySessionId(requireNotNull(session.id))
                sessions.delete(session)
            }
    }

    /**
     * Stops [agentId]'s turn in [groupId], and takes it out of the queue: Stop
     * means "not now", not "after this one". What it had written is not put in
     * the thread.
     */
    fun stop(groupId: Long, agentId: Long): Boolean {
        val round = rounds[groupId] ?: return false
        synchronized(round) {
            val queued = round.queue.remove(agentId) != null
            val working = round.working?.takeIf { it.agentId == agentId }
            working?.hangup?.hangUp()
            return queued || working != null
        }
    }

    private fun startIfIdle(group: GroupChat, round: Round) {
        if (round.running || round.queue.isEmpty()) return
        round.running = true
        val asker = round.asker ?: SecurityContextHolder.getContext()
        Thread.ofPlatform().name("group-chat-${group.id}").daemon().start {
            SecurityContextHolder.setContext(asker)
            try {
                work(requireNotNull(group.id), round)
            } finally {
                SecurityContextHolder.clearContext()
            }
        }
    }

    private fun work(groupId: Long, round: Round) {
        while (true) {
            val (agentId, ask) = synchronized(round) {
                val next = round.queue.entries.firstOrNull()
                if (next == null) {
                    round.running = false
                    return
                }
                round.queue.remove(next.key)
                next.key to next.value
            }
            try {
                answer(groupId, agentId, ask)
            } catch (failure: Throwable) {
                log.warn("Agent {} could not answer in group chat {}", agentId, groupId, failure)
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to (failure.message ?: failure.javaClass.simpleName)))
            } finally {
                synchronized(round) { round.working = null }
            }
        }
    }

    private fun answer(groupId: Long, agentId: Long, ask: Ask) {
        val group = chats.group(groupId) ?: return
        val member = members.findByGroupChatIdAndAgentId(groupId, agentId) ?: return
        val agent = agents.findByIdOrNull(agentId) ?: return
        val modelId = agent.modelId
        if (!agent.enabled || modelId == null) {
            hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to "${agent.name} cannot answer: it is switched off or has no model"))
            return
        }
        val thread = chats.thread(group)
        // Nothing new since its own last word: nothing to answer - unless what it is answering came to its inbox.
        if (thread.isEmpty() || (!ask.woken && thread.last().agentId == agentId)) return
        /*
         * Woken and not named: what woke it may already have been read - by
         * the turn it was in the middle of when the event came - and a turn
         * with nothing to act on is a model asked to make something up.
         */
        if (ask.woken && !ask.named && !owed(group, agentId)) return
        val asker = SecurityContextHolder.getContext().authentication?.name
        val prompter = asker?.let { Prompter(PromptSource.ORKNUX, it) } ?: Prompter.NOBODY
        if (!ask.named && !ask.woken && !Prompting.by(prompter) { judges(groupId, agent, modelId, thread) }) {
            hub.post(groupId, "passed", mapOf("agentId" to agentId.toString(), "name" to agent.name))
            return
        }

        val session = recorder.open(group.workspaceId, SESSION_PREFIX, sessionKey(groupId, agentId))
        // What was said since this agent last took a turn, into its session under each speaker's name.
        thread.drop(member.seen.coerceAtMost(thread.size)).takeLast(tuning[Tunable.GROUP_CHAT_CONTEXT_MESSAGES]).filter { it.agentId != agentId }.forEach {
            runCatching { recorder.userSaid(session, it.authorName, it.content) }
        }
        member.seen = thread.size
        chats.saveMember(member)

        val working = Working(agentId, agent.name, session)
        val round = round(groupId)
        synchronized(round) { round.working = working }
        hub.post(groupId, "working", workingView(working))
        val watch = HubWatch(groupId, working)
        val start = ChatSendStart(
            modelId = modelId,
            conversationId = group.conversationId,
            turns = turns(group, agent, thread, ask, session),
            agentId = agentId,
            llmSessionId = session,
        )
        val answered = try {
            Prompting.by(prompter) { conversation.ask(start, watch, null, working.hangup) }
        } finally {
            hub.post(groupId, "idle", mapOf("agentId" to agentId.toString()))
        }
        if (working.hangup.hungUp) {
            hub.post(groupId, "stopped", mapOf("agentId" to agentId.toString(), "name" to agent.name))
            return
        }
        when (answered) {
            is ChatCompletion.Answered -> {
                val text = answered.content.trim()
                if (passes(text)) {
                    hub.post(groupId, "passed", mapOf("agentId" to agentId.toString(), "name" to agent.name))
                    return
                }
                val said = chats.sayAsAgent(groupId, agent, text)
                hub.post(groupId, "message", GroupChatMessageView.of(said))
                heard(groupId, said)
            }
            is ChatCompletion.Failed ->
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to answered.reason))
            is ChatCompletion.CalledTools ->
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to "The model asked for a tool that could not be run"))
        }
    }

    /** Whether something unread and due is waiting in [agentId]'s session in [group]. */
    private fun owed(group: GroupChat, agentId: Long): Boolean {
        val session = sessions.findByWorkspaceIdAndSessionKey(group.workspaceId, "$SESSION_PREFIX:${sessionKey(requireNotNull(group.id), agentId)}")
            ?: return false
        return inbox.nextDue(requireNotNull(session.id))?.let { !it.isAfter(java.time.OffsetDateTime.now()) } == true
    }

    /**
     * Whether [agent] should take a turn on the latest message, asked of its
     * own model in one short call: no tools, a few words of output at most,
     * the least thinking, and only the latest fifth of what a turn would read.
     * Anything but a clear YES - a NO, a failure, an empty answer from a model
     * that spent its words thinking - is no, because an agent that stays quiet
     * when it should have spoken is named and answers, and one that speaks
     * when it should not is noise in everybody's conversation.
     */
    private fun judges(groupId: Long, agent: Agent, modelId: Long, thread: List<GroupSaid>): Boolean {
        val recent = thread.takeLast((tuning[Tunable.GROUP_CHAT_CONTEXT_MESSAGES] / 5).coerceAtLeast(2))
        val about = listOfNotNull(
            agent.description?.takeIf { it.isNotBlank() },
            agent.systemPrompt?.takeIf { it.isNotBlank() }?.take(JUDGED_PROMPT_CHARS),
        ).joinToString("\n\n").ifBlank { "(nothing more is said about it)" }
        val asked = models.complete(
            modelId,
            listOf(
                ChatTurn(
                    "system",
                    "You decide whether the agent ${agent.name} should reply in a group chat of people and agents. " +
                        "What ${agent.name} is for:\n$about\n\n" +
                        "Answer YES when the latest messages ask ${agent.name} something, are addressed to it, or are squarely what it is for, " +
                        "and it has something useful to add that nobody has said yet. Answer NO when they are for somebody else, are people talking " +
                        "among themselves, have been answered already, or need nothing from ${agent.name}. Answer with the single word YES or NO.",
                ),
                ChatTurn(
                    "user",
                    recent.joinToString("\n\n") { "${it.authorName}: ${it.content}" } +
                        "\n\nShould ${agent.name} reply now? YES or NO.",
                ),
            ),
            brief = Brief(maxOutput = JUDGE_TOKENS, leastReasoning = true, noThinking = true),
        )
        return when (asked) {
            is ChatCompletion.Answered -> asked.content.trim().trimStart('*', '"', '\'').uppercase().startsWith("YES")
            else -> {
                log.debug("Agent {} could not judge a message in group chat {}: {}", agent.id, groupId, asked)
                false
            }
        }
    }

    /**
     * The conversation as [agent] reads it: its briefing and the rules of a
     * group chat as the system turn, its own answers as its own, and everybody
     * else's words as the person's side, each under the speaker's name.
     * Consecutive lines by others are one turn, because a chat template that
     * expects user and assistant to take turns is what most local models are
     * served with, and two user turns in a row is refused by some of them.
     *
     * The channel's notices - who was added, who left, a rename - that fall
     * inside the window are written in among the lines where they happened,
     * in square brackets, so the agent knows who is there and since when.
     * They are context only: none of them is something to answer.
     */
    private fun turns(group: GroupChat, agent: Agent, thread: List<GroupSaid>, ask: Ask, session: Long): List<ChatTurn> {
        val system = listOfNotNull(briefing.of(agent, session = session), rules(agent)).joinToString("\n\n")
        val window = thread.takeLast(tuning[Tunable.GROUP_CHAT_CONTEXT_MESSAGES]).dropWhile { it.agentId == agent.id }
        val from = window.firstOrNull()?.index ?: thread.size
        val happened = chats.notices(group).filter { it.messageIndex >= from }.groupBy { it.messageIndex }
        val turns = mutableListOf(ChatTurn("system", system))
        val others = StringBuilder()
        fun flush() {
            if (others.isNotEmpty()) turns += ChatTurn("user", others.toString().trimEnd())
            others.clear()
        }
        fun noticesAt(index: Int) = happened[index].orEmpty().forEach { others.append("[").append(it.text).append(".]\n\n") }
        window.forEach { line ->
            noticesAt(line.index)
            if (line.agentId == agent.id) {
                flush()
                turns += ChatTurn("assistant", line.content)
            } else {
                others.append(line.authorName).append(if (line.agentId != null) " (agent)" else "").append(": ").append(line.content).append("\n\n")
            }
        }
        happened.keys.filter { it > (window.lastOrNull()?.index ?: -1) }.sorted().forEach(::noticesAt)
        val people = chats.membersOf(requireNotNull(group.id)).mapNotNull { member ->
            member.userId?.let { "${chats.nameOf(it)} (@$it)" }
                ?: member.agentId?.let { id -> agents.findByIdOrNull(id)?.name?.let { if (id == agent.id) "$it (agent - you)" else "$it (agent, @$it)" } }
        }
        others.append("[Group chat \"").append(group.title).append("\". In it: ").append(people.joinToString(", ")).append(".]\n")
        sessionSheds.standing(session)?.let { others.append("\n").append(it).append("\n") }
        others.append(
            if (ask.woken) {
                "\nSomething you set or asked for has arrived - a reminder, a watcher, an answer - and woke you. " +
                    "Act on it, and say in the group chat what the others should know; if there is nothing, answer with exactly PASS."
            } else if (ask.named) {
                "\nYou were named in the latest message: answer it."
            } else {
                "\nNobody named you. Answer only if you have something the others need; otherwise answer with exactly PASS."
            },
        )
        flush()
        return turns
    }

    /** The rules of the room, the same for every turn so the system turn stays as it was sent. */
    private fun rules(agent: Agent): String =
        "You are ${agent.name}, taking part in a group chat with people and other agents. " +
            "Each message somebody else wrote reaches you as `Name: what they said`; your own earlier replies are yours. " +
            "What happened in the chat - somebody added, somebody leaving, a new name - reaches you in [square brackets]; it is not something to answer. " +
            "Write only your own reply, with no name in front of it. To address somebody, write @ and their name. " +
            "Answer only what is yours to answer, and keep it short: several people are reading. " +
            "When you have nothing to add, answer with exactly $PASS and nothing else - it is not shown to anybody."

    /** The turn's round, told to every page following the group chat as `work` frames under the agent's id. */
    private inner class HubWatch(private val groupId: Long, private val working: Working) : RoundWatch {
        private fun post(event: String, payload: Map<String, Any?>) {
            val frame = mapOf("agentId" to working.agentId.toString(), "n" to working.frames.size, "event" to event, "payload" to payload)
            working.frames += frame
            hub.post(groupId, "work", frame)
        }

        override fun thinking(text: String) = post("thinking", mapOf("text" to text))
        override fun thought(text: String, millis: Long) = post("thought", mapOf("text" to text, "millis" to millis))
        override fun said(text: String) = post("said", mapOf("text" to text))

        override fun waiting(why: String, seconds: Long, attempt: Int, of: Int) =
            post("waiting", mapOf("why" to why, "seconds" to seconds, "attempt" to attempt, "of" to of))
        override fun called(at: Int, tool: String, arguments: String) = post("call", mapOf("at" to at, "tool" to tool, "arguments" to arguments))
        override fun returned(at: Int, result: String, failed: Boolean) =
            post("called", mapOf("at" to at, "result" to result, "failed" to failed, "link" to links.of(result).takeIf { !failed }))
    }

    /**
     * A reminder or an answer arriving at a group agent's session wakes it for
     * a turn in its group chat, as `ChatWake` does for a chat - what arrived is
     * read out of the session's inbox by the turn itself.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun due(event: SessionEventDue) {
        val session = sessions.findByIdOrNull(event.sessionId) ?: return
        val (groupId, agentId) = chats.agentSessionOf(session.workspaceId, session.sessionKey) ?: return
        wake(groupId, agentId)
    }

    companion object {
        private val log = LoggerFactory.getLogger(GroupChatAgents::class.java)

        /** What a group agent's session is namespaced under, so the sessions list says what each is. */
        const val SESSION_PREFIX = "group"

        /** What an agent answers when it has nothing to add; never shown. */
        const val PASS = "PASS"

        /** A YES or a NO, with room for a model that puts a word around it. */
        private const val JUDGE_TOKENS = 16

        /** How much of an agent's prompt the judging call reads to know what the agent is for. */
        private const val JUDGED_PROMPT_CHARS = 600

        fun sessionKey(groupId: Long, agentId: Long) = "$groupId:agent-$agentId"

        private val KEY = Regex("^$SESSION_PREFIX:(\\d+):agent-(\\d+)$")

        fun ofSessionKey(key: String): Pair<Long, Long>? =
            KEY.matchEntire(key)?.let { it.groupValues[1].toLong() to it.groupValues[2].toLong() }

        /** The group chat a group agent's session, or one it asked, belongs to. */
        private fun ofFamily(key: String): Long? =
            io.mszymanski.orknux.server.llm.SessionVisibility.groupFamilyOf(key)?.let { ofSessionKey(it)?.first }

        /** Whether an answer is the agent passing: the word alone, give or take its punctuation and case. */
        fun passes(text: String): Boolean = text.trim().trim('.', '!', '*', '"', '\'', '`', ' ').equals(PASS, ignoreCase = true)

        fun workingView(working: Working) = mapOf(
            "agentId" to working.agentId.toString(),
            "name" to working.name,
            "sessionId" to working.sessionId?.toString(),
        )
    }
}
