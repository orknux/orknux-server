package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * ask_person: the agent's question drawn with its options and their lines,
 * answered with one, several, or the person's own words, and the answer told
 * back to the agent.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class QuestionToolsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val agents: AgentRepository,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val published: org.springframework.context.ApplicationEventPublisher,
) {

    private var workspaceId = 0L
    private var conversation = 0L
    private lateinit var agent: Agent

    private val options = listOf(
        mapOf("label" to "Workflows", "description" to "Which workflows call which"),
        mapOf("label" to "Issues", "description" to "Depends-on links between issues"),
        mapOf("label" to "Libraries"),
    )

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "questions-${System.nanoTime()}")).id)
        // The quick chat: one of the two places a person can press the card.
        conversation = recorder.open(workspaceId, io.mszymanski.orknux.server.mcp.QuickChat.SESSION_PREFIX, "help")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
    }

    @AfterEach
    fun clean() {
        requests.deleteAll()
        inbox.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun ask(arguments: Map<String, Any?>): JsonNode =
        mapper.readTree(
            tools.run(agents.findByIdOrNull(agent.id!!)!!, ToolCall("call", QuestionTools.ASK, mapper.writeValueAsString(arguments)), conversation),
        )

    private fun told(): List<String> = inbox.findAll().filter { it.sessionId == conversation }.map { it.body }

    private fun open() = requests.findAll().single { it.chosen == null }.id

    /** A Slack thread's run asked and waited on an answer nobody could give (session 879): only a chat asks. */
    @Test
    fun `outside a chat the question is neither offered nor asked`() {
        val thread = recorder.open(workspaceId, "slack_", "1792930724.079399")
        val held = agents.findByIdOrNull(agent.id!!)!!
        assertThat(tools.offeringFor(held, null, thread).let { it.core + it.searchable }.map { it.name }).doesNotContain(QuestionTools.ASK)
        val answer = mapper.readTree(
            tools.run(held, ToolCall("call", QuestionTools.ASK, mapper.writeValueAsString(mapOf("question" to "Which?", "options" to options))), thread),
        )
        assertThat(answer.path("error").stringValue()).contains("it is not a chat").contains("Ask in your reply")
        assertThat(requests.findAll()).isEmpty()
    }

    /**
     * In a Slack thread the question is buttons: a press arrives from the
     * socket as a SlackChoice, and answers the request exactly as the chat's
     * card does - the agent told by the option's label, through the inbox
     * that wakes the thread's run. A second press finds it answered.
     */
    @Test
    fun `a button pressed in Slack answers the question as the card does`() {
        ask(mapOf("question" to "Which map?", "options" to options))
        val id = requireNotNull(open())

        val choice = { option: String, user: String ->
            io.mszymanski.orknux.connector.connection.SlackChoice(
                connectionId = 1, workspaceId = workspaceId, actionId = SlackQuestion.actionId(id, option),
                chosen = listOf(option), userId = "U1", userName = user, channel = null, messageTs = null,
            )
        }
        published.publishEvent(choice("2", "ana"))

        val answered = requests.findByIdOrNull(id)!!
        assertThat(answered.chosen).isEqualTo("2")
        assertThat(answered.chosenBy).isEqualTo("@ana")
        assertThat(told().single()).contains("@ana answered your question \"Which map?\"").contains("\"Issues\"")

        published.publishEvent(choice("1", "bo"))
        assertThat(requests.findByIdOrNull(id)!!.chosen).isEqualTo("2")
        assertThat(told()).hasSize(1)
    }

    @Test
    fun `the Slack question is a button per option, or boxes and a Submit where several may be chosen`() {
        val one = mapper.readTree(SlackQuestion.blocks(7, "Which?", listOf("A" to "first", "B" to null), multiple = false))
        val buttons = one.values().last().path("elements").values()
        assertThat(buttons.map { it.path("text").path("text").stringValue() }).containsExactly("A", "B")
        assertThat(buttons.map { SlackQuestion.parse(it.path("action_id").stringValue()) }).containsExactly(7L to "1", 7L to "2")

        val several = mapper.readTree(SlackQuestion.blocks(8, "Which?", listOf("A" to null, "B" to null), multiple = true))
        val elements = several.values().last().path("elements").values()
        assertThat(elements.map { it.path("type").stringValue() }).containsExactly("checkboxes", "button")
        assertThat(SlackQuestion.parse(elements.last().path("action_id").stringValue())).isEqualTo(8L to "submit")
        assertThat(SlackQuestion.parse("orknux:tick:8")).isNull()
        assertThat(SlackQuestion.parse("somebody_else")).isNull()
    }

    @Test
    fun `the question is drawn with each option and what it means`() {
        assertThat(tools.specsFor(agents.findByIdOrNull(agent.id!!)!!).map { it.name }).contains(QuestionTools.ASK)
        assertThat(ask(mapOf("question" to "Which graph?", "options" to options)).path("status").stringValue()).isEqualTo("pending")

        graphQlTester.document(
            "{ sessionRequests(sessionId: $conversation) { kind question askedBy multiple allowsText options { id label description } } }",
        ).execute()
            .path("sessionRequests[0].kind").entity(String::class.java).isEqualTo(QuestionTools.KIND)
            .path("sessionRequests[0].question").entity(String::class.java).isEqualTo("Which graph?")
            .path("sessionRequests[0].askedBy").entity(String::class.java).isEqualTo("Helper")
            .path("sessionRequests[0].multiple").entity(Boolean::class.java).isEqualTo(false)
            .path("sessionRequests[0].allowsText").entity(Boolean::class.java).isEqualTo(true)
            .path("sessionRequests[0].options[*].label").entityList(String::class.java).containsExactly("Workflows", "Issues", "Libraries")
            .path("sessionRequests[0].options[0].description").entity(String::class.java).isEqualTo("Which workflows call which")
    }

    @Test
    fun `one option chosen is told to the agent by its label`() {
        ask(mapOf("question" to "Which graph?", "options" to options))
        graphQlTester.document("mutation { answerRequest(id: ${open()}, option: \"2\") { chosen outcome } }").execute()
            .path("answerRequest.chosen").entity(String::class.java).isEqualTo("2")
            .path("answerRequest.outcome").entity(String::class.java).isEqualTo("Issues")
        assertThat(told().single()).isEqualTo("alice answered your question \"Which graph?\": \"Issues\".")
    }

    @Test
    fun `several where it allows them, and the person's own words`() {
        ask(mapOf("question" to "Which to include?", "options" to options, "multiple" to true))
        graphQlTester.document(
            "mutation { answerRequest(id: ${open()}, options: [\"1\", \"3\"], text: \"and plugins\") { chosen text } }",
        ).execute()
            .path("answerRequest.chosen").entity(String::class.java).isEqualTo("1,3")
            .path("answerRequest.text").entity(String::class.java).isEqualTo("and plugins")
        assertThat(told().single())
            .isEqualTo("alice answered your question \"Which to include?\": \"Workflows\", \"Libraries\", and wrote: \"and plugins\".")
    }

    @Test
    fun `words alone are an answer, two where one is asked for is not`() {
        ask(mapOf("question" to "Which graph?", "options" to options))
        val id = open()
        graphQlTester.document("mutation { answerRequest(id: $id, options: [\"1\", \"2\"]) { chosen } }").execute()
            .errors().satisfy { assertThat(it.single().message).isEqualTo("This request takes one option") }
        graphQlTester.document("mutation { answerRequest(id: $id) { chosen } }").execute()
            .errors().satisfy { assertThat(it.single().message).isEqualTo("Choose an option or write an answer") }

        graphQlTester.document("mutation { answerRequest(id: $id, text: \"a dependency matrix\") { chosen } }").execute()
            .path("answerRequest.chosen").entity(String::class.java).isEqualTo("own-words")
        assertThat(told().single()).isEqualTo("alice answered your question \"Which graph?\": in their own words: \"a dependency matrix\".")
    }

    @Test
    fun `a menu of one, or options as plain strings, are handled`() {
        assertThat(ask(mapOf("question" to "Sure?", "options" to listOf(mapOf("label" to "Yes")))).path("error").stringValue())
            .contains("between 2 and 8")
        // A model that sends the array as text, or labels without descriptions, is still understood.
        assertThat(ask(mapOf("question" to "Sure?", "options" to "[\"Yes\", \"No\"]")).path("status").stringValue()).isEqualTo("pending")
    }

    @Test
    fun `a request that takes no words refuses them`() {
        // The tool grant questions take one option and nothing else.
        val asked = requests.save(
            io.mszymanski.orknux.server.interaction.InteractionRequest(
                workspaceId = workspaceId, llmSessionId = conversation, kind = GrantRequestTools.KIND,
                question = "Give tools?", options = """[{"id":"accept","label":"Accept"},{"id":"refuse","label":"Refuse"}]""",
            ),
        )
        graphQlTester.document("mutation { answerRequest(id: ${asked.id}, option: \"refuse\", text: \"no\") { chosen } }").execute()
            .errors().satisfy { assertThat(it.single().message).isEqualTo("This request takes one of its options, not words") }
    }

    /**
     * Closed without an answer: none of the options an agent made up may fit,
     * and the person may not want to say so. The card says who closed it, and
     * the agent is told, so it stops waiting on a question nobody will answer.
     */
    @Test
    fun `a question can be dismissed, and the agent is told so`() {
        ask(mapOf("question" to "Which graph?", "options" to options))
        val id = open()
        graphQlTester.document("{ sessionRequests(sessionId: $conversation) { dismissible } }").execute()
            .path("sessionRequests[0].dismissible").entity(Boolean::class.java).isEqualTo(true)

        graphQlTester.document("mutation { dismissRequest(id: $id) { chosen chosenBy outcome } }").execute()
            .path("dismissRequest.chosen").entity(String::class.java).isEqualTo("dismissed")
            .path("dismissRequest.chosenBy").entity(String::class.java).isEqualTo("alice")
            .path("dismissRequest.outcome").entity(String::class.java).isEqualTo("Dismissed")
        assertThat(told().single()).startsWith("alice dismissed your question \"Which graph?\" without answering it.")
        assertThat(audit.findAll().map { it.message }).contains("Request $id from Helper dismissed")

        // Once only, and not after an answer.
        graphQlTester.document("mutation { dismissRequest(id: $id) { chosen } }").execute()
            .errors().satisfy { assertThat(it.single().message).isEqualTo("Request $id has already been answered") }
    }

    @Test
    fun `a request answered by its options cannot be dismissed`() {
        val asked = requests.save(
            io.mszymanski.orknux.server.interaction.InteractionRequest(
                workspaceId = workspaceId, llmSessionId = conversation, kind = GrantRequestTools.KIND,
                question = "Give tools?", options = """[{"id":"accept","label":"Accept"},{"id":"refuse","label":"Refuse"}]""",
            ),
        )
        graphQlTester.document("{ sessionRequests(sessionId: $conversation) { dismissible } }").execute()
            .path("sessionRequests[0].dismissible").entity(Boolean::class.java).isEqualTo(false)
        graphQlTester.document("mutation { dismissRequest(id: ${asked.id}) { chosen } }").execute()
            .errors().satisfy { assertThat(it.single().message).isEqualTo("This request is answered by one of its options") }
        assertThat(requests.findByIdOrNull(requireNotNull(asked.id))?.chosen).isNull()
    }
}
