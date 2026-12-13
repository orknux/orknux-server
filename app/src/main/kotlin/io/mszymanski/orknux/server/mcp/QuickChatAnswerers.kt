package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentConversation
import io.mszymanski.orknux.server.feed.FeedAnswerer
import io.mszymanski.orknux.server.feed.FeedSummaries
import io.mszymanski.orknux.server.feed.FeedSummaryAnswererInvalidException
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/** The panel named a model or an agent that is not this workspace's to answer with, or something that is neither. */
class QuickChatAnswererInvalidException(val answeredBy: String) :
    RuntimeException("Choose a chat model or an agent of this workspace to answer; \"$answeredBy\" is not one"), Refusal {
    override val arguments get() = mapOf("answeredBy" to answeredBy)
}

/**
 * Who answers a quick chat question, as the panel chose it.
 *
 * Absent is the workspace's quick chat model, which is what every panel older
 * than the choice sends and what the workspace's setting decides. The rest are
 * written the way a feed summary's answerer is - `model:<id>`, `agent:<id>` -
 * and `CLAUDE_CODE` for the person's own Claude Code.
 */
sealed interface QuickChatAnswerer {
    /** What is kept on the question's row: null for the workspace's model. */
    val key: String?

    data object WorkspaceModel : QuickChatAnswerer {
        override val key: String? = null
    }

    data class Model(val id: Long) : QuickChatAnswerer {
        override val key: String get() = "${FeedAnswerer.MODEL}:$id"
    }

    data class Asked(val agent: Agent) : QuickChatAnswerer {
        override val key: String get() = "${FeedAnswerer.AGENT}:${agent.id}"
    }

    data object ClaudeCode : QuickChatAnswerer {
        override val key: String = ANSWERED_BY_CLAUDE_CODE
    }
}

/**
 * Reads the panel's choice of answerer, and answers as an agent where that is
 * the choice.
 *
 * The rule for which models and agents may answer is the feed summary's - a
 * chat model the workspace may use, an agent of its own that is switched on
 * and has a model - and is asked of [FeedSummaries] rather than written a
 * second time, so the two pickers cannot come to offer different things.
 */
@Component
class QuickChatAnswerers(
    private val summaries: FeedSummaries,
    private val agents: AgentRepository,
    private val briefing: AgentBriefing,
    /** Lazily: the conversation reaches most of the application. */
    @param:Lazy private val conversation: AgentConversation,
    private val sessions: LlmSessionRecorder,
    private val quickChat: QuickChat,
    private val quickChatModels: QuickChatModels,
    /** What the page has open, read in the workspace and said to the agent. */
    private val subjects: PageSubjects,
) {

    /**
     * Whether the panel may be asked at all with [answerer]: a model or an
     * agent only where the workspace offers Ask AI on its models. A workspace
     * set to None has taken that away, whichever of them is named.
     */
    fun offered(workspace: Workspace, answerer: QuickChatAnswerer): Boolean =
        answerer == QuickChatAnswerer.ClaudeCode || quickChatModels.of(workspace) != null

    /**
     * The question answered by [answerer], which is anything but My Claude
     * Code - that is a person's conversation and goes its own way.
     */
    fun answer(workspace: Workspace, answerer: QuickChatAnswerer, page: PageContext?, said: List<ChatTurn>, asker: String): QuickChat.Answer {
        val workspaceId = requireNotNull(workspace.id)
        val mayWrite = workspace.quickChatMayWrite
        return when (answerer) {
            is QuickChatAnswerer.Asked ->
                answerAs(answerer.agent, workspaceId, mayWrite, page, subjects.describe(page?.subject, workspaceId, asker), said, asker)
            is QuickChatAnswerer.Model -> quickChat.answer(answerer.id, workspaceId, mayWrite, page, said, asker)
            QuickChatAnswerer.WorkspaceModel -> quickChatModels.of(workspace)
                ?.let { quickChat.answer(it, workspaceId, mayWrite, page, said, asker) }
                ?: QuickChat.Answer(ChatCompletion.Failed(NO_MODEL))
            QuickChatAnswerer.ClaudeCode -> error("My Claude Code is not answered here")
        }
    }

    /**
     * The answerer [answeredBy] names in [workspace].
     *
     * @throws QuickChatAnswererInvalidException where it names something that
     *   is not this workspace's to answer with - a model or an agent of another
     *   workspace, an agent switched off, or a word that is neither.
     */
    fun resolve(workspace: Workspace, answeredBy: String?): QuickChatAnswerer {
        val said = answeredBy?.trim()?.takeIf { it.isNotEmpty() } ?: return QuickChatAnswerer.WorkspaceModel
        if (said == ANSWERED_BY_CLAUDE_CODE) return QuickChatAnswerer.ClaudeCode
        val chosen = FeedAnswerer.parse(said) ?: throw QuickChatAnswererInvalidException(said)
        try {
            summaries.requireUsable(requireNotNull(workspace.id), chosen)
        } catch (_: FeedSummaryAnswererInvalidException) {
            throw QuickChatAnswererInvalidException(said)
        }
        return when (chosen.kind) {
            FeedAnswerer.MODEL -> QuickChatAnswerer.Model(chosen.id)
            else -> QuickChatAnswerer.Asked(agents.findByIdOrNull(chosen.id) ?: throw QuickChatAnswererInvalidException(said))
        }
    }

    /**
     * The panel's question answered by [agent], as itself: its own
     * instructions, its own model and its own tools, with where the person is
     * said after them as the workspace's model is told it.
     *
     * The workspace's switch still decides whether anything may be changed
     * from the panel: where it is off the round is read-only, so an agent
     * that holds tools that change things can look something up and cannot
     * act. Each question is a session of its own under the person's quick
     * chat session, so what the agent did is written down as every other
     * round of the panel is, and a page that has moved on since is told
     * afresh rather than read out of a frame made for the last one.
     */
    fun answerAs(
        agent: Agent,
        workspaceId: Long,
        mayWrite: Boolean,
        page: PageContext?,
        subject: String?,
        said: List<ChatTurn>,
        asker: String,
    ): QuickChat.Answer {
        val modelId = agent.modelId ?: return QuickChat.Answer(ChatCompletion.Failed("${agent.name} has no model to answer with."))
        val question = said.lastOrNull { it.role == "user" }?.content.orEmpty()
        val into = runCatching {
            sessions.openUnder(
                sessions.open(workspaceId, QuickChat.SESSION_PREFIX, asker),
                "${agent.name}: ${question.lineSequence().firstOrNull().orEmpty()}".take(80),
            )
        }.onFailure { log.warn("Quick chat could not open a session for {} with {}", asker, agent.name, it) }.getOrNull()
        into?.let { sessions.userSaid(it, asker, question) }

        val system = listOfNotNull(
            briefing.of(agent, session = into),
            "You are answering in the quick chat panel inside orknux, beside whatever the person has open. " +
                "Answer briefly unless asked for more. " +
                if (mayWrite) {
                    "You may change things where your tools allow it; say what you did."
                } else {
                    "Here you may only look things up: nothing that changes anything will run."
                },
            QuickChat.pageParagraph(page, subject),
        ).joinToString("\n\n")
        val turns = listOf(ChatTurn("system", system)) + QuickChat.placed(said, page)
        val completion = conversation.answer(modelId, agent, turns, into = into, readOnly = !mayWrite)
        return QuickChat.Answer(completion)
    }

    companion object {
        const val NO_MODEL = "This workspace has no quick chat model."

        private val log = LoggerFactory.getLogger(QuickChatAnswerers::class.java)
    }
}
