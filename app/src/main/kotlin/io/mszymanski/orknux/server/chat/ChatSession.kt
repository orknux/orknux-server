package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * One conversation, as this application knows it.
 *
 * The messages are not here. They live in Spring AI's chat memory store, keyed
 * by [conversationId] — which is the reason for using it: a workflow run will
 * key a conversation the same way, so every agent in that run reads and writes
 * one thread instead of each keeping its own. What this holds is everything
 * that store has no opinion about: who owns it, what it is called, what answers
 * it, and whether it is pinned.
 */
@Entity
@Table(name = "chat_session")
class ChatSession(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /** A UUID: Spring AI's column is VARCHAR(36), which is exactly one. */
    @Column(name = "conversation_id", nullable = false, length = 36)
    val conversationId: String,

    @Column(nullable = false, length = 200)
    var title: String,

    /**
     * Whether a model gave [title] rather than a person. Only a given title is
     * ever replaced: one somebody typed stays what they typed.
     */
    @Column(name = "title_generated", nullable = false)
    var titleGenerated: Boolean = false,

    /** Exchanges finished since the title was last given, counted towards naming it again. */
    @Column(name = "turns_since_title", nullable = false)
    var turnsSinceTitle: Int = 0,

    /** The LDAP uid of whoever started it; the sidebar says USER CHATS. */
    @Column(name = "user_id", nullable = false, length = 120)
    val userId: String,

    /** Null once the model it named was removed, which leaves the history readable. */
    @Column(name = "model_id")
    var modelId: Long? = null,

    /**
     * The agent answering, when it is one. Null with [modelId] set and no
     * [answeredBy] is a chat on the model alone; see [ModelChats].
     *
     * The model stays set alongside: an agent supplies one, and keeping what was
     * actually used means the history still says what answered it after the
     * agent is edited or deleted.
     */
    @Column(name = "agent_id")
    var agentId: Long? = null,

    /**
     * The LLM session this chat writes into, or null for a chat that needs
     * none.
     *
     * Two ways it gets one. It was opened from a session's page, and is
     * continuing a conversation an agent was already having — that is a
     * pointer, set before the chat exists. Or it has an agent of its own, and
     * `ChatService.recording` opens it one on the first send: an agent calls
     * tools, and what a tool returned survives nowhere else once its round has
     * ended.
     *
     * The second of those bends a rule worth restating. A session is found by a
     * key its caller computed, and a chat computes no key — one invented for a
     * chat names a conversation nothing else can arrive at, which is the
     * opposite of what a session is for. It is bent only where a chat has
     * something a thread cannot hold, and bent as narrowly as it can be: the
     * key is this chat's conversation id, so nothing else can arrive at it even
     * by accident. A chat on a model has one too: it answers through the
     * same loop, as the bare agent [ModelChats] makes for it.
     *
     * Never moved once set, which is why nothing outside that one method
     * assigns it. What was already said is copied into this chat's thread when
     * it opens, and a chat that changed session afterwards would be holding one
     * conversation's words while writing into another's.
     */
    @Column(name = "llm_session_id")
    var llmSessionId: Long? = null,

    /**
     * Who answers when it is not a model of this installation's: [ANSWERED_BY_CLAUDE_CODE]
     * for the person's own Claude Code session, reached through the Orknux
     * channel plugin. Null for a chat a model or an agent answers.
     */
    @Column(name = "answered_by", length = 32)
    var answeredBy: String? = null,

    /**
     * Where the chat was opened, when not in the browser: [OPENED_IN_SHELL]
     * for Orknux Shell. Such a chat offers its agent the person's own computer
     * through `terminal_run` - opening it there is how they lend it - and no
     * other chat ever does.
     */
    @Column(name = "opened_in", length = 32)
    var openedIn: String? = null,

    @Column(nullable = false)
    var pinned: Boolean = false,

    /**
     * How many of the thread's answers its owner has seen; the sidebar's
     * unread count is the answers there are less this. A count, not a time:
     * the thread is rewritten whole on every save, timestamps and all.
     */
    @Column(name = "read_answers", nullable = false)
    var readAnswers: Int = 0,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    /** Orders RECENT, and is null on a chat nobody has said anything in. */
    @Column(name = "last_message_at")
    var lastMessageAt: OffsetDateTime? = null,

    /**
     * What this whole chat has read and written, added to as each turn lands.
     *
     * A running total rather than a table of turns: it is one number and one
     * number is what it is for. `chat_answer_take` set out what a chat-side
     * table has to justify and a per-turn one would clear the bar without
     * earning anything - `model_usage_day` already holds every call at the
     * grain an invoice is read at, and a per-turn row here would need to say
     * which turn, which a regenerate makes ambiguous exactly where the money
     * is.
     *
     * Every round of every turn, an agent's lookups included, because that is
     * what the provider charged for and what #227 already reports on the answer
     * itself. A turn that failed halfway adds nothing: what is added is added by
     * [ChatService.finishSend], which only an answered turn reaches, and a
     * failure carries no counts to add anyway.
     *
     * Tokens, never money. Prices belong to the model and models are repriced,
     * so a stored money total is arithmetic nobody can check afterwards - and a
     * chat can be moved onto another model mid-conversation, so costing the
     * total at whichever model answers now would be no better. The per-answer
     * line keeps the money, where the model and its prices are both in front of
     * you.
     */
    @Column(name = "spent_input_tokens", nullable = false)
    var spentInputTokens: Long = 0,

    @Column(name = "spent_output_tokens", nullable = false)
    var spentOutputTokens: Long = 0,

    /** How many of [spentInputTokens] the provider said it reused from its cache. Issue #627. */
    @Column(name = "spent_cached_input_tokens", nullable = false)
    var spentCachedInputTokens: Long = 0,

    /**
     * How many pictures this chat has had drawn in it.
     *
     * Counted rather than costed in tokens. An image model charges per picture
     * and reports no counts at all, so a drawn picture adds nought to the two
     * above; left at that, a chat that spent real money on pictures would read
     * as a chat that spent nothing. It is said beside the tokens rather than
     * folded into them, because a picture is not a token.
     */
    @Column(name = "spent_pictures", nullable = false)
    var spentPictures: Int = 0,

    /**
     * How hard the model thinks in this chat, chosen from the composer, or null
     * for the model's own setting. Issue #654.
     *
     * Sent in place of the model's `reasoningEffort` for this chat's turns and
     * never written back to it: the model is shared by every agent and step
     * that names it, and one person wanting a quick answer here is no reason
     * for all of them to think less. Checked against the provider when it is
     * set; a provider that does not take it is still sent nothing, because
     * the client asks [io.mszymanski.orknux.connector.model.ChatParameters]
     * again at the moment of sending.
     */
    @Column(name = "reasoning_effort", length = 16)
    var reasoningEffort: String? = null,

    /**
     * How the agent works in this chat: planning first, or going ahead without
     * stopping. Null is [ChatMode.DEFAULT], which is how every chat worked
     * before the switch existed, so a chat nobody switched stores nothing.
     * Issue #653.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "chat_mode", length = 16)
    var mode: ChatMode? = null,

    /**
     * The replies suggested under the latest answer, one per line, and a
     * digest of the answer they were made for. Written only by
     * [ChatSessionRepository.keepReplySuggestions], never through a save of
     * the row, so a turn saving its spend cannot be overwritten by them; a
     * save that writes back an older pair is harmless, because a pair for
     * another answer is simply not used. See `ChatReplies`.
     */
    @Column(name = "reply_suggestions")
    var replySuggestions: String? = null,

    @Column(name = "reply_suggestions_for", length = 64)
    var replySuggestionsFor: String? = null,
)

/**
 * How an agent works in one chat, switched from the composer. Issue #653.
 *
 * In the spirit of a coding assistant's modes, and only three of them, because
 * each is a different answer to one question - when does the person get a say.
 */
enum class ChatMode {
    /** As it always was: the agent uses what it holds, and a person is asked where a tool asks one. */
    DEFAULT,

    /**
     * The agent only looks - it is offered the tools that change nothing - and
     * ends by putting a plan to the person. Approving it puts the chat back in
     * [DEFAULT] and hands the plan back as the next thing to do.
     */
    PLAN,

    /**
     * The agent goes through its tools without stopping: a call that would wait
     * for a person to allow it is allowed. Still only within what it was
     * granted - a tool it does not hold is not one auto mode can give it.
     */
    AUTO,
}

interface ChatSessionRepository : JpaRepository<ChatSession, Long> {

    /**
     * The sidebar, in the order it draws: pinned first, then by when each was
     * last spoken in - or made, for a chat nothing has been said in yet.
     *
     * One coalesced key rather than `lastMessageAt desc, createdAt desc`,
     * because the engines disagree on where a null goes: Postgres sorts it
     * first in a descending order, so every chat nobody ever spoke in - however
     * old - sat above the one somebody was talking in, and a reload opened
     * one of those instead.
     */
    @Query(
        "select c from ChatSession c where c.workspaceId = :workspaceId and c.userId = :userId " +
            "order by c.pinned desc, coalesce(c.lastMessageAt, c.createdAt) desc, c.id desc",
    )
    fun sidebar(workspaceId: Long, userId: String): List<ChatSession>

    fun findByConversationId(conversationId: String): ChatSession?

    /**
     * Every chat in a workspace, whoever's, newest first - for an admin
     * workspace that may read chats, and nothing else: a person's own chats
     * are [sidebar].
     */
    fun findByWorkspaceIdOrderByIdDesc(workspaceId: Long, pageable: org.springframework.data.domain.Pageable): org.springframework.data.domain.Page<ChatSession>

    /** The chat recording into this LLM session, for something arriving at it; see `ChatWake`. */
    fun findFirstByLlmSessionId(llmSessionId: Long): ChatSession?

    fun findByModelId(modelId: Long): List<ChatSession>

    /** The suggested replies for one answer, written on their own so nothing else on the row is touched. */
    @Modifying
    @Transactional
    @Query("update ChatSession c set c.replySuggestions = :suggestions, c.replySuggestionsFor = :answer where c.id = :id")
    fun keepReplySuggestions(id: Long, suggestions: String, answer: String): Int
}

class ChatSessionNotFoundException(val id: Long) : RuntimeException("No chat with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

/** An agent that cannot answer, and why — the picker says so rather than failing later. */
class ChatAgentUnusableException(val says: String) : RuntimeException(says), Refusal {

    override val arguments get() = mapOf("says" to says)
}

/**
 * A workspace with no agent to chat with.
 *
 * A condition that did not exist until a chat on a bare model stopped being
 * something this product opens (issue #295): before that every workspace with a
 * model could hold a conversation, whether or not anybody had built an agent.
 *
 * Its own refusal, and not [ChatAgentUnusableException] with a sentence in it,
 * because the two ask for different things. An unusable agent is one to pick
 * again; this one is one to *make*, and the screen that catches it says so and
 * offers the way — which it can only do if it can tell the two apart by code.
 */
class ChatAgentMissingException :
    RuntimeException("This workspace has no agent to chat with; add one first")

/**
 * A session that cannot be continued here, and why.
 *
 * Refused at the start rather than at the first send. A chat bound to a session
 * it may not write into is a chat that looks like a continuation and is not one,
 * and the first thing anybody would do with it is say something into nowhere.
 */
class ChatLlmSessionUnusableException(val says: String) : RuntimeException(says), Refusal {

    override val arguments get() = mapOf("says" to says)
}

class ChatTitleInvalidException : RuntimeException("A chat needs a title")

class ChatMessageEmptyException : RuntimeException("There is nothing to send")

/**
 * Files sent to a Claude Code whose plugin does not download them: one older
 * than the `files` capability, which is handed text and nothing else. A newer
 * plugin is handed a link per file ([io.mszymanski.orknux.server.claude.ClaudeCodeFiles]).
 */
class ChatClaudeCodeFilesException : RuntimeException(
    "Files cannot be sent to your Claude Code from here. Put the file where Claude Code can read it on your computer, and tell it where. " +
        "Or update the Orknux plugin in Claude Code (/plugin marketplace update orknux, then start Claude Code again): a newer one takes files.",
)

/**
 * A message written while My Claude Code was answering, with no Claude Code
 * connected to take it: refused, and nothing written, so the page puts the
 * words back in the composer. A turn's own message to a session that is not
 * there is answered in the chat instead ([io.mszymanski.orknux.server.claude.ClaudeCodeChats.notConnected]).
 */
class ChatClaudeCodeNotConnectedException : RuntimeException(io.mszymanski.orknux.server.claude.ClaudeCodeChats.NOT_CONNECTED)

/** The same for My GPT: no Codex is connected to take what was written, or answered. */
class ChatCodexNotConnectedException : RuntimeException(io.mszymanski.orknux.server.claude.CodexChats.NOT_CONNECTED)

class ChatDisabledException : RuntimeException("Chat is turned off for this installation")

/** A video sent to a model whose Takes video switch is off. */
class ChatVideoNotTakenException(val model: String) :
    RuntimeException(io.mszymanski.orknux.connector.model.VideoInput.notTaken(model)), Refusal {
    override val arguments get() = mapOf("model" to model)
}

/** A video sent to a model on a provider whose API has no video part at all. */
class ChatVideoNotCarriedException(val model: String, val provider: String) :
    RuntimeException(io.mszymanski.orknux.connector.model.VideoInput.notCarried(model, provider)), Refusal {
    override val arguments get() = mapOf("model" to model, "provider" to provider)
}

/** A video larger than Admin Settings' Video Attachment Limit. */
class ChatVideoTooLargeException(val filename: String, val megabytes: Long, val limit: Int) : RuntimeException(
    "$filename is $megabytes MB, and a video sent to a model may be at most $limit MB. " +
        "Send a shorter one, or raise Video Attachment Limit in Admin Settings.",
), Refusal {
    override val arguments get() = mapOf("filename" to filename, "megabytes" to megabytes, "limit" to limit)
}

/** A sound sent to a model whose Takes audio switch is off. */
class ChatAudioNotTakenException(val model: String) :
    RuntimeException(io.mszymanski.orknux.connector.model.AudioInput.notTaken(model)), Refusal {
    override val arguments get() = mapOf("model" to model)
}

/** A sound sent to a model on a provider whose API has no audio part at all. */
class ChatAudioNotCarriedException(val model: String, val provider: String) :
    RuntimeException(io.mszymanski.orknux.connector.model.AudioInput.notCarried(model, provider)), Refusal {
    override val arguments get() = mapOf("model" to model, "provider" to provider)
}

/** A sound in a format the answering model's server does not decode - flac to OpenAI's own API. */
class ChatAudioFormatNotTakenException(val format: String, val provider: String, val formats: String) : RuntimeException(
    io.mszymanski.orknux.connector.model.AudioInput.formatNotTaken(format, provider, formats.split(", ")),
), Refusal {
    override val arguments get() = mapOf("format" to format, "provider" to provider, "formats" to formats)
}

/** A sound larger than Admin Settings' limit on audio sent to a model. */
class ChatAudioTooLargeException(val filename: String, val megabytes: Long, val limit: Int) : RuntimeException(
    "$filename is $megabytes MB, and a sound sent to a model may be at most $limit MB. " +
        "Send a shorter one, or raise the audio limit under Limits in Admin Settings.",
), Refusal {
    override val arguments get() = mapOf("filename" to filename, "megabytes" to megabytes, "limit" to limit)
}

class ChatModelNotChosenException :
    RuntimeException("This chat has no model to answer with; choose one first")

/** A chat with no agent answers in one call, so nothing written while it answers can reach it. */
class ChatCannotBeToldMidTurnException :
    RuntimeException("This chat's model answers in one go and cannot read anything while it does; send it once the answer is in")

class ChatModelUnusableException(val reason: String) : RuntimeException(reason), Refusal {

    override val arguments get() = mapOf("reason" to reason)
}

/** A model chosen for a chat that this workspace neither owns nor is lent, or one that is gone. */
class ChatModelUnreachableException(val id: Long) :
    RuntimeException("No model with id $id can be chatted with in this workspace"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

/** A model chosen for a chat that does not chat; the same sentence a task refuses one with. */
class ChatModelNotChatException(val model: String) : RuntimeException("$model does not answer questions"), Refusal {

    override val arguments get() = mapOf("model" to model)
}

/** [ChatSession.openedIn] for a chat opened in Orknux Shell. */
const val OPENED_IN_SHELL = "SHELL"

/** [ChatSession.answeredBy] for "My Claude Code". */
const val ANSWERED_BY_CLAUDE_CODE = "CLAUDE_CODE"

/** [ChatSession.answeredBy] for "My GPT", the person's own Codex. */
const val ANSWERED_BY_CODEX = "CODEX"
