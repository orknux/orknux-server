package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * "My Claude Code": a chat answered by the person's own Claude Code session
 * rather than by a model of this installation's.
 *
 * Orknux carries text and nothing else. The person starts Claude Code
 * themselves, with the Orknux channel plugin; the plugin asks this server for
 * their messages ([DeviceKind.CLAUDE]), pushes each into the session, and posts
 * Claude's replies back here. Every model call is Claude Code's own, under its
 * own sign-in - this server never holds, forwards or uses a Claude credential,
 * which is the line Anthropic's terms draw for a third party.
 *
 * And it is each person's own: delivered only to the session of the person
 * whose chat it is, and never a model an agent, a workflow, a trigger or a
 * schedule can run on - those run for whoever set them off, which is a product using
 * somebody's plan, and they stay on the installation's own providers.
 */
@Service
class ClaudeCodeChats(
    links: DeviceLinks,
    chats: ChatSessionRepository,
    service: ChatService,
    generations: ChatGenerations,
    tuning: Tuning,
    mapper: ObjectMapper,
    web: io.mszymanski.orknux.server.security.WebProperties,
    files: ClaudeCodeFiles,
    history: ClaudeCodeHistory,
    /** Places other than a chat or a page - a Slack thread - and how a reply reaches each. */
    destinations: List<ClaudeCodeDestination> = emptyList(),
) : OwnAssistantChats(OwnAssistant.CLAUDE, links, chats, service, generations, tuning, mapper, web, files, history, destinations) {

    override fun notConnectedException(): RuntimeException = io.mszymanski.orknux.server.chat.ChatClaudeCodeNotConnectedException()

    companion object {
        /** The end of a wait Claude Code finished without replying to; a reply it sends later still arrives as a message of its own. */
        const val FINISHED_WITHOUT_REPLY = "Claude Code finished without sending a reply. If it writes one later, it will appear here."

        const val UNAVAILABLE = "My Claude Code is switched off on this server."

        /** The first sentence of [notConnected]: the message was not sent, and is not kept. */
        const val NOT_CONNECTED = "Your Claude Code isn't connected, so this was not sent."

        /**
         * How a person starts Claude Code with the Orknux channel. The
         * development flag while channels are a research preview and this one
         * is not on Anthropic's approved list; plain `--channels` once it is,
         * or where an organisation approves it.
         */
        const val START_COMMAND = "claude --dangerously-load-development-channels plugin:orknux@orknux"

        const val STILL_WORKING = "Claude Code is still working on this. Its answer will appear here when it is ready."

        /** The end of a chat's wait that Stop ended; a reply Claude Code sends later still arrives. */
        const val STOPPED = "Stopped waiting. Claude Code may still answer; its reply will appear here."

        /** The end of the wait for a message Claude Code never picked up: it was taken back, and saying so is the only true thing to say. */
        const val NOT_TAKEN = "Your Claude Code did not pick this message up, so it was taken back and not sent. " +
            "It may be busy with something else, or have lost its connection. Send it again."

        /** Added to the Stop wording when the message had not reached Claude Code yet. */
        const val NOT_TAKEN_STOPPED = "It had not reached Claude Code yet, so it was not sent."
    }
}

class ClaudeCodeUnavailableException : RuntimeException(ClaudeCodeChats.UNAVAILABLE)
