package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.attachment.view
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.format.DateTimeFormatter

/**
 * The chat screen.
 *
 * A chat belongs to the person who started it — the sidebar says USER CHATS —
 * so every read is filtered by the caller as well as by the workspace. Seeing a
 * workspace does not make somebody's conversations yours to read.
 */
@Controller
class ChatAPI(
    private val chats: ChatService,
    private val models: ModelService,
    private val titles: ChatTitles,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val agents: AgentRepository,
    private val settings: InstallationSettings,
    private val ownership: ChatOwnership,
    private val chatTools: ChatTools,
    /** What can be typed instead of said; see [ChatCommands]. */
    private val commands: ChatCommands,
    /** Which chats have a turn being answered; see [ChatWake]. */
    private val generations: ChatGenerations,
    /** How a sentence being typed might go on; see [ChatSentences]. */
    private val sentences: ChatSentences,
    private val replies: ChatReplies,
    /** The sessions a chat's turns and the agents it asked were recorded in, for what they cost. */
    private val llmSessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
    /** Whether this door is switched off in Admin -> Settings -> Modules. */
    private val pages: io.mszymanski.orknux.server.modules.ModuleSwitches,
    private val errorRecords: io.mszymanski.orknux.server.errors.ErrorRecordRepository,
    private val mapper: tools.jackson.databind.ObjectMapper,
) {

    /**
     * The commands this workspace offers, for the menu the slash opens.
     *
     * Asked of the server rather than written in the interface, because the chat
     * is not the only place people type: Slack's own slash commands arrive here
     * with nothing of the browser about them, and a list written in the browser
     * could be reached from one of the two places it belongs. What the chat adds
     * on top - starting a new chat, opening the find box - is its own, because a
     * Slack message cannot ask for either.
     */
    @QueryMapping
    fun chatCommands(@Argument workspaceId: Long): List<ChatCommandView> {
        requireWorkspaceAccess(workspaceId)
        return commands.commands()
    }

    /**
     * Runs one, as the person who typed it.
     *
     * The answer is what the tool said, which is JSON: the chat shows it as the
     * reply to what was typed, and a Slack handler would post the same thing.
     * Nothing is formatted here, because the two surfaces will not want it
     * formatted the same way.
     */
    @MutationMapping
    fun runChatCommand(
        @Argument workspaceId: Long,
        @Argument name: String,
        @Argument argument: String?,
    ): String {
        requireWorkspaceAccess(workspaceId)
        return commands.run(workspaceId, currentUser(), name, argument)
    }

    @QueryMapping
    fun chatSessions(@Argument workspaceId: Long): List<ChatSessionView> {
        requireWorkspaceAccess(workspaceId)
        // Names looked up once per list rather than once per chat: a list of 69 chats loaded the same agent 69 times.
        val names = Names()
        val held = chats.sessions(workspaceId, currentUser())
        // Every chat's answers in one query, for the counts beside their names.
        val answers = chats.answersIn(held.map { it.conversationId })
        return held.map { describe(it, names, chats.unread(it, answers)) }
    }

    /**
     * Which of the caller's chats in [workspaceId] have a turn being answered
     * right now - a model or an agent writing, My Claude Code being waited on,
     * a turn the server woke by itself - for the chat list to show them working.
     *
     * A query of its own rather than a field on [ChatSessionView], because it
     * is asked every few seconds and the list is not: the list counts every
     * chat's unread answers out of their threads, and this reads only what this
     * server holds in memory ([ChatGenerations]), so it costs a lookup per chat
     * that is answering and nothing per chat that is not. It is this server's
     * answer: a turn another replica is writing is not in it.
     */
    @QueryMapping
    fun chatsAnswering(@Argument workspaceId: Long): List<Long> {
        requireWorkspaceAccess(workspaceId)
        val user = currentUser()
        return generations.answeringChats()
            .mapNotNull { id -> chats.session(id)?.takeIf { it.workspaceId == workspaceId && it.userId == user }?.id }
            .sorted()
    }

    /**
     * Which of the caller's chats said this, for the search that looks inside
     * them. Off by default on the screen: most searches are for a chat by name,
     * and looking through everything ever said is a different question.
     */
    @QueryMapping
    fun chatsMentioning(@Argument workspaceId: Long, @Argument text: String): List<Long> {
        requireWorkspaceAccess(workspaceId)
        return chats.mentioning(workspaceId, currentUser(), text)
    }

    @QueryMapping
    fun chatSession(@Argument id: Long): ChatSessionView? {
        // Somebody else's chat reads as one that is not there, which is the same
        // answer ChatOwnership gives everywhere else and for the same reason.
        val session = chats.session(id)?.takeIf(ownership::owns) ?: return null
        return describe(session, unread = chats.unread(session))
    }

    /**
     * The chat read up to now, which clears the count beside its name. The
     * page asks when a chat is opened and again when an answer lands while it
     * is open - somebody looking at it has read it.
     */
    @MutationMapping
    fun markChatRead(@Argument id: Long): ChatSessionView {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        val read = requireNotNull(chats.markRead(id))
        return describe(read, unread = 0)
    }

    @QueryMapping
    fun chatMessages(@Argument id: Long): List<ChatMessageView> {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        // The flag calls: an administrator reads them only where the installation shows them in chats.
        val reveal = io.mszymanski.orknux.server.flag.ConcealedTools.shownInChat(access.isAdmin(), settings::concealedCallsHiddenInChats)
        return chats.messages(session, reveal = reveal).map {
            ChatMessageView(
                it.role,
                it.content,
                it.actor,
                it.takes,
                it.thinking,
                it.thinkingMillis,
                it.at,
                it.attachments.map { file -> file.view() },
                it.link,
                it.result,
            )
        }
    }

    /**
     * Why the chat's last question has no answer, where a turn failed on it -
     * a provider's rate limit, a model that could not be reached. Null where
     * the chat ends on an answer, or nothing failed since it was asked.
     *
     * The failure was said once, on the stream of the page that sent it, as a
     * banner gone at the next thing done; a page opened later, or one that had
     * lost the stream, showed the question and nothing under it, which reads as
     * a chat still thinking. The failure was already written down for Admin >
     * Reports > Errors, against the chat's session, and this reads it back.
     */
    @QueryMapping
    fun chatFailure(@Argument id: Long): ChatFailureView? {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        val last = chats.messages(session, reveal = false).lastOrNull() ?: return null
        if (last.role != "user") return null
        val conversation = session.llmSessionId ?: return null
        val failed = errorRecords.findFirstBySessionIdOrderByAtDesc(conversation) ?: return null
        val asked = last.at?.let { runCatching { java.time.OffsetDateTime.parse(it) }.getOrNull() }
        // A failure from before the question is an earlier turn's, already answered since.
        if (asked != null && failed.at.isBefore(asked.minusSeconds(1))) return null
        return ChatFailureView(failed.message, failed.at.toString())
    }

    /**
     * How the sentence being typed in this chat might go on. Issue #649.
     *
     * A query, not a mutation: nothing is written - not the chat, not its
     * session, not its history. The owner's own chat only, refused exactly as
     * every other read of it is, because what is typed and the turns shown to
     * the model with it are that person's conversation.
     */
    @QueryMapping
    fun chatCompletion(@Argument chatId: Long, @Argument text: String): String? {
        val session = chats.session(chatId) ?: throw ChatSessionNotFoundException(chatId)
        requireOwn(session)
        if (!pages.allows(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)) return null
        return sentences.continuation(session, text)
    }

    /**
     * Replies the person might send next to the answer this chat ends on, as
     * plain text. A query for the reason a completion is one: the history is
     * not written. What it does keep, on the chat's row, is the suggestions
     * themselves against the answer they were for, so asking again for the
     * same answer is not a second model call.
     */
    @QueryMapping
    fun chatReplySuggestions(@Argument chatId: Long): List<String> {
        val session = chats.session(chatId) ?: throw ChatSessionNotFoundException(chatId)
        requireOwn(session)
        if (!pages.allows(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)) return emptyList()
        return replies.suggestions(session)
    }

    @MutationMapping
    fun startChat(@Argument input: StartChatInput): ChatSessionView {
        requireChat()
        requireWorkspaceAccess(input.workspaceId)
        return describe(
            chats.start(
                workspaceId = input.workspaceId,
                openedIn = input.openedIn?.let { OPENED_IN_SHELL },
                userId = currentUser(),
                title = input.title ?: "New chat",
                /*
                 * Passed through as it arrived, null and all.
                 *
                 * Null is the ordinary case and not an omission: the sidebar's
                 * "+ New" names nobody, and which agent it opens on is
                 * [ChatService.lastUsed]'s to answer because that answer needs
                 * the person and their chats. There used to be a default worked
                 * out here, and because it was never null wherever the workspace
                 * had a model at all it shadowed the one that knew (issue #273).
                 */
                agentId = input.agentId,
                llmSessionId = input.llmSessionId,
                // A model to talk to directly, where no agent is named; see ModelChats.
                modelId = input.modelId.takeIf { input.agentId == null },
            ),
        )
    }

    @MutationMapping
    fun renameChat(@Argument id: Long, @Argument title: String): ChatSessionView {
        requireOwn(chats.session(id) ?: throw ChatSessionNotFoundException(id))
        return describe(chats.rename(id, title))
    }

    @MutationMapping
    fun setChatPinned(@Argument id: Long, @Argument pinned: Boolean): ChatSessionView {
        requireOwn(chats.session(id) ?: throw ChatSessionNotFoundException(id))
        return describe(chats.setPinned(id, pinned))
    }

    /**
     * How hard the chat's model thinks from its next turn, or null for the
     * model's own setting. The chat's owner only, and not audited, for the
     * reason renaming and pinning are not: a chat is one person's, and its
     * settings change nothing anybody else runs. Issue #654.
     */
    @MutationMapping
    fun setChatReasoningEffort(@Argument id: Long, @Argument effort: String?): ChatSessionView {
        requireOwn(chats.session(id) ?: throw ChatSessionNotFoundException(id))
        return describe(chats.setReasoningEffort(id, effort))
    }

    /**
     * The efforts the composer offers: what the model answering this chat
     * takes, by the rule its model page is drawn from. Empty hides the control.
     * Resolved per field rather than in [describe], so the sidebar's list of
     * chats does not read every chat's provider to draw nothing with it.
     */
    @SchemaMapping(typeName = "ChatSession", field = "reasoningEfforts")
    fun reasoningEfforts(view: ChatSessionView): List<String> {
        val session = chats.session(view.id) ?: return emptyList()
        val modelId = chats.modelAnswering(session) ?: return emptyList()
        return models.reasoningEfforts(modelId)
    }

    /**
     * What this chat has cost in money: the spend its session kept - priced
     * call by call at the model's prices when it was made - and every session
     * an agent asked from it, at any depth. A chat on a bare model keeps no
     * session, so its token totals are priced at its model's prices instead.
     *
     * Resolved per field, like [reasoningEfforts], so the sidebar's list of
     * chats does not walk every chat's sessions; the page asks for the chat
     * that is open.
     */
    @SchemaMapping(typeName = "ChatSession", field = "spentCost")
    fun spentCost(view: ChatSessionView): ChatSpentCostView? {
        val session = chats.session(view.id) ?: return null
        val own = session.llmSessionId
        if (own == null) {
            val modelId = session.modelId ?: return null
            if (session.spentInputTokens == 0L && session.spentOutputTokens == 0L) return null
            val cost = models.costOf(modelId, session.spentInputTokens, session.spentOutputTokens, session.spentCachedInputTokens, 0L)
            return ChatSpentCostView(cost?.takeIf { it.signum() > 0 }?.stripTrailingZeros()?.toPlainString(), cost == null)
        }
        val ids = mutableSetOf(own)
        var level: Collection<Long> = listOf(own)
        repeat(FAMILY_DEPTH) {
            if (level.isEmpty()) return@repeat
            level = llmSessions.findByParentSessionIdInOrderByIdAsc(level).mapNotNull { it.id }.filter { ids.add(it) }
        }
        val spent = llmSessions.findAllById(ids)
        val total = spent.fold(java.math.BigDecimal.ZERO) { sum, one -> sum + one.spentCost }
        return ChatSpentCostView(
            amount = total.takeIf { it.signum() > 0 }?.stripTrailingZeros()?.toPlainString(),
            partlyUnpriced = spent.any { it.spentPartlyUnpriced },
        )
    }

    /**
     * Plan, auto, or neither, from the composer. Issue #653. The owner's own
     * chat only, and no audit entry, like the pin and the name beside it: a
     * chat is one person's, and how they work in it is theirs.
     */
    @MutationMapping
    fun setChatMode(@Argument id: Long, @Argument mode: ChatMode): ChatSessionView {
        requireOwn(chats.session(id) ?: throw ChatSessionNotFoundException(id))
        return describe(chats.setMode(id, mode))
    }

    /**
     * Hands the chat to one of the workspace's agents; [chooseChatModel] hands
     * it to a model instead.
     *
     * The access check is the chat's, and which agent may be used is the
     * service's — an agent belongs to a workspace, and this chat belongs to one.
     */
    @MutationMapping
    @Transactional
    fun chooseChatAgent(@Argument id: Long, @Argument agentId: Long): ChatSessionView {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        return describe(chats.chooseAgent(id, agentId))
    }

    /**
     * Hands the chat to one of the workspace's chat models, to talk to
     * directly: no agent, and nothing but the model. See [ModelChats].
     *
     * It was here before issue #295 took it away, when a chat on a model was a
     * second, lesser path - one call, no session, nothing to read mid-turn. It
     * is back because that is no longer what one is: a chat on a model answers
     * through the agent loop as a bare agent made for the turn, and the
     * workaround it was taken away for - a hidden agent per model - is gone.
     * The owner's own chat, and no audit entry, as for choosing an agent.
     */
    @MutationMapping
    @Transactional
    fun chooseChatModel(@Argument id: Long, @Argument modelId: Long): ChatSessionView {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        return describe(chats.chooseModel(id, modelId))
    }

    /**
     * Hands the chat to the person's own Claude Code session ("My Claude
     * Code"), reached through the Orknux channel plugin. Only where this
     * installation has one person on it; see [io.mszymanski.orknux.server.claude.ClaudeCodeChats].
     */
    @MutationMapping
    @Transactional
    fun chooseChatClaudeCode(@Argument id: Long): ChatSessionView {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        return describe(chats.chooseOwn(id, io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE))
    }

    /** Hands the chat to the person's own Codex ("My GPT"), reached through the Orknux bridge on their computer; see [io.mszymanski.orknux.server.claude.CodexChats]. */
    @MutationMapping
    @Transactional
    fun chooseChatCodex(@Argument id: Long): ChatSessionView {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        return describe(chats.chooseOwn(id, io.mszymanski.orknux.server.claude.OwnAssistant.CODEX))
    }

    @MutationMapping
    fun deleteChat(@Argument id: Long): Boolean {
        val session = chats.session(id) ?: return false
        requireOwn(session)
        return chats.delete(id)
    }

    /**
     * Lists conversations held inside a Claude export without saving anything.
     * Used by the import dialog for both single files and bulk folder scans.
     */
    @QueryMapping
    fun claudeChatImportPreview(
        @Argument workspaceId: Long,
        @Argument content: String,
        @Argument filename: String?,
    ): List<ClaudeChatImportPreviewView> {
        requireChat()
        requireWorkspaceAccess(workspaceId)
        val maxBytes = settings.maxFileSizeMb().coerceAtLeast(1L) * 1024L * 1024L
        return ClaudeChatImport.parse(mapper, content, filename, maxBytes).map { conv ->
            ClaudeChatImportPreviewView(
                id = conv.id,
                title = conv.title,
                format = conv.format,
                messageCount = conv.messages.size,
                updatedAt = (conv.updatedAt ?: conv.createdAt)?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            )
        }
    }

    /**
     * Imports one or more conversations from a Claude.ai JSON/ZIP export or
     * Claude Code JSONL transcript as new chats owned by the caller.
     */
    @MutationMapping
    fun importClaudeChats(@Argument input: ImportClaudeChatInput): List<ChatSessionView> {
        requireChat()
        requireWorkspaceAccess(input.workspaceId)
        val maxBytes = settings.maxFileSizeMb().coerceAtLeast(1L) * 1024L * 1024L
        val parsed = ClaudeChatImport.parse(mapper, input.content, input.filename, maxBytes)
        val selected = input.conversationIds?.takeIf { it.isNotEmpty() }?.toSet()
            ?.let { wanted -> parsed.filter { it.id in wanted } }
            ?: parsed
        if (selected.isEmpty()) throw ChatImportEmptyException()
        val names = Names()
        return chats.importClaudeChats(
            workspaceId = input.workspaceId,
            userId = currentUser(),
            imported = selected,
            agentId = input.agentId,
            modelId = input.modelId.takeIf { input.agentId == null },
            useClaudeCode = input.claudeCode == true,
        ).map { describe(it, names, unread = 0) }
    }

    /**
     * Sends, and answers. What comes back is the answer, what it cost in time,
     * and what it cost in tokens and money.
     *
     * Composed of the same three calls the streaming path is composed of, and
     * for the reason [ChatService.ask] gives: the model is asked outside any
     * transaction, so the turn does not hold a connection - or, on SQLite, the
     * one write lock there is - for as long as the model and its tools take.
     * What is written is written either side of the asking.
     */
    /**
     * Writes into a turn that is being answered, for the agent to read at its
     * next round. Answers false where no turn is running - it ended between the
     * page deciding and this arriving - and the page then sends it as a turn of
     * its own. See [ChatService.postDuringTurn].
     */
    @MutationMapping
    fun postChatMessageDuringTurn(@Argument id: Long, @Argument text: String, @Argument attachmentIds: List<Long>?): Boolean {
        requireChat()
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        // A picture or a file is something said, as it is on a send.
        if (text.isBlank() && attachmentIds.isNullOrEmpty()) throw ChatMessageEmptyException()
        if (!generations.answering(id)) return false
        chats.postDuringTurn(id, currentUser(), text, attachmentIds.orEmpty())
        return true
    }

    /**
     * Send now: takes back what the caller wrote into the running turn and the
     * agent has not read yet, so the page can stop the turn and send it as a
     * turn of its own. Taken back first, before the interrupt, because a turn
     * that ends with something unread wakes the chat to answer it (ChatWake) -
     * and the page's own send would then be the second answer to one message.
     * See [ChatService.takeBackDuringTurn].
     */
    @MutationMapping
    fun takeBackChatMessages(@Argument id: Long): Int {
        requireChat()
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        return chats.takeBackDuringTurn(id, currentUser())
    }

    @MutationMapping
    fun sendChatMessage(@Argument id: Long, @Argument text: String): ChatAnswerView {
        requireChat()
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)

        // The chat's own tools, lent for this round only. The same shed the
        // streaming door lends, so what an agent may do does not depend on
        // which of the two the browser happened to use.
        // Registered as being answered, like the streaming door's turn, so
        // something arriving meanwhile is read by this turn rather than waking
        // a second one beside it. See ChatWake.
        /*
         * Not durable: the caller holds this request open for the answer and is
         * told when it fails, so a restart in the middle is theirs to retry -
         * answering it again as well would leave the chat with two.
         *
         * Claimed only where the chat is idle, and before anything is written:
         * this door answers with the answer, so it has no turn to join, and a
         * second turn beside a running one is two answers written into one
         * conversation. Refused instead; postChatMessageDuringTurn is how
         * something is said into a turn that is running.
         */
        val generation = ChatGeneration(durable = false)
        if (!generations.registerIfIdle(id, generation)) throw ChatAnsweringException()
        val start = try {
            chats.beginSend(id, text)
        } catch (failure: Exception) {
            generations.withdraw(id, generation)
            throw failure
        }
        /*
         * Released only once the answer is kept, as the streaming door does: a
         * message written while this turn ran and not yet read wakes the chat
         * when the turn is released, and a wake that started before the answer
         * was in the thread would answer as though it had never been given.
         */
        val answer = try {
            val said = chats.ask(start, shed = chatTools.shed(session), hangup = generation.hangup)
            val answered = when (said) {
                is ChatCompletion.Failed -> throw ChatModelUnusableException(said.reason)
                // The loop runs tools to a conclusion, so nothing reaching here is
                // still asking for one.
                is ChatCompletion.CalledTools ->
                    throw ChatModelUnusableException("The model asked for a tool that could not be run")
                is ChatCompletion.Answered -> said
            }
            chats.finishSend(
                id,
                answered.content,
                answered.reasoning,
                answered.reasoningMillis,
                answered.inputTokens,
                answered.outputTokens,
                answered.cachedInputTokens,
            )
            answered
        } finally {
            generations.release(id, generation)
        }
        // Same as the streaming path: a first exchange earns the chat a name.
        runCatching { titles.nameFrom(id, text, answer.content) }
        val named = chats.session(id) ?: session
        return ChatAnswerView(
            session = describe(named),
            answer = ChatMessageView(
                "assistant",
                answer.content,
                thinking = answer.reasoning.ifBlank { null },
                thinkingMillis = answer.reasoningMillis.takeIf { it > 0 },
            ),
            millis = answer.millis,
            inputTokens = answer.inputTokens,
            outputTokens = answer.outputTokens,
            cost = models.costOf(start.modelId, answer.inputTokens, answer.outputTokens, answer.cachedInputTokens, answer.cacheWriteTokens)?.toDouble(),
        )
    }

    /** The model and agent names a list of chats shares, each read once. */
    private inner class Names {
        private val modelNames = HashMap<Long, String?>()
        private val agentNames = HashMap<Long, String?>()
        fun model(id: Long): String? = modelNames.getOrPut(id) { models.model(id)?.name }
        fun agent(id: Long): String? = agentNames.getOrPut(id) { agents.findByIdOrNull(id)?.name }
    }

    private fun describe(session: ChatSession, names: Names = Names(), unread: Int = 0): ChatSessionView {
        return ChatSessionView(
            id = requireNotNull(session.id),
            workspaceId = session.workspaceId,
            title = session.title,
            pinned = session.pinned,
            modelId = session.modelId,
            modelName = session.modelId?.let(names::model),
            agentId = session.agentId,
            agentName = session.agentId?.let(names::agent),
            llmSessionId = session.llmSessionId,
            sharedSession = chats.sharesSession(session),
            createdAt = session.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            lastMessageAt = session.lastMessageAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            spentInputTokens = session.spentInputTokens,
            spentOutputTokens = session.spentOutputTokens,
            spentCachedInputTokens = session.spentCachedInputTokens,
            spentPictures = session.spentPictures,
            unreadCount = unread,
            reasoningEffort = session.reasoningEffort,
            mode = session.mode ?: ChatMode.DEFAULT,
            answeredBy = session.answeredBy,
        )
    }

    /**
     * Refuses while the chat is switched off.
     *
     * Only the writes ask: turning the chat off stops new conversations, it
     * does not make the ones already had unreadable, and an administrator
     * switching it back on should find them where they were.
     */
    private fun requireChat() {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)
    }

    private fun currentUser(): String =
        SecurityContextHolder.getContext().authentication?.name ?: "system"

    /**
     * A chat is one person's, so seeing the workspace is not enough.
     *
     * Asked of [ChatOwnership] rather than answered here, because the stream and
     * the files sent with a message have to give the same answer to the same
     * question.
     */
    private fun requireOwn(session: ChatSession) = ownership.requireOwn(session)

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }
}

data class StartChatInput(
    val workspaceId: Long,
    val title: String? = null,
    /** Where it is opened from, when not the browser: SHELL from Orknux Shell, which lends the agent the person's computer. */
    val openedIn: ChatOrigin? = null,
    /**
     * The agent to talk to.
     *
     * Null, with no [modelId] either, means nobody was named, and
     * [ChatService.lastUsed] answers it with the agent this person last talked
     * to here.
     */
    val agentId: Long? = null,
    /** A chat model to talk to directly, where no [agentId] is named; see [ModelChats]. */
    val modelId: Long? = null,
    /**
     * The LLM session this chat continues, when it was opened from one.
     *
     * A parameter on the ordinary start rather than a mutation of its own:
     * everything else about such a chat — who owns it, what answers it, how it
     * is sent to — is exactly a chat, and a second door would be the same door
     * with one more argument. Null, which is every chat started from the
     * sidebar, is a chat continuing nothing.
     */
    val llmSessionId: Long? = null,
)

data class ChatSessionView(
    val id: Long,
    val workspaceId: Long,
    val title: String,
    val pinned: Boolean,
    val modelId: Long?,
    /** Null when the model it named has been removed. */
    val modelName: String?,
    /** Set when an agent is answering rather than a bare model. */
    val agentId: Long?,
    /** What that agent is called, or null once it has been deleted. */
    val agentName: String?,
    /** The LLM session this chat is continuing, or null for one continuing none. */
    val llmSessionId: Long?,
    /** Whether that session is a shared one it was continued from, not the chat's own. */
    val sharedSession: Boolean = false,
    val createdAt: String,
    val lastMessageAt: String?,
    /**
     * What the whole chat has read and written, which is what survives a
     * reload. The last answer's own numbers are on [ChatAnswerView] and are
     * gone the moment the page is left.
     *
     * Nought means nothing was recorded rather than that nothing was spent, and
     * the screen draws nothing for it — the same rule the per-answer line
     * follows.
     */
    val spentInputTokens: Long,
    val spentOutputTokens: Long,
    /**
     * How many of [spentInputTokens] the provider reused from its cache. Every
     * round sends the whole conversation, so input summed over a long session
     * reads as millions of tokens a local server mostly never read again.
     */
    val spentCachedInputTokens: Long = 0,
    /** How many pictures were drawn here; a picture reports no tokens at all. */
    val spentPictures: Int,
    /** Answers that arrived since its owner last had it open; nought where there are none. */
    val unreadCount: Int = 0,
    /** The effort this chat asks for over its model's own, or null for the model's setting. */
    val reasoningEffort: String? = null,
    /** How the agent works here; see [ChatMode]. Issue #653. */
    val mode: ChatMode = ChatMode.DEFAULT,
    /** CLAUDE_CODE for "My Claude Code", CODEX for "My GPT", null for a chat a model or an agent answers. */
    val answeredBy: String? = null,
)

data class ChatMessageView(
    val role: String,
    val content: String,
    /**
     * Who said it, for a turn carried in from the session this chat continues.
     * Null for everything the chat said itself, which is what the screen uses
     * to tell the two apart.
     */
    val actor: String? = null,
    /**
     * What this answer said the earlier times it was given, oldest first. Empty
     * for an answer nobody has asked for again, and for every other kind of
     * line.
     */
    val takes: List<String> = emptyList(),
    /**
     * What the model thought on its way to this answer, or null where it
     * thought nothing anybody kept. Never part of [content] — see the schema
     * for why that is the whole arrangement rather than a detail.
     */
    val thinking: String? = null,
    /** How long that thinking went on for, or null where nobody measured it. */
    val thinkingMillis: Long? = null,
    /**
     * When it was sent, ISO-8601, or null for a line said before the chat
     * existed. The schema declared this before the view carried it, and a
     * declared field a view lacks resolves to null rather than failing - which
     * is how every message spent months claiming to have been sent at no time.
     */
    val at: String? = null,
    /** The files this message came with; see [ChatMessage.attachments]. */
    val attachments: List<io.mszymanski.orknux.server.attachment.ChatAttachmentView> = emptyList(),
    /** For a call, the page of the item it named; see [ChatMessage.link]. */
    val link: ItemLink? = null,
    /** For a call, what it got back; see [ChatMessage.result]. */
    val result: String? = null,
)

data class ChatAnswerView(
    val session: ChatSessionView,
    val answer: ChatMessageView,
    /** How long the model took, which the screen shows as what it thought for. */
    val millis: Long,
    /**
     * What the provider said it charged for, over the whole turn.
     *
     * The whole turn and not the last call: an agent that looked something up
     * paid for two rounds, and the last one's counts are a fraction of the bill
     * - the same fraction its stopwatch is of [millis], which has been the turn's
     * total since agents could call tools at all.
     *
     * Zero means the provider reported nothing rather than that nothing was
     * spent, so the screen draws nothing rather than a nought.
     */
    val inputTokens: Long,
    val outputTokens: Long,
    /**
     * What those tokens cost at the prices recorded on the model, or null when
     * it carries none. Null rather than zero for the reason `ModelPricing` gives:
     * no price recorded is not a price of nothing.
     */
    val cost: Double?,
)

/** Where a chat was opened, when not in the browser. */
enum class ChatOrigin { SHELL }

/** What a chat has cost; see [ChatAPI.spentCost]. */
data class ChatSpentCostView(
    /** In the models' currency, as a decimal; null where nothing priced was spent. */
    val amount: String?,
    /** Whether some call's model had no price, so [amount] is part of the whole. */
    val partlyUnpriced: Boolean,
)

/** How far down a chat's asked agents are followed for its cost: asks go a level or two deep. */
private const val FAMILY_DEPTH = 6

/** Why a chat's last question went unanswered, and when it failed. */
data class ChatFailureView(val reason: String, val at: String)
