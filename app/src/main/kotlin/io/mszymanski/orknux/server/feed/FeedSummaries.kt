package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.ModelChatClient
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.WorkspaceChatModels
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentConversation
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/** Summarize was pressed with nothing chosen to answer, or with a choice that is not this workspace's to use. */
class FeedSummaryAnswererInvalidException(val answeredBy: String) :
    RuntimeException("Choose a chat model or an agent of this workspace to summarize with; \"$answeredBy\" is not one"), Refusal {
    override val arguments get() = mapOf("answeredBy" to answeredBy)
}

/** The model or agent did not answer, in its own words. */
class FeedSummaryFailedException(val reason: String) :
    RuntimeException("The summary could not be written: $reason"), Refusal {
    override val arguments get() = mapOf("reason" to reason)
}

/** There is nothing to summarize: no article and no summary in the feed. */
class FeedSummaryNothingException : RuntimeException("This item holds no text to summarize")

/**
 * Who answers a summary: a chat model of the workspace, or one of its agents.
 * Written `model:<id>` or `agent:<id>`, which is also the key a summary is kept
 * under.
 */
data class FeedAnswerer(val kind: String, val id: Long) {
    val key: String get() = "$kind:$id"

    companion object {
        fun parse(said: String): FeedAnswerer? {
            val (kind, id) = said.split(':', limit = 2).takeIf { it.size == 2 } ?: return null
            if (kind != MODEL && kind != AGENT) return null
            return id.toLongOrNull()?.let { FeedAnswerer(kind, it) }
        }

        const val MODEL = "model"
        const val AGENT = "agent"
    }
}

/**
 * Asks a model or an agent to summarize, once.
 *
 * A model is asked the way a chat's title is ([ModelChatClient.complete]): one
 * system turn saying what is wanted and in which language, and the text.
 *
 * An agent is asked the way one agent asks another for an answer
 * ([AgentConversation.answer] with its own briefing and one user turn): as
 * itself - its instructions, its model - for one answer, in no chat and no
 * session. Read-only, so an agent that holds tools that change things can still
 * look something up but cannot act on an article it was only asked to read.
 */
@Component
class FeedSummaries(
    private val models: ModelChatClient,
    private val chatModels: WorkspaceChatModels,
    private val agents: AgentRepository,
    private val briefing: AgentBriefing,
    /** Lazily: the conversation reaches most of the application. */
    @param:Lazy private val conversation: AgentConversation,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** Throws unless [answerer] may answer in [workspaceId]. */
    fun requireUsable(workspaceId: Long, answerer: FeedAnswerer) {
        val usable = when (answerer.kind) {
            FeedAnswerer.MODEL -> chatModels.usable(workspaceId, answerer.id) != null
            else -> agents.findByIdOrNull(answerer.id)?.let { it.workspaceId == workspaceId && it.enabled && it.modelId != null } == true
        }
        if (!usable) throw FeedSummaryAnswererInvalidException(answerer.key)
    }

    /** One article's summary. */
    fun article(workspaceId: Long, answerer: FeedAnswerer, language: String, depth: FeedSummaryDepth, title: String, text: String): String {
        if (text.isBlank()) throw FeedSummaryNothingException()
        val most = tuning[Tunable.FEED_SUMMARY_CHARACTERS]
        val body = if (text.length > most) text.take(most) + "\n\n[cut here]" else text
        return ask(
            workspaceId, answerer,
            "Summarize the article that follows in ${languageName(language)}, ${depth.article}. " +
                if (depth.spoken) "Write what is to be said only, with no preamble." else "Write the summary only, in Markdown, with no preamble.",
            "Title: $title\n\n$body",
        )
    }

    /** What the listed items, taken together, are about: the sparkle at the top of the list. */
    fun digest(workspaceId: Long, answerer: FeedAnswerer, language: String, depth: FeedSummaryDepth, lines: List<String>): String {
        if (lines.isEmpty()) throw FeedSummaryNothingException()
        val most = tuning[Tunable.FEED_SUMMARY_CHARACTERS]
        val body = buildString {
            for (line in lines) {
                if (length + line.length > most) break
                append("- ").append(line).append('\n')
            }
        }
        return ask(
            workspaceId, answerer,
            "Below is a list of news items, one per line: source, title and a line of each. Write in " +
                "${languageName(language)} what they are about, ${depth.digest}. " +
                if (depth.spoken) "What is to be said only, no preamble." else "Markdown, no preamble.",
            body,
        )
    }

    private fun ask(workspaceId: Long, answerer: FeedAnswerer, instruction: String, text: String): String {
        requireUsable(workspaceId, answerer)
        val completion = when (answerer.kind) {
            FeedAnswerer.MODEL -> models.complete(answerer.id, listOf(ChatTurn("system", instruction), ChatTurn("user", text)))
            else -> {
                val agent = agents.findByIdOrNull(answerer.id) ?: throw FeedSummaryAnswererInvalidException(answerer.key)
                val turns = buildList {
                    briefing.of(agent)?.let { add(ChatTurn("system", it)) }
                    add(ChatTurn("user", "$instruction\n\n$text"))
                }
                conversation.answer(requireNotNull(agent.modelId), agent, turns, into = null, gated = false, readOnly = true)
            }
        }
        return when (completion) {
            is ChatCompletion.Answered -> completion.content.trim().ifEmpty { throw FeedSummaryFailedException("the answer was empty") }
            is ChatCompletion.Failed -> throw FeedSummaryFailedException(completion.reason)
            is ChatCompletion.CalledTools -> throw FeedSummaryFailedException("it asked for tools instead of answering")
        }
    }

    private fun languageName(language: String) = if (language == "pl") "Polish" else "English"
}
