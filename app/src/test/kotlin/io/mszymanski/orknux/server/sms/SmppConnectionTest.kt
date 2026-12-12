package io.mszymanski.orknux.server.sms

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.jsmpp.bean.OptionalParameter
import org.jsmpp.bean.SubmitSm
import org.jsmpp.session.SMPPServerSession
import org.jsmpp.session.SMPPServerSessionListener
import org.jsmpp.session.ServerMessageReceiverListener
import org.jsmpp.session.SubmitSmResult
import org.jsmpp.util.MessageId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A connection of type SMPP: Test Connection binds to the gateway, and an
 * agent granted it texts a phone with sms_send. Against a gateway run here with
 * jSMPP's own server side, which takes one password and refuses any other.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SmppConnectionTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val tools: AgentTools,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private lateinit var gateway: SMPPServerSessionListener
    private var port = 0
    private val received = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile private var serving = true

    @BeforeEach
    fun start() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "sms-${System.nanoTime()}")).id)
        // A free port, asked of the system: the listener given 0 binds one but says 0.
        port = java.net.ServerSocket(0).use { it.localPort }
        gateway = SMPPServerSessionListener(port)
        Thread {
            while (serving) {
                val session = runCatching { gateway.accept() }.getOrNull() ?: break
                Thread { serve(session) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    @AfterEach
    fun stop() {
        serving = false
        runCatching { gateway.close() }
    }

    private fun serve(session: SMPPServerSession) {
        session.setMessageReceiverListener(
            java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerMessageReceiverListener::class.java)) { _, method, args ->
                if (method.name != "onAcceptSubmitSm") throw UnsupportedOperationException(method.name)
                val sm = args[0] as SubmitSm
                val payload = sm.getOptionalParameter(OptionalParameter.Message_payload::class.java)?.value
                val bytes = if (sm.shortMessage.isEmpty() && payload != null) payload else sm.shortMessage
                val text = if (sm.dataCoding.toInt() == 8) String(bytes, StandardCharsets.UTF_16BE) else String(bytes, StandardCharsets.US_ASCII)
                received += sm.destAddress to text
                SubmitSmResult(MessageId("id${received.size}"), emptyArray())
            } as ServerMessageReceiverListener,
        )
        val bind = runCatching { session.waitForBind(5000) }.getOrNull() ?: return
        if (bind.password == "s3cret") bind.accept(bind.systemId) else bind.reject(0x0E)
    }

    private fun connection(password: String): Long =
        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Gateway ${System.nanoTime()}",
                 type: SMPP, url: "127.0.0.1", smtpPort: $port, smtpUsername: "orknux", smtpFrom: "+48500100200",
                 smtpSecurity: NONE, secret: "$password" }) { id } }""",
        ).execute().errors().verify().path("createWorkspaceConnection.id").entity(Long::class.java).get()

    private fun tested(id: Long): String =
        graphQlTester.document("""mutation { testWorkspaceConnection(id: $id) { status lastCheckMessage } }""")
            .execute().errors().verify().path("testWorkspaceConnection.status").entity(String::class.java).get()

    @Test
    fun `Test Connection binds to the gateway, and a wrong password says it failed`() {
        assertThat(tested(connection("s3cret"))).isEqualTo("CONNECTED")
        assertThat(tested(connection("wrong"))).isEqualTo("FAILED")
    }

    @Test
    fun `an agent granted the connection texts a phone, in Latin or not, short or long, and it is audited`() {
        val id = connection("s3cret")
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "Texter", type = AgentType.LLM).also { it.connections.add(id) })
        assertThat(tools.offeringFor(agent, null, null).let { it.core + it.searchable }.map { it.name }).contains(SmsTools.SEND)

        fun send(to: String, text: String) = mapper.readTree(
            tools.run(agent, ToolCall("call", SmsTools.SEND, mapper.writeValueAsString(mapOf("to" to to, "text" to text))), null),
        )
        assertThat(send("+48 600 123 456", "The build is green.").path("sent").asBoolean()).isTrue()
        assertThat(send("+48600123456", "Zażółć gęślą jaźń").path("sent").asBoolean()).isTrue()
        val long = "x".repeat(400)
        assertThat(send("+48600123456", long).path("sent").asBoolean()).isTrue()

        assertThat(received.map { it.first }.toSet()).containsExactly("48600123456")
        assertThat(received.map { it.second }).containsExactly("The build is green.", "Zażółć gęślą jaźń", long)
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message })
            .anyMatch { it.startsWith("Text message sent to 48600123456 through Gateway") && it.endsWith("by agent Texter") }
        assertThat(send("not a number", "Hi").path("error").stringValue()).contains("country code")
    }

    @Test
    fun `an agent granted no SMS connection is offered no sms_send`() {
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "Quiet", type = AgentType.LLM))
        assertThat(tools.offeringFor(agent, null, null).let { it.core + it.searchable }.map { it.name }).doesNotContain(SmsTools.SEND)
    }
}
