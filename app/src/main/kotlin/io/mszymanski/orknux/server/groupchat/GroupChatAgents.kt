package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.connector.model.Brief
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.connector.model.ModelChatClient
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.BuiltInTools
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
 * The agents of a group chat: which of them answers a message, in which
 * lane and in what order, and what a page sees while they work.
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
 * ## Two lanes, and the named one first
 *
 * An agent named with @ - by a person, or by an agent within the allowance -
 * is being asked, and is never kept waiting by one that was not: it answers
 * in the [Lane.NAMED] lane, which starts at once even while an agent nobody
 * named is reading the message (judging it) or answering it in the
 * [Lane.OPEN] lane. A channel with three agents showed "Qwen is reading…",
 * then two more waiting, and the one the person had named last of all.
 *
 * Inside each lane the agents answer in turn, never at once, each reading
 * what the one before it said - as people in a room do, and so that the
 * second answer can build on the first instead of repeating it. Named agents
 * go in the order they were named. The open lane - agents that judged the
 * message was for them, and agents woken by something they set or asked for
 * without being named - is the lower priority: none of them starts while a
 * named agent is queued or answering, so they read what the named ones said.
 * One that had already started when somebody was named goes on beside the
 * named lane, and may finish first; its answer lands when it is done. An
 * agent is never in both lanes at once: one named while it works in the open
 * lane answers in the named lane once that turn ends.
 *
 * A woken agent that was not named is in the open lane: what woke it is its
 * own errand, and a person who names somebody is asking them now.
 *
 * The agents a person's message adds to the open lane are queued in an order
 * drawn afresh for that message ([order]). In member order the agent that
 * joined first always spoke first and every other built on it; shuffled, each
 * gets to lead. Named agents are not shuffled, and one already queued keeps
 * its place.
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
    /** What a message brought with it, for the model that answers it: its pictures read out as `data:` URLs. */
    private val pictures: io.mszymanski.orknux.server.attachment.ChatAttachments,
    /** The files that are not pictures, put in the agent's session store where its tools can read them. */
    private val shelf: io.mszymanski.orknux.server.attachment.ChatAttachmentShelf,
) {

    /** An agent's turn being worked on, kept so a page that arrives in the middle sees it, and so Stop can reach it. */
    class Working(val agentId: Long, val name: String, val sessionId: Long?, val hangup: Hangup = Hangup()) {
        /** What the round has done so far, in the order it was told: what a click on "is working" shows. */
        val frames: MutableList<Map<String, Any?>> = java.util.Collections.synchronizedList(mutableListOf())

        /**
         * The message this turn answers, by its place in the channel: where what the agent says along the way - its
         * acknowledgement, its progress, its answer - is quoted, so they read as one thread on it. Null for a turn
         * with no message to answer, a woken one.
         */
        @Volatile var asked: Int? = null

        /**
         * The thread everything the turn says goes in: the one it was asked in, or else the thread of the message
         * it answers - an agent answers *under* what it was asked, not beside it in the channel. A quote alone was
         * read as a thread and was not one (alice, rc.14: "this response should be in thread"). Null in a direct
         * conversation, which has no threads, and for a woken turn with nothing to answer.
         */
        @Volatile var under: Int? = null

        /** Whether the turn has said anything in the channel yet, through chat_say or the server's own acknowledgement. */
        @Volatile var posted = false

        /** What the turn said through chat_say, so an answer in the same words is not posted after it. */
        val said: MutableList<GroupSaid> = java.util.concurrent.CopyOnWriteArrayList()

        /** Whether the turn is over, so nothing is posted on its behalf any more. Guarded by the turn itself. */
        @Volatile var finished = false


        /** The page of the task this turn started or found running, once it has. */
        @Volatile var task: String? = null
    }

    /**
     * Why an agent is queued: [named] agents answer without being asked
     * whether to, and a [woken] one answers although the thread's last line is
     * its own - what it is answering is in its session's inbox, not the thread.
     * [thread] is the message whose thread it was asked in, or null for the
     * channel itself: it reads that thread and answers there.
     */
    private data class Ask(val named: Boolean, val woken: Boolean = false, val thread: Int? = null)

    /**
     * Which line an agent waits in: [NAMED] for one named with @, [OPEN] for
     * one that judged the message was for it or was woken. Declared in the
     * order they are started and shown.
     */
    enum class Lane { NAMED, OPEN }

    /** One group chat's queue of agents to answer, its allowance, and the turn being worked on in each lane. */
    private class Round {
        /** Agent id to why it is to answer. */
        val queue = LinkedHashMap<Long, Ask>()
        var agentRepliesLeft = 0
        /** The lanes with a thread working through the queue. */
        val running: MutableSet<Lane> = java.util.EnumSet.noneOf(Lane::class.java)
        /** The agent each lane took from the queue, from the moment it took it - reading included - until its turn ends. */
        val current = java.util.EnumMap<Lane, Long>(Lane::class.java)
        /** The turn being answered in each lane, once its agent has decided to answer. */
        val working = java.util.EnumMap<Lane, Working>(Lane::class.java)
        /** Who set the agents going, for the turns' audit lines and for whose usage they are. */
        var asker: SecurityContext? = null
        /**
         * Agents a person stopped, which judge no message again until somebody names them. Without it the
         * next post anybody made - an answer to the Stop itself, often - queued the agent to judge the whole
         * backlog again, and it was "working" seconds after it had been stopped.
         */
        val stopped = HashSet<Long>()
    }

    private val rounds = ConcurrentHashMap<Long, Round>()

    /** What waits out [Tunable.GROUP_CHAT_ACK_SECONDS] for each turn; one thread is plenty for a line each. */
    private val acknowledger = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "group-chat-acknowledger").also { it.isDaemon = true }
    }

    /**
     * What shuffles the agents nobody named into the order they judge a
     * message in. A field rather than a bean so a test can seed it.
     */
    @Volatile
    internal var order: java.util.Random = java.util.Random()

    /** An agent deciding whether a message is for it, before it writes or passes: "is reading" on the page. */
    class Reading(val agentId: Long, val name: String)

    /**
     * The agent reading in each group chat now, if one is. One per group chat
     * is all there can be: only the open lane judges - a named agent is never
     * asked whether a message is for it - and that lane takes one at a time.
     */
    private val reading = ConcurrentHashMap<Long, Reading>()

    /** The agent deciding about a message in [groupId] now, if any - for a page that arrives in the middle of it. */
    fun reading(groupId: Long): Reading? = reading[groupId]

    private fun round(groupId: Long) = rounds.computeIfAbsent(groupId) { Round() }

    /**
     * The agents queued in [groupId] behind the ones working, in the order
     * they will answer: "is waiting to answer" on the page.
     */
    fun queued(groupId: Long): List<Map<String, String?>> = rounds[groupId]?.let { round ->
        synchronized(round) { queueView(round) }
    }.orEmpty()

    private fun queueView(round: Round): List<Map<String, String?>> =
        inOrder(round).map { (id, _) -> mapOf("agentId" to id.toString(), "name" to agents.findByIdOrNull(id)?.name) }

    /**
     * The queue in the order it is answered: an agent the message named with @ before one that only
     * judged it was for it, each kind in the order it came. A person who names somebody is asking them;
     * the others may add to what they say, after it, rather than make them wait.
     */
    private fun inOrder(round: Round): List<Map.Entry<Long, Ask>> =
        round.queue.entries.filter { it.value.named } + round.queue.entries.filterNot { it.value.named }

    /** Tells every page following [groupId] who is queued now; called, under the round's lock, whenever that changes. */
    private fun tellQueue(groupId: Long, round: Round) {
        hub.post(groupId, "queued", mapOf("agents" to queueView(round)))
    }

    /** The turns being worked on in [groupId] - one per lane at most, the named lane's first. */
    fun working(groupId: Long): List<Working> = rounds[groupId]?.let { synchronized(it) { it.working.values.toList() } }.orEmpty()

    /**
     * Something was said in [groupId]: decides which agents answer it, and
     * starts each lane that has somebody to answer and is idle. Called by whoever wrote it, inside the
     * request that wrote it, so the person's security context is the one the
     * turns run under.
     */
    fun heard(groupId: Long, said: GroupSaid) {
        val round = round(groupId)
        val channel = chats.group(groupId) ?: return
        val agentMembers = chats.membersOf(groupId).filter { it.agentId != null }
        if (agentMembers.isEmpty()) return
        val named = agentMembers.map { member -> agents.findByIdOrNull(requireNotNull(member.agentId)) }
        /*
         * Answering an agent's message by quoting it is naming it, as a mention is: the quote is who it is
         * for. The agent that wrote a line is not woken by it, as for @ (it is filtered out below). A channel may
         * say otherwise (alice, rc.27): then only @ names an agent, and a reply is a message like any other.
         */
        // Only a person's reply names the agent it quotes: an agent answers *in the thread* of what it was asked by quoting it, and that is not naming its asker back.
        val quoted = if (said.userId != null && channel.repliesWakeAgents) said.quote?.takeUnless { it.deleted }?.agentId else null
        /*
         * @all and @online are for notifying people. They name the agents they reached only where the channel
         * says so ("@all and @online also ask the agents here to answer"); otherwise they wake no agent, and a
         * message that makes one is not put to the agents that judge for themselves either - it is not for them.
         */
        val groupAsked = said.groupMention != null && channel.groupMentionsAskAgents
        val reachedAgents = if (groupAsked) said.reached.mapNotNull { it.agentId }.toSet() else emptySet()
        val groupNotForAgents = said.groupMention != null && !channel.groupMentionsAskAgents
        val mentioned = GroupChats.mentioned(said.content, named.map { it?.name.orEmpty() }) +
            agentMembers.indices.filter { quoted != null && agentMembers[it].agentId == quoted } +
            agentMembers.indices.filter { agentMembers[it].agentId in reachedAgents }
        val fromPerson = said.userId != null
        synchronized(round) {
            val before = round.queue.keys.toList()
            if (fromPerson) {
                round.agentRepliesLeft = tuning[Tunable.GROUP_CHAT_AGENT_REPLIES]
                round.asker = SecurityContextHolder.getContext()
            }
            val judging = mutableListOf<Long>()
            agentMembers.forEachIndexed { at, member ->
                val agentId = requireNotNull(member.agentId)
                if (agentId == said.agentId || named[at] == null) return@forEachIndexed
                when {
                    at in mentioned && fromPerson -> {
                        round.stopped -= agentId
                        round.queue[agentId] = Ask(named = true, woken = round.queue[agentId]?.woken == true, thread = said.parentIndex)
                    }
                    at in mentioned -> {
                        // An agent naming an agent spends the allowance; at nought it is not woken.
                        /*
                         * Queued even while it works in the open lane - the writer is filtered out above, so
                         * an agent at work here is one in the other lane - and it answers in the named lane
                         * once that turn ends; skipping it dropped the mention without a word.
                         */
                        if (round.queue[agentId]?.named == true) return@forEachIndexed
                        if (round.agentRepliesLeft <= 0) {
                            /*
                             * Said with who named it and how many answers the agents had, and logged: a mention
                             * drawn as a chip that wakes nobody otherwise reads as a bug, to the person and to
                             * whoever looks into it afterwards.
                             */
                            val allowance = tuning[Tunable.GROUP_CHAT_AGENT_REPLIES]
                            hub.post(
                                groupId, "held",
                                mapOf("agentId" to agentId.toString(), "name" to named[at]?.name, "by" to said.authorName, "allowance" to allowance),
                            )
                            log.info("Agent {} was named by {} in group chat {} and not woken: the agents' {} answers to each other are spent", agentId, said.authorName, groupId, allowance)
                            return@forEachIndexed
                        }
                        round.agentRepliesLeft--
                        round.stopped -= agentId
                        round.queue[agentId] = Ask(named = true, woken = round.queue[agentId]?.woken == true, thread = said.parentIndex)
                    }
                    fromPerson && !groupNotForAgents && member.replies == GroupChatReplies.JUDGES && agentId !in round.stopped -> judging += agentId
                }
            }
            // In an order of their own each message, so the agent that joined first does not always lead.
            judging.shuffle(order)
            judging.forEach { round.queue.putIfAbsent(it, Ask(named = false, thread = said.parentIndex)) }
            if (round.queue.keys.toList() != before) tellQueue(groupId, round)
            startIdle(groupId, round)
        }
    }

    /**
     * Wakes [agentId] in [groupId] for a turn of its own: something it set, or
     * was sent, has arrived. Queued even while that agent is mid-turn - the
     * turn may have read its inbox for the last time already, and the sweep
     * announces an event once, so one dropped here was never answered.
     */
    fun wake(groupId: Long, agentId: Long) {
        chats.group(groupId) ?: return
        val round = round(groupId)
        synchronized(round) {
            val fresh = agentId !in round.queue
            round.queue[agentId] = Ask(named = round.queue[agentId]?.named == true, woken = true, thread = round.queue[agentId]?.thread)
            if (fresh) tellQueue(groupId, round)
            startIdle(groupId, round)
        }
    }

    /**
     * A group chat being deleted: its queue and allowance dropped, the turn
     * being worked on stopped, and its agents' sessions - which hold what every
     * member said there - deleted with it, inside the caller's transaction.
     */
    fun forget(group: GroupChat) {
        val groupId = requireNotNull(group.id)
        reading.remove(groupId)
        rounds.remove(groupId)?.let { round ->
            synchronized(round) {
                round.queue.clear()
                tellQueue(groupId, round)
                round.working.values.forEach { it.hangup.hangUp() }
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
            round.stopped += agentId
            val queued = round.queue.remove(agentId) != null
            if (queued) tellQueue(groupId, round)
            // Whichever lane holds it; an agent is never in both.
            val working = round.working.values.filter { it.agentId == agentId }
            working.forEach { it.hangup.hangUp() }
            return queued || working.isNotEmpty()
        }
    }

    /**
     * Starts each lane that has somebody to answer and no thread working on it:
     * the named lane whenever a named agent waits, the open lane only when no
     * named agent is waiting or answering. Called under the round's lock.
     */
    private fun startIdle(groupId: Long, round: Round) {
        Lane.entries.forEach { lane ->
            if (lane in round.running || next(round, lane) == null) return@forEach
            round.running += lane
            val asker = round.asker ?: SecurityContextHolder.getContext()
            Thread.ofPlatform().name("group-chat-$groupId-${lane.name.lowercase()}").daemon().start {
                SecurityContextHolder.setContext(asker)
                try {
                    work(groupId, round, lane)
                } finally {
                    SecurityContextHolder.clearContext()
                }
            }
        }
    }

    /**
     * Who [lane] takes next, under the round's lock: the first named agent for
     * the named lane, and for the open lane the first other one - but nobody
     * while a named agent waits or answers, since they go first and the open
     * lane reads what they said. Never an agent the other lane holds now: two
     * turns of one agent at once would write one session twice.
     */
    private fun next(round: Round, lane: Lane): Map.Entry<Long, Ask>? {
        val held = round.current.values
        return when (lane) {
            Lane.NAMED -> round.queue.entries.firstOrNull { it.value.named && it.key !in held }
            Lane.OPEN ->
                if (Lane.NAMED in round.running || round.queue.values.any { it.named }) null
                else round.queue.entries.firstOrNull { !it.value.named && it.key !in held }
        }
    }

    private fun work(groupId: Long, round: Round, lane: Lane) {
        while (true) {
            val (agentId, ask) = synchronized(round) {
                val next = next(round, lane)
                if (next == null) {
                    round.running -= lane
                    // The named lane emptied lets the open one go; the open one ending frees an agent the named lane skipped.
                    startIdle(groupId, round)
                    return
                }
                round.queue.remove(next.key)
                round.current[lane] = next.key
                tellQueue(groupId, round)
                next.key to next.value
            }
            try {
                answer(groupId, agentId, ask, lane)
            } catch (failure: Throwable) {
                log.warn("Agent {} could not answer in group chat {}", agentId, groupId, failure)
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to (failure.message ?: failure.javaClass.simpleName)))
            } finally {
                synchronized(round) {
                    round.working.remove(lane)
                    round.current.remove(lane)
                }
            }
        }
    }

    private fun answer(groupId: Long, agentId: Long, ask: Ask, lane: Lane) {
        val group = chats.group(groupId) ?: return
        val member = members.findByGroupChatIdAndAgentId(groupId, agentId) ?: return
        val agent = agents.findByIdOrNull(agentId) ?: return
        val modelId = agent.modelId
        if (!agent.enabled || modelId == null) {
            hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to "${agent.name} cannot answer: it is switched off or has no model"))
            return
        }
        val thread = chats.thread(group)
        /*
         * Nothing new since its last turn took the thread in but its own word: nothing to answer - unless what
         * it is answering came to its inbox. Read off what that turn saw, not off the last line: with two lanes
         * an agent can be named while its open-lane turn is under way, and that turn's answer, landing last,
         * would otherwise swallow the mention it never read.
         */
        if (thread.isEmpty() || (!ask.woken && thread.drop(member.seen.coerceAtMost(thread.size)).all { it.agentId == agentId })) return
        /*
         * Woken and not named: what woke it may already have been read - by
         * the turn it was in the middle of when the event came - and a turn
         * with nothing to act on is a model asked to make something up.
         */
        if (ask.woken && !ask.named && !owed(group, agentId)) return
        /*
         * Its turn takes the thread in here, whatever it goes on to do with
         * it: answer, pass, or judge that the message was not for it. That
         * is what its read receipt says - it saw the message - and not that
         * it had anything to say about it.
         */
        chats.read(member, thread.last().index)
        val asker = SecurityContextHolder.getContext().authentication?.name
        val prompter = asker?.let { Prompter(PromptSource.ORKNUX, it) } ?: Prompter.NOBODY
        // Asked in a thread, that thread is what it is given to read; asked in the channel, no thread is.
        readsThread(group, member, thread, ask.thread)
        if (!ask.named && !ask.woken) {
            val judging = Reading(agentId, agent.name)
            reading[groupId] = judging
            hub.post(groupId, "reading", readingView(judging))
            val answers = try {
                Prompting.by(prompter) { judges(groupId, agent, modelId, scope(thread, ask.thread)) }
            } finally {
                reading.remove(groupId, judging)
            }
            if (!answers) {
                hub.post(groupId, "passed", mapOf("agentId" to agentId.toString(), "name" to agent.name))
                return
            }
        }

        val session = recorder.open(group.workspaceId, SESSION_PREFIX, sessionKey(groupId, agentId))
        // What was said since this agent last took a turn, into its session under each speaker's name.
        val fresh = thread.drop(member.seen.coerceAtMost(thread.size)).takeLast(tuning[Tunable.GROUP_CHAT_CONTEXT_MESSAGES]).filter { it.agentId != agentId }
        fresh.forEach {
            runCatching { recorder.userSaid(session, it.authorName, it.content + attachedNote(it)) }
        }
        /*
         * What those messages came with. The files that are not pictures go where the agent's tools can read
         * them, as a chat's do, and the turn says the keys; the pictures go to the model as part of the turn -
         * a model that cannot see ignores them, as it does in a chat - the newest few, so one message of many
         * screenshots does not become a request of many megabytes.
         */
        val brought = fresh.flatMap { it.attachments }
        val shelved = if (brought.isEmpty()) null else runCatching { shelf.shelve(session, brought) }.getOrNull()
        val seen = pictures.imagesOf(brought).takeLast(MOST_PICTURES)
        member.seen = thread.size
        chats.saveMember(member)

        val working = Working(agentId, agent.name, session)
        working.asked = askedOf(thread, agentId, ask)
        working.under = if (group.direct) null else ask.thread ?: working.asked
        readsThread(group, member, thread, working.under)
        val round = round(groupId)
        synchronized(round) { round.working[lane] = working }
        hub.post(groupId, "working", workingView(working))
        val acknowledging = scheduleAcknowledgement(groupId, agent, working, ask)
        val watch = HubWatch(groupId, agent, working, ask)
        val start = ChatSendStart(
            modelId = modelId,
            conversationId = group.conversationId,
            // It reads what it answers as the thread it answers in: what was asked, and what has been said under it.
            turns = turns(group, agent, scope(thread, working.under), ask, session, shelved, seen),
            agentId = agentId,
            llmSessionId = session,
        )
        val answered = try {
            Prompting.by(prompter) { conversation.ask(start, watch, null, working.hangup) }
        } finally {
            /*
             * Over, whatever way: nothing is posted for this turn from here but its own answer, and the page is told
             * it is idle - on completion, failure and Stop alike, so the "is working" row cannot outlive the turn.
             * Off the list before the idle goes out (#61): a page that connected in between was told the agent
             * was working, and - having joined after the idle - never heard it stop, so Stop had nothing to stop.
             */
            acknowledging?.cancel(false)
            synchronized(working) { working.finished = true }
            synchronized(round) { round.working.remove(lane, working) }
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
                /*
                 * Told that its answer is posted by itself, a model still says it with chat_say first and then
                 * answers in the same words: twice the same message (#156). The one that is there is the answer,
                 * so the people an answer is told to are told of that one.
                 */
                val already = working.said.lastOrNull { sameWords(it.content, text) }
                if (already != null) {
                    tell(groupId, already, groupMention = false)
                    return
                }
                // In the thread of the message it answers (and quoting it), with what it said along the way.
                val said = chats.sayAsAgent(groupId, agent, text, replyTo = working.asked, inThread = working.under)
                told(groupId, said)
            }
            is ChatCompletion.Failed ->
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to answered.reason))
            is ChatCompletion.CalledTools ->
                hub.post(groupId, "failed", mapOf("agentId" to agentId.toString(), "reason" to "The model asked for a tool that could not be run"))
        }
    }

    /** [member], an agent, is given the thread of the message at [root] to read, as [thread] - the whole channel - has it now. */
    private fun readsThread(group: GroupChat, member: GroupChatMember, thread: List<GroupSaid>, root: Int?) {
        if (root == null) return
        thread.lastOrNull { it.parentIndex == root }?.let { chats.agentReadThread(group, member, root, it.index) }
    }

    /**
     * What an agent asked under [root] reads as the conversation: that thread - the message that opened it and
     * its replies - with the channel's latest few messages of its own before it, so it knows what the thread is
     * about. Where [root] is null, the channel's own messages: replies in threads are conversations of their own,
     * and read in among the channel's they answered a line that was never in front of the agent.
     */
    private fun scope(thread: List<GroupSaid>, root: Int?): List<GroupSaid> {
        if (root == null) return thread.filter { it.parentIndex == null }
        val inThread = thread.filter { it.index == root || it.parentIndex == root }
        val before = thread.filter { it.parentIndex == null && it.index < root }.takeLast(THREAD_BACKGROUND)
        return before + inThread
    }

    /**
     * The message [agentId]'s turn is answering, by its place: the latest one somebody else wrote. Null for a turn
     * that was woken by something of its own and not named - there is nobody's message to answer.
     */
    private fun askedOf(thread: List<GroupSaid>, agentId: Long, ask: Ask): Int? =
        if (ask.woken && !ask.named) null else thread.lastOrNull { it.agentId != agentId }?.index

    /** The turn [agentId] is working in [groupId] now, if it is. */
    fun turnOf(groupId: Long, agentId: Long): Working? = rounds[groupId]?.let { round ->
        synchronized(round) { round.working.values.firstOrNull { it.agentId == agentId } }
    }

    /**
     * Says [text] in [groupId] for [agent] while its turn goes on, as a reply to the message the turn is
     * answering: its acknowledgement, a piece of progress, a blocker. Null where the turn is over, so a late
     * call cannot post after the answer. What it names with @ is heard as any message of an agent is.
     */
    fun say(groupId: Long, agent: Agent, text: String): GroupSaid? {
        val turn = turnOf(groupId, requireNotNull(agent.id)) ?: return null
        val said = synchronized(turn) {
            if (turn.finished) return null
            turn.posted = true
            chats.sayAsAgent(groupId, agent, text, replyTo = turn.asked, inThread = turn.under).also { said ->
                turn.said += said
                // Told before it is drawn, as in [told].
                try {
                    chats.group(groupId)?.let { chats.notifyGroupMention(it, said) }
                } finally {
                    hub.post(groupId, "message", GroupChatMessageView.of(said))
                }
            }
        }
        heard(groupId, said)
        return said
    }

    /**
     * Posts [text] in [groupId] as [agent], a member of it speaking from somewhere else - a chat, a task, a
     * workflow - rather than answering a message there. Who is told and who is woken is as for its answers.
     */
    fun post(groupId: Long, agent: Agent, text: String, replyTo: Int?, inThread: Int?): GroupSaid =
        chats.sayAsAgent(groupId, agent, text, replyTo = replyTo, inThread = inThread).also { told(groupId, it) }

    /** What an agent said, on every open page, to the people it concerns, and to the agents it names. */
    private fun told(groupId: Long, said: GroupSaid) {
        // The people first and the pages after: a page clears the notifications of what it shows as it shows it (#128).
        try {
            tell(groupId, said)
        } finally {
            hub.post(groupId, "message", GroupChatMessageView.of(said))
        }
        heard(groupId, said)
    }

    /** The people [said] concerns, told in their bell and wherever else they chose; [groupMention] off where @all and @online were told already. */
    private fun tell(groupId: Long, said: GroupSaid, groupMention: Boolean = true) {
        // An agent that writes @all or @online notifies the people it reaches, as a person's does.
        chats.group(groupId)?.let {
            chats.notifyMentioned(it, said)
            // The person whose message it answers is told, as for any reply to them - unless an @all or
            // @online in the same message already told them: nobody is told twice.
            val quotedUser = said.quote?.userId
            if (quotedUser == null || said.reached.none { who -> who.username.equals(quotedUser, ignoreCase = true) }) chats.notifyQuoted(it, said)
            if (groupMention) chats.notifyGroupMention(it, said)
            chats.notifyThread(it, said)
        }
    }

    /**
     * The floor under an agent that does not acknowledge a job itself: when a turn that was asked something has
     * said nothing in the channel for [Tunable.GROUP_CHAT_ACK_SECONDS], the server says one line for it, in the
     * thread of the message it is answering, with the task's link where the turn has started one. Until then the
     * page showed only "is working" - for as long as the turn lasted. Cancelled when the turn ends.
     */
    private fun scheduleAcknowledgement(groupId: Long, agent: Agent, working: Working, ask: Ask): java.util.concurrent.ScheduledFuture<*>? {
        val seconds = tuning[Tunable.GROUP_CHAT_ACK_SECONDS]
        if (seconds <= 0 || !ask.named || working.asked == null) return null
        return acknowledger.schedule({
            runCatching {
                synchronized(working) {
                    if (working.finished || working.posted || working.hangup.hungUp) return@runCatching
                    working.posted = true
                    val where = if (working.under != null) "in this thread" else "here"
                    val line = "On it - I am working on this and will report back $where." +
                        (working.task?.let { " The work is [a task]($it)." } ?: "")
                    val said = chats.sayAsAgent(groupId, agent, line, replyTo = working.asked, inThread = working.under)
                    hub.post(groupId, "message", GroupChatMessageView.of(said))
                }
            }.onFailure { log.warn("Could not acknowledge for agent {} in group chat {}", agent.id, groupId, it) }
        }, seconds.toLong(), java.util.concurrent.TimeUnit.SECONDS)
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
                        "and it has something useful to add that nobody has said yet. A greeting, question or request put to the whole chat - " +
                        "\"hi all\", \"guys\", \"anyone\", \"do you have any suggestions?\" - with nobody named is addressed to every agent in it, " +
                        "${agent.name} included: answer YES. Answer NO when they are for somebody else by name, are people talking " +
                        "among themselves, have been answered already, or need nothing from ${agent.name}. Answer with the single word YES or NO.",
                ),
                ChatTurn(
                    "user",
                    recent.joinToString("\n\n") { "${it.authorName}: ${quoted(it).orEmpty()}${it.content}${attachedNote(it)}" } +
                        "\n\n" + whoIsHere(groupId) +
                        "\n\nShould ${agent.name} reply now? YES or NO.",
                ),
            ),
            brief = Brief(maxOutput = JUDGE_TOKENS, leastReasoning = true, noThinking = true),
        )
        return when (asked) {
            is ChatCompletion.Answered -> asked.content.trim().trimStart('*', '"', '\'').uppercase().startsWith("YES")
            else -> {
                // Counted as NO, so the agent stays quiet: said where somebody wondering why will look.
                log.info("Agent {} could not judge a message in group chat {}, so it stays quiet: {}", agent.id, groupId, asked)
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
     *
     * The reactions on a line are written after it, compactly -
     * `[👍 by Alice, Bob]` - so an agent knows a message was acknowledged
     * without anybody having said so; those on its own lines follow its turn
     * as a bracketed line of their own, since a reaction written into its own
     * words is one it would learn to write. An agent that may react
     * ([GroupChatReactTools]) is also shown each line's number, which is how
     * it names the one it reacts to.
     */
    /**
     * What a reply quotes, written ahead of its words so an agent reads what it answers: `[replying to Alice: "..."]`,
     * the original's words as they were when it was answered and cut to a few lines, or `[replying to a message that
     * was deleted]`. Null for a line that is not a reply.
     */
    private fun quoted(line: GroupSaid): String? {
        val quote = line.quote ?: return null
        if (quote.deleted) return "[replying to a message of ${quote.authorName} that was deleted] "
        val words = quote.text.orEmpty().replace(Regex("\\s+"), " ").trim()
        return "[replying to ${quote.authorName}: \"${if (words.length > QUOTED_CHARS) words.take(QUOTED_CHARS - 1) + "…" else words}\"] "
    }

    /**
     * What a message came with, said in words after it: the names of its files. A model that is sent no picture,
     * and an agent reading its session back, still knows something was attached.
     */
    private fun attachedNote(line: GroupSaid): String =
        if (line.attachments.isEmpty()) "" else "\n[Attached: " + line.attachments.joinToString(", ") { "${it.filename} (${it.contentType})" } + "]"

    private fun turns(
        group: GroupChat,
        agent: Agent,
        thread: List<GroupSaid>,
        ask: Ask,
        session: Long,
        shelved: String? = null,
        images: List<String> = emptyList(),
    ): List<ChatTurn> {
        val system = listOfNotNull(briefing.of(agent, session = session), rules(agent)).joinToString("\n\n")
        val window = thread.takeLast(tuning[Tunable.GROUP_CHAT_CONTEXT_MESSAGES]).dropWhile { it.agentId == agent.id }
        val from = window.firstOrNull()?.index ?: thread.size
        val happened = chats.notices(group).filter { it.messageIndex >= from }.groupBy { it.messageIndex }
        val numbered = reacts(agent)
        val reacted = chats.reactions(group).filter { it.messageIndex >= from }.groupBy { it.messageIndex }
        fun reactionsOn(index: Int): String? = reacted[index]?.groupBy { it.emoji }?.entries
            ?.joinToString("; ") { (emoji, who) -> "$emoji by " + who.joinToString(", ") { it.authorName } }
        val turns = mutableListOf(ChatTurn("system", system))
        val others = StringBuilder()
        fun flush(pictures: List<String> = emptyList()) {
            if (others.isNotEmpty()) turns += ChatTurn("user", others.toString().trimEnd(), pictures)
            others.clear()
        }
        fun noticesAt(index: Int) = happened[index].orEmpty().forEach { others.append("[").append(it.text).append(".]\n\n") }
        window.forEach { line ->
            noticesAt(line.index)
            if (line.agentId == agent.id) {
                flush()
                turns += ChatTurn("assistant", line.content)
                reactionsOn(line.index)?.let { others.append("[Reactions to your message above: ").append(it).append(".]\n\n") }
            } else {
                if (numbered) others.append("#").append(line.index).append(" ")
                others.append(line.authorName).append(if (line.agentId != null) " (agent)" else "").append(": ")
                quoted(line)?.let { others.append(it) }
                others.append(line.content)
                others.append(attachedNote(line))
                reactionsOn(line.index)?.let { others.append(" [").append(it).append("]") }
                others.append("\n\n")
            }
        }
        happened.keys.filter { it > (window.lastOrNull()?.index ?: -1) }.sorted().forEach(::noticesAt)
        val people = chats.membersOf(requireNotNull(group.id)).mapNotNull { member ->
            member.userId?.let { "${chats.nameOf(it)} (@$it)" }
                ?: member.agentId?.let { id -> agents.findByIdOrNull(id)?.name?.let { if (id == agent.id) "$it (agent - you)" else "$it (agent, @$it)" } }
        }
        others.append("[Group chat \"").append(group.title).append("\". In it: ").append(people.joinToString(", ")).append(".]\n")
        sessionSheds.standing(session)?.let { others.append("\n").append(it).append("\n") }
        shelved?.let { others.append("\n").append(it).append("\n") }
        // Which thread it is in, said where the question is: the system turn is the same for every turn and is not changed for this.
        val inThread = ask.thread?.let { root -> thread.firstOrNull { it.index == root } }
        others.append(
            if (inThread != null) {
                "\nThe latest message is in a thread under #${inThread.index} (${inThread.authorName}: \"${inThread.content.take(THREAD_QUOTED)}\"). " +
                    "Only that thread and the few lines of the channel before it are shown above. Your reply goes in the thread, so write it for those in it." +
                    (if (ask.named) "\nYou were named in the latest message: answer it."
                    else if (ask.woken) "\nSomething you set or asked for has arrived and woke you: act on it, or answer with exactly PASS."
                    else "\nNobody named you. Answer only if you have something the people in the thread need; otherwise answer with exactly PASS.")
            } else if (ask.woken) {
                "\nSomething you set or asked for has arrived - a reminder, a watcher, an answer - and woke you. " +
                    "Act on it, and say in the group chat what the others should know; if there is nothing, answer with exactly PASS."
            } else if (ask.named) {
                "\nYou were named in the latest message: answer it."
            } else {
                "\nNobody named you. If the latest message asks the whole chat something - a greeting, a question, a request " +
                    "to nobody in particular - it is asked of you too: answer it with what you would add. Answer with exactly PASS " +
                    "only when it is for somebody else by name, has been answered already, or needs nothing from you."
            },
        )
        // The pictures go with the last turn: it is the one that is answered.
        flush(images)
        return turns
    }

    /**
     * Who is in the chat, for the judge: one person and two agents is a person
     * talking to the agents, and a message to nobody in particular is for them.
     * Without it the judge read "do you have any suggestions?" as addressed to
     * nobody, and every agent in a channel of one person stayed quiet.
     */
    private fun whoIsHere(groupId: Long): String {
        val members = chats.membersOf(groupId)
        val people = members.count { it.userId != null }
        val agentsHere = members.count { it.agentId != null }
        val alone = if (people <= 1) " The person writing is the only person here, so what they say to nobody in particular is said to the agents." else ""
        return "[In this chat: $people ${if (people == 1) "person" else "people"} and $agentsHere ${if (agentsHere == 1) "agent" else "agents"}.$alone]"
    }

    /**
     * The rules of the room, the same for every turn so the system turn stays
     * as it was sent - which is why whether it may react is read off its grant,
     * fixed for the session, and not off anything said.
     */
    private fun rules(agent: Agent): String {
        val reacting = reacts(agent)
        return "You are ${agent.name}, taking part in a group chat with people and other agents. " +
            (if (reacting) "Each message somebody else wrote reaches you as `#12 Name: what they said`, numbered by its place in the chat; "
            else "Each message somebody else wrote reaches you as `Name: what they said`; ") +
            "your own earlier replies are yours. " +
            "What happened in the chat - somebody added, somebody leaving, a new name - reaches you in [square brackets]; it is not something to answer. " +
            "Reactions people and agents put on a message follow it in brackets, like [👍 by Alice]: the message was seen and acknowledged. " +
            "Write only your own reply, with no name in front of it. To address somebody, write @ and their name. " +
            "Answer only what is yours to answer, and keep it short: several people are reading. " +
            (if (reacting) "When all you would say is an acknowledgement - ok, thanks, done, noted, agreed, on it - react to the message with " +
                "${GroupChatReactTools.REACT} instead (👍, ✅, 🙏, 👀) and then answer $PASS, rather than writing it as a message. " else "") +
            (if (says(agent)) "When you are asked for work that will not be finished in this turn - something to look into, build, rebase, run as a task - " +
                "first call ${GroupChatSayTools.SAY} with one line: that you are on it, and whether you do it yourself here or in a task, with the task's link. " +
                "Then work, and say a real piece of progress or a blocker the same way. Your final answer is posted by itself, in the same thread: " +
                "do not repeat it with ${GroupChatSayTools.SAY}. " +
                "If a task already runs for what you are asked - the issue, the link - say so and give its link rather than starting a second one. " else "") +
            "When you have nothing to add, answer with exactly $PASS and nothing else - it is not shown to anybody."
    }

    /** Whether [agent] may speak mid-turn, so is told when to: its grant, as its tool array has it, fixed for the session. */
    private fun says(agent: Agent): Boolean = BuiltInTools.granted(agent, GroupChatSayTools.SAY)

    /** Whether [agent] may react to messages, so is shown their numbers and told when to: its grant, as its tool array has it. */
    private fun reacts(agent: Agent): Boolean = BuiltInTools.granted(agent, GroupChatReactTools.REACT)

    /** The turn's round, told to every page following the group chat as `work` frames under the agent's id. */
    private inner class HubWatch(
        private val groupId: Long,
        private val agent: Agent,
        private val working: Working,
        private val ask: Ask,
    ) : RoundWatch {
        private fun post(event: String, payload: Map<String, Any?>) {
            val frame = mapOf("agentId" to working.agentId.toString(), "n" to working.frames.size, "event" to event, "payload" to payload)
            working.frames += frame
            hub.post(groupId, "work", frame)
        }

        override fun thinking(text: String) = post("thinking", mapOf("text" to text))
        override fun thought(text: String, millis: Long) = post("thought", mapOf("text" to text, "millis" to millis))
        /*
         * What the model says beside a tool call stays in "is working", as a frame. It was posted to the channel as a
         * message of its own for a while (#705), and an agent working through a long task filled the channel with a
         * line per step (alice, rc.16: "stop spamming here"). What an agent wants said while it works, it says with
         * chat_say; its answer is posted when the turn ends.
         */
        override fun said(text: String) = post("said", mapOf("text" to text))

        override fun waiting(why: String, seconds: Long, attempt: Int, of: Int) =
            post("waiting", mapOf("why" to why, "seconds" to seconds, "attempt" to attempt, "of" to of))
        override fun called(at: Int, tool: String, arguments: String) = post("call", mapOf("at" to at, "tool" to tool, "arguments" to arguments))
        override fun returned(at: Int, result: String, failed: Boolean) {
            val link = links.of(result).takeIf { !failed }
            // The task the turn started - or found already running - is what an acknowledgement links.
            if (link != null && TASK_PAGE.matches(link.url)) working.task = link.url
            post("called", mapOf("at" to at, "result" to result, "failed" to failed, "link" to link))
        }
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

        private val TASK_PAGE = Regex("^/workspace/\\d+/tasks/\\d+")

        /** What a group agent's session is namespaced under, so the sessions list says what each is. */
        const val SESSION_PREFIX = "group"

        /** What an agent answers when it has nothing to add; never shown. */
        const val PASS = "PASS"

        /** A YES or a NO, with room for a model that puts a word around it. */
        private const val JUDGE_TOKENS = 16

        /** How much of an agent's prompt the judging call reads to know what the agent is for. */
        private const val JUDGED_PROMPT_CHARS = 600

        /** How many of the channel's own messages before a thread an agent asked there is shown, to know what it is about. */
        private const val THREAD_BACKGROUND = 3

        /** How much of the message that opened a thread is quoted to the agent answering in it. */
        private const val THREAD_QUOTED = 200

        /** How many pictures one turn is sent: the newest, since each is megabytes of base64 on every request. */
        private const val MOST_PICTURES = 4

        /** How much of the message a reply quotes an agent is shown: the gist, not the whole of it again. */
        private const val QUOTED_CHARS = 300

        fun sessionKey(groupId: Long, agentId: Long) = "$groupId:agent-$agentId"

        private val KEY = Regex("^$SESSION_PREFIX:(\\d+):agent-(\\d+)$")

        fun ofSessionKey(key: String): Pair<Long, Long>? =
            KEY.matchEntire(key)?.let { it.groupValues[1].toLong() to it.groupValues[2].toLong() }

        /** The group chat a group agent's session, or one it asked, belongs to. */
        private fun ofFamily(key: String): Long? =
            io.mszymanski.orknux.server.llm.SessionVisibility.groupFamilyOf(key)?.let { ofSessionKey(it)?.first }

        /** Whether an answer is the agent passing: the word alone, give or take its punctuation and case. */
        fun passes(text: String): Boolean = text.trim().trim('.', '!', '*', '"', '\'', '`', ' ').equals(PASS, ignoreCase = true)

        /** Whether two messages say the same, give or take case and spacing. */
        fun sameWords(one: String, other: String): Boolean = plain(one).equals(plain(other), ignoreCase = true)

        private fun plain(text: String): String = text.trim().replace(SPACES, " ")

        private val SPACES = Regex("\\s+")

        fun readingView(reading: Reading) = mapOf(
            "agentId" to reading.agentId.toString(),
            "name" to reading.name,
        )

        fun workingView(working: Working) = mapOf(
            "agentId" to working.agentId.toString(),
            "name" to working.name,
            "sessionId" to working.sessionId?.toString(),
        )
    }
}
