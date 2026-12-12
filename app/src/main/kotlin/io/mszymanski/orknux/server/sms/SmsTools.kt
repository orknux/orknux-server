package io.mszymanski.orknux.server.sms

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.SmppMessages
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.ConnectionTools
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * `sms_send`: an agent sending a text message through an SMPP connection it
 * was granted - an SMS gateway or a carrier's SMSC.
 *
 * Granted by the connection, as the mail tools are by an IMAP one: an agent
 * holding no SMPP connection is offered nothing, and a call naming one it was
 * not granted is refused. A text costs money and reaches a person's phone, so
 * every one sent is written in the workspace's audit log, to the number and
 * from the agent.
 */
@Service
class SmsTools(
    private val grants: ConnectionTools,
    private val sms: SmppMessages,
    private val audit: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
) {

    fun held(agent: Agent): List<WorkspaceConnectionView> = grants.granted(agent).filter { it.type == ConnectionType.SMPP }

    fun offered(agent: Agent): Boolean = agent.connections.isNotEmpty() && held(agent).isNotEmpty()

    fun handles(name: String): Boolean = name == SEND

    fun specs(): List<ToolSpec> = SPECS

    fun run(agent: Agent, arguments: String): String {
        fun refuse(said: String) = mapper.writeValueAsString(mapOf("error" to said))
        val asked = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull() ?: return refuse("That is not valid JSON.")
        val mine = held(agent)
        if (mine.isEmpty()) return refuse("You hold no SMS connection; one is granted under Connections.")
        val named = asked.path(CONNECTION).asString("").trim().ifEmpty { null }
        val through = when {
            named != null -> mine.firstOrNull { it.id.toString() == named || it.name.equals(named, ignoreCase = true) }
                ?: return refuse("$named is not an SMS connection you were granted. You hold: ${mine.joinToString(", ") { it.name }}.")
            mine.size == 1 -> mine.single()
            else -> return refuse("You hold several SMS connections; say which in $CONNECTION: ${mine.joinToString(", ") { it.name }}.")
        }
        val to = asked.path(TO).asString("").trim().ifEmpty { null } ?: return refuse("Who to? Give $TO, a phone number with its country code.")
        val text = asked.path(TEXT).asString("").trim().ifEmpty { null } ?: return refuse("Write the $TEXT to send.")
        return when (val sent = sms.send(through.id, to, text, agent.workspaceId)) {
            is Delivery.Sent -> {
                audit.recordAutomated(
                    agent.workspaceId,
                    WorkspaceAuditCategory.INTEGRATION,
                    "Text message sent to ${sent.channel} through ${through.name} by agent ${agent.name}",
                    agent.name,
                )
                mapper.writeValueAsString(mapOf("sent" to true, "to" to sent.channel, "messageId" to sent.ts))
            }
            is Delivery.Refused -> refuse(sent.reason)
            is Delivery.NotPossible -> refuse(sent.reason)
        }
    }

    companion object {
        const val SEND = "sms_send"
        private const val CONNECTION = "connection"
        private const val TO = "to"
        private const val TEXT = "text"

        val SPECS = listOf(
            ToolSpec(
                name = SEND,
                description = "Sends a text message (SMS) to a phone, through an SMS connection you were granted. " +
                    "It reaches a person's phone at once and costs money: send it only where you were asked to " +
                    "text somebody, or a workflow says to. Up to 1000 characters; anything past 160 (70 with " +
                    "non-Latin letters or emoji) goes as several messages joined on the phone.",
                parameters = listOf(
                    ToolParameterSpec(TO, "The phone number, with its country code: +48600123456.", required = true),
                    ToolParameterSpec(TEXT, "What to say.", required = true),
                    ToolParameterSpec(CONNECTION, "Which SMS connection, by id or name. Leave it out when you hold one.", required = false),
                ),
                summary = "send a text message to a phone",
            ),
        )
    }
}
