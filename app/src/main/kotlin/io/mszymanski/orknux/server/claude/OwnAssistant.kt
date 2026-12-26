package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE
import io.mszymanski.orknux.server.chat.ANSWERED_BY_CODEX
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.device.DeviceKind
import org.springframework.stereotype.Service

/** What Orknux itself says in a chat an assistant of the person's own answers; the replies are the assistant's. */
class OwnAssistantWords(
    /** The first sentence said to a message nothing was there to take: it was not sent, and is not kept. */
    val notConnected: String,
    /** How to start one, said before [startCommand] is drawn as a block. */
    val howToStart: String,
    val startCommand: String,
    val stillWorking: String,
    /** The end of a wait it finished without replying to. */
    val finishedWithoutReply: String,
    val unavailable: String,
    /** The end of a wait Stop ended. */
    val stopped: String,
    /** The end of the wait for a message that was never picked up: it was taken back, and saying so is the only true thing to say. */
    val notTaken: String,
    /** Added to [stopped] when the message had not been picked up yet. */
    val notTakenStopped: String,
)

/**
 * The assistants of a person's own a chat may be answered by, each reached
 * through a client running on the person's computer. See [OwnAssistantChats].
 */
enum class OwnAssistant(
    /** [ChatSession.answeredBy] for a chat it answers. */
    val key: String,
    /** The door its client asks for messages through. */
    val device: DeviceKind,
    /** The program that answers, as a sentence names it. */
    val program: String,
    /** What the chat picker calls it. */
    val title: String,
    val words: OwnAssistantWords,
) {
    CLAUDE(
        ANSWERED_BY_CLAUDE_CODE,
        DeviceKind.CLAUDE,
        "Claude Code",
        "My Claude Code",
        OwnAssistantWords(
            notConnected = ClaudeCodeChats.NOT_CONNECTED,
            howToStart = "Start it with the Orknux channel, then send this again:",
            startCommand = ClaudeCodeChats.START_COMMAND,
            stillWorking = ClaudeCodeChats.STILL_WORKING,
            finishedWithoutReply = ClaudeCodeChats.FINISHED_WITHOUT_REPLY,
            unavailable = ClaudeCodeChats.UNAVAILABLE,
            stopped = ClaudeCodeChats.STOPPED,
            notTaken = ClaudeCodeChats.NOT_TAKEN,
            notTakenStopped = ClaudeCodeChats.NOT_TAKEN_STOPPED,
        ),
    ),
    CODEX(
        ANSWERED_BY_CODEX,
        DeviceKind.CODEX,
        "Codex",
        "My GPT",
        OwnAssistantWords(
            notConnected = CodexChats.NOT_CONNECTED,
            howToStart = "Connect it in the Orknux app under Preferences › My GPT, or run this in the folder it should work in, then send this again:",
            startCommand = CodexChats.START_COMMAND,
            stillWorking = CodexChats.STILL_WORKING,
            finishedWithoutReply = CodexChats.FINISHED_WITHOUT_REPLY,
            unavailable = "My GPT is switched off on this server.",
            stopped = CodexChats.STOPPED,
            notTaken = CodexChats.NOT_TAKEN,
            notTakenStopped = CodexChats.NOT_TAKEN_STOPPED,
        ),
    ),
    ;

    /** Where a link to a message's file points, under this client's own door. */
    val filesPath: String get() = "/api/${device.path}/files"

    companion object {
        fun ofKey(key: String?): OwnAssistant? = entries.firstOrNull { it.key == key }
        fun ofDevice(path: String): OwnAssistant? = entries.firstOrNull { it.device.path == path }
    }
}

/** The bridge to each of the person's own assistants, and which one a chat goes through. */
@Service
class OwnAssistants(bridges: List<OwnAssistantChats>) {

    private val byAssistant = bridges.associateBy { it.assistant }

    operator fun get(assistant: OwnAssistant): OwnAssistantChats = byAssistant.getValue(assistant)

    /** What answers [chat] where it is an assistant of the person's own; null for a chat a model or an agent answers. */
    fun of(chat: ChatSession): OwnAssistantChats? = OwnAssistant.ofKey(chat.answeredBy)?.let(::get)

    /** The one of [user]'s connected now to start a chat with where nothing else could answer it; null where none is. */
    fun connected(user: String): OwnAssistant? = OwnAssistant.entries.firstOrNull { get(it).connected(user) }
}
