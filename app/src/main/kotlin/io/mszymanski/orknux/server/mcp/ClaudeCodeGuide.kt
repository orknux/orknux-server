package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import org.springframework.stereotype.Component

/**
 * How to connect Orknux the other way round: My Claude Code, an Orknux chat
 * answered by the Claude Code session that is reading this.
 *
 * A Claude Code connected to the MCP endpoint is already half of that - the
 * person has it and has an Orknux - so the endpoint offers it the other half
 * as a resource and a prompt beside the workspace's skills. Offered to every
 * client rather than to those whose `clientInfo` says Claude Code: a session
 * id is optional and a client name is whatever a client writes, and a guide a
 * non-Claude client can read is harmless where a missing one is not. The page
 * says who it is for.
 *
 * The commands are the orknux-claude plugin's README's, word for word; a
 * changed command there is a changed page here. It says what AGENTS.md holds
 * the plugin to: Orknux never holds a Claude credential, and My Claude Code is
 * a person's conversation, not a model anything else runs on.
 */
@Component
class ClaudeCodeGuide(
    private val address: InstallationAddress,
    private val web: WebProperties,
) {

    /** The page, with this installation's address in its links. */
    fun page(): String {
        val clients = link("/preferences#clients")
        return """
            # Connect Orknux to this Claude Code (My Claude Code)

            This page is for **Claude Code**. You reach Orknux through its MCP server; My Claude Code is the
            same connection the other way round: an Orknux chat answered by this Claude Code session. Somebody
            picks **My Claude Code** in a chat's agent picker, in the assistant of a document, diagram,
            wireframe or sheet, or under *Answered by* in Quick Chat, and what they write arrives in this
            session; your replies go back into their chat.

            ## Set it up

            1. Install the plugin (it needs [Bun](https://bun.sh)). In Claude Code:

               ```
               /plugin marketplace add orknux/orknux-claude
               /plugin install orknux@orknux
               ```

            2. Enable it if it is not: in `/plugin` › **Installed** choose `orknux` and enable it, or set
               `"orknux@orknux": true` under `enabledPlugins` in `~/.claude/settings.json`. Adding the
               marketplace does not install it, and installed is not enabled.

            3. Start Claude Code with the channel. Channels are a research preview, and until this one is on
               Anthropic's approved list it loads with the development flag:

               ```
               claude --dangerously-load-development-channels plugin:orknux@orknux
               ```

               Claude Code asks to confirm once per start. Only a session started this way collects messages.

            4. Pair it. In Orknux open **Preferences › Connected clients** - $clients - press
               **Connect a client**, copy the pairing link it shows and paste it into the session:

               ```
               connect to Orknux: ${link("/pair/")}<code>
               ```

               (`<code>` is the one Orknux shows, such as `K7P-4QX`; it works once, for a few minutes). Claude calls the
               channel's `orknux_connect` tool, which trades the code for a credential of its own and connects
               at once - no restart, nothing to edit. `/orknux:configure <link>` does the same. What it
               connected to is kept in `~/.claude/channels/orknux/.env`, so the next start connects by itself.

            Then start a chat in Orknux and pick **My Claude Code**. The corner of Orknux shows
            **Claude Code connected** while the session runs.

            ## What it can do (plugin 1.4.0 and later)

            - **Files**: a file sent with a message is downloaded to `~/.orknux/claude-files/<chat>/` and the
              session is told its path.
            - **Messages mid-turn**: what the person writes while a turn is running reaches the session as it
              is written, rather than waiting for the reply.
            - **Buttons**: the `ask` tool puts a question with options to the person, and the chat draws them
              as buttons.
            - **History**: a chat's history is kept in Orknux; the `history` tool reads the earlier messages a
              new session has not seen.
            - Tool approvals Claude Code asks for are shown in the chat and answered there, and the chat shows
              what the session is doing while it works.

            ## What stays where

            Orknux carries text and nothing else. This Claude Code session makes every model call, signed in
            however it is signed in; **Orknux never sees, stores or uses a Claude credential**. Each message
            reaches only the Claude Code of the person whose chat it is. My Claude Code is a conversation,
            not a model: Orknux agents, workflows, triggers and schedules never run on it.

            To update: `/plugin marketplace update orknux`, then restart Claude Code with the channel.
            Orknux shows the version under **Preferences › Connected clients**.
        """.trimIndent()
    }

    private val base: String
        get() = address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(base, path)

    companion object {
        /** Where the page is read as a resource. */
        const val URI = "orknux://guides/my-claude-code"

        /** Its name, as a resource and as a prompt. */
        const val NAME = "my-claude-code"

        const val TITLE = "Connect Orknux to this Claude Code (My Claude Code)"

        const val DESCRIPTION =
            "For Claude Code: how to install, start and pair the orknux-claude plugin, so an Orknux chat is " +
                "answered by this session."
    }
}
