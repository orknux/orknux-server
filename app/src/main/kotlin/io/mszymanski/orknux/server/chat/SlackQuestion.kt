package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.SlackChoice
import io.mszymanski.orknux.connector.connection.SlackListener
import io.mszymanski.orknux.server.interaction.InteractionOptions
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory

/**
 * An agent's question in a Slack thread: the buttons it is posted as, and a
 * press on one answering it.
 *
 * The same request a chat's card answers ([Interactions]), so what the agent is
 * told and how it is woken are the chat's: the answer goes into the session's
 * inbox, and a run's session is woken by it the way a watcher's is, its answer
 * posted to the thread. A question that takes several answers is drawn as
 * boxes to tick and a Submit, since a press on one button is one answer.
 *
 * Slack has to send the press: the app needs Interactivity switched on (with
 * Socket Mode there is no request URL to give), or the buttons do nothing.
 */
@Component
class SlackQuestion(
    /** Who a Slack user is here, and whether they administer a workspace: a grant is theirs to give or not. */
    private val links: io.mszymanski.orknux.server.slack.SlackLinks,
    private val personalAccess: io.mszymanski.orknux.server.personal.PersonalAccess,
    /** Who wrote the message a conversation answers: whether to ask an administrator is theirs to say. */
    private val slackRequesters: io.mszymanski.orknux.server.device.SessionSlackRequesterRepository,
    private val requests: InteractionRequestRepository,
    private val interactions: Interactions,
    private val outgoing: OutgoingMessages,
    private val audit: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** A press on one of our question's buttons: the request answered, and the buttons replaced by what was chosen. */
    @EventListener
    fun pressed(choice: SlackChoice) {
        val (requestId, _) = parse(choice.actionId) ?: return
        val request = requests.findByIdOrNull(requestId) ?: return
        /*
         * A grant request gives an agent tools for good, so it is answered only
         * by somebody who administers the workspace - known here by the Slack
         * account they linked - and is recorded as them. Anybody else's press
         * changes nothing and is told so.
         */
        /*
         * Whether to ask an administrator is the asker's to say, not anybody's
         * in the channel: only the Slack user whose message the conversation
         * answers may press it.
         */
        if (request.kind == GrantRequestTools.ESCALATE_KIND) {
            val asker = slackRequesters.findByIdOrNull(request.llmSessionId)?.slackUserId
            if (asker == null || asker != choice.userId) {
                choice.channel?.let { channel ->
                    outgoing.send(choice.connectionId, channel, "Only <@${asker ?: "the person who asked"}> can answer this.", choice.messageTs, request.workspaceId)
                }
                return
            }
        }
        val granter = if (request.kind == GrantRequestTools.KIND) {
            val linked = choice.userId?.let { links.userFor(null, it) }
            if (linked == null || !personalAccess.administers(linked, request.workspaceId)) {
                choice.channel?.let { channel ->
                    outgoing.send(
                        choice.connectionId, channel,
                        "Only somebody who administers this workspace in Orknux, with their Slack account linked, can answer this.",
                        choice.messageTs, request.workspaceId,
                    )
                }
                return
            }
            linked
        } else {
            null
        }
        val by = granter ?: choice.userName?.let { "@$it" } ?: choice.userId?.let { "<@$it>" } ?: "Someone in Slack"
        val labels = InteractionOptions.decode(request.options).associate { it.id to it.label }
        val said = if (request.chosen != null) {
            "Already answered by ${request.chosenBy}: " + request.chosen!!.split(",").joinToString(", ") { labels[it] ?: it }
        } else if (choice.chosen.isEmpty()) {
            return
        } else {
            try {
                // A grant is recorded as the administrator who gave it: as them for this one answer, and nothing else.
                if (granter != null) asPerson(granter) { interactions.answer(request, choice.chosen, null, by) }
                else interactions.answer(request, choice.chosen, null, by)
                audit.recordAutomated(
                    request.workspaceId,
                    WorkspaceAuditCategory.AGENT,
                    "Request ${request.id} from ${request.askedBy ?: "an agent"} answered in Slack: " +
                        choice.chosen.joinToString(", ") { labels[it] ?: it },
                    by,
                )
                "$by chose: " + choice.chosen.joinToString(", ") { labels[it] ?: it }
            } catch (refused: RuntimeException) {
                log.info("A Slack answer to request {} was refused: {}", request.id, refused.message)
                return
            }
        }
        val channel = choice.channel ?: return
        val ts = choice.messageTs ?: return
        outgoing.update(choice.connectionId, channel, ts, "${request.question} - $said", answeredBlocks(request.question, said))
    }

    private fun <T> asPerson(username: String, work: () -> T): T {
        val before = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication =
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken(username, null, emptyList())
        try {
            return work()
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = before
        }
    }

    private fun answeredBlocks(question: String, said: String): String {
        val factory = JsonNodeFactory.instance
        val blocks = factory.arrayNode()
        blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", "*${escape(question)}*")
        blocks.addObject().put("type", "context").putArray("elements").addObject().put("type", "mrkdwn").put("text", escape(said))
        return mapper.writeValueAsString(blocks)
    }

    companion object {
        /** What a question's action ids start with after the listener's own prefix. */
        private const val QUESTION = "q:"

        /** The action id of one option's button, or of a several-answer question's Submit. */
        fun actionId(requestId: Long, option: String): String = SlackListener.CHOICE_PREFIX + QUESTION + requestId + ":" + option

        /** The request and the option an action id names, or null where it is not a question's. */
        fun parse(actionId: String): Pair<Long, String>? {
            val rest = actionId.removePrefix(SlackListener.CHOICE_PREFIX).takeIf { it != actionId && it.startsWith(QUESTION) }
                ?.removePrefix(QUESTION) ?: return null
            val id = rest.substringBefore(':').toLongOrNull() ?: return null
            return id to rest.substringAfter(':', "")
        }

        /**
         * The question as Block Kit: the question, each option's line of
         * meaning, and a button per option - or, where several may be chosen,
         * boxes to tick and a Submit. Option ids are the request's own.
         */
        fun blocks(requestId: Long, question: String, options: List<Pair<String, String?>>, multiple: Boolean): String {
            val factory = JsonNodeFactory.instance
            val blocks = factory.arrayNode()
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", "*${escape(question)}*")
            if (multiple) {
                val input = blocks.addObject().put("type", "actions").put("block_id", "orknux-q-$requestId")
                val elements = input.putArray("elements")
                val boxes = elements.addObject().put("type", "checkboxes").put("action_id", SlackListener.CHOICE_PREFIX + "tick:$requestId")
                val list = boxes.putArray("options")
                options.forEachIndexed { at, (label, description) ->
                    val one = list.addObject()
                    one.putObject("text").put("type", "plain_text").put("text", label.take(75))
                    description?.let { one.putObject("description").put("type", "plain_text").put("text", it.take(75)) }
                    one.put("value", (at + 1).toString())
                }
                val submit = elements.addObject().put("type", "button").put("action_id", actionId(requestId, SlackListener.SUBMIT_VALUE))
                    .put("value", SlackListener.SUBMIT_VALUE).put("style", "primary")
                submit.putObject("text").put("type", "plain_text").put("text", "Submit")
            } else {
                val described = options.mapNotNull { (label, description) -> description?.let { "*${escape(label)}* - ${escape(it)}" } }
                if (described.isNotEmpty()) {
                    blocks.addObject().put("type", "context").putArray("elements").addObject()
                        .put("type", "mrkdwn").put("text", described.joinToString("\n"))
                }
                val elements = blocks.addObject().put("type", "actions").put("block_id", "orknux-q-$requestId").putArray("elements")
                options.forEachIndexed { at, (label, _) ->
                    val id = (at + 1).toString()
                    val button = elements.addObject().put("type", "button").put("action_id", actionId(requestId, id)).put("value", id)
                    button.putObject("text").put("type", "plain_text").put("text", label.take(75))
                }
            }
            return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(blocks)
        }

        /**
         * A request whose answers are named - a grant request's accept and
         * refuse - as a button each, carrying the request's own option ids,
         * with [details] listed above them.
         */
        fun namedBlocks(requestId: Long, question: String, details: List<String>, options: List<Triple<String, String, String?>>): String {
            val factory = JsonNodeFactory.instance
            val blocks = factory.arrayNode()
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", "*${escape(question)}*")
            if (details.isNotEmpty()) {
                blocks.addObject().put("type", "context").putArray("elements").addObject()
                    .put("type", "mrkdwn").put("text", details.joinToString("\n") { escape(it) }.take(2900))
            }
            val elements = blocks.addObject().put("type", "actions").put("block_id", "orknux-q-$requestId").putArray("elements")
            options.forEach { (id, label, style) ->
                val button = elements.addObject().put("type", "button").put("action_id", actionId(requestId, id)).put("value", id)
                style?.let { button.put("style", it) }
                button.putObject("text").put("type", "plain_text").put("text", label.take(75))
            }
            return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(blocks)
        }

        /** What Slack's mrkdwn would read as markup in somebody's words. */
        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
