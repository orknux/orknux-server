package io.mszymanski.orknux.server.design

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.mcp.DocumentTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The lines a person selected in the document, sent with their turn of the
 * editor's chat: the model is told they are what "these" means, which blocks
 * hold them - found again where the document changed since - and to change
 * only those; and what it writes there is what the document holds.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class DocumentSelectionChatTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val documents: DesignDocumentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "document-selection-${System.nanoTime()}")).id)
        received.clear()
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    private fun paragraph(text: String) = mapOf("type" to "paragraph", "content" to listOf(mapOf("type" to "text", "text" to text)))

    /** A heading over four paragraphs: block 0 is the heading, Alpha to Delta are blocks 1 to 4. */
    private fun brief(): Long {
        val doc = mapOf(
            "type" to "doc",
            "content" to listOf(
                mapOf("type" to "heading", "attrs" to mapOf("level" to 1), "content" to listOf(mapOf("type" to "text", "text" to "Plan"))),
                paragraph("Alpha"), paragraph("Bravo"), paragraph("Charlie"), paragraph("Delta"),
            ),
        )
        return graphQlTester.document(
            """mutation(${'$'}w: ID!, ${'$'}d: String) { createDocument(workspaceId: ${'$'}w, name: "Brief", content: ${'$'}d) { id } }""",
        ).variable("w", workspaceId).variable("d", mapper.writeValueAsString(doc))
            .execute().path("createDocument.id").entity(Long::class.java).get()
    }

    private fun markdownOf(id: Long): String = DocumentMarkdown(mapper).write(mapper.readTree(documents.findById(id).get().content))

    private fun selection(text: String, blocks: List<String>, first: Int?, last: Int?, section: String? = null) = buildMap {
        put("text", text)
        put("content", mapper.writeValueAsString(blocks.map { paragraph(it) }))
        first?.let { put("firstBlock", it) }
        last?.let { put("lastBlock", it) }
        section?.let { put("section", it) }
    }

    private fun ask(id: Long, modelId: Long, messages: List<Map<String, Any?>>, readOnly: Boolean = false) = graphQlTester.document(
        """mutation(${'$'}m: [DocumentChatTurnInput!]!) { askDocument(id: $id, modelId: $modelId, readOnly: $readOnly, messages: ${'$'}m) {
             answer changed } }""",
    ).variable("m", messages).execute()

    /** The system turn and the person's turns, as the model was sent them first. */
    private fun firstPrompt(): String {
        val sent = mapper.readTree(received.first()).path("messages")
        return (0 until sent.size()).joinToString("\n----\n") { sent.get(it).path("content").asText("") }
    }

    @Test
    fun `the model is told which lines are selected, where they are, and what it writes replaces only them`() {
        val id = brief()
        val modelId = model(
            serve { _ ->
                if (received.size == 1) {
                    val arguments = mapper.writeValueAsString(mapOf("document" to id.toString(), "from" to 2, "to" to 3, "markdown" to "| Name |\n| --- |\n| Bravo |\n| Charlie |"))
                    """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                       {"id":"call_1","type":"function","function":{"name":"${DocumentTools.WRITE}","arguments":${mapper.writeValueAsString(arguments)}}}
                     ]}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"Made the two lines a table."}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
                }
            },
        )
        ask(id, modelId, listOf(mapOf("role" to "user", "content" to "make these a table", "selection" to selection("Bravo\nCharlie", listOf("Bravo", "Charlie"), 2, 3))))
            .path("askDocument.answer").entity(String::class.java).isEqualTo("Made the two lines a table.")
            .path("askDocument.changed").entity(Boolean::class.java).isEqualTo(true)

        val prompt = firstPrompt()
        assertThat(prompt).contains(
            "make these a table\n\nThe person selected these lines of the document and is referring to them",
            "<selection>\nBravo\n\nCharlie\n</selection>",
            "They are in top-level blocks 2 to 3, as `${DocumentTools.READ}` numbers them, under the heading \"Plan\".",
            "rewrite blocks 2 to 3 with `${DocumentTools.WRITE}` (from 2 to 3)",
        ).doesNotContain("looked for again").doesNotContain("<blocks>")
        assertThat(markdownOf(id)).isEqualTo("# Plan\n\nAlpha\n\n| Name |\n| --- |\n| Bravo |\n| Charlie |\n\nDelta\n")
    }

    @Test
    fun `a selection the document moved away from is found again, a part of a block is shown whole, and one that is gone is said`() {
        val id = brief()
        val modelId = model(serve { """{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}""" })

        // Named as blocks 0 and 1 when it was selected; Charlie is block 3 now.
        ask(id, modelId, listOf(mapOf("role" to "user", "content" to "explain this", "selection" to selection("Charlie", listOf("Charlie"), 0, 1))), readOnly = true)
        assertThat(firstPrompt()).contains("They are in top-level block 3,", "so they were looked for again and found there.")
            .describedAs("a read-only turn is not told how to write").doesNotContain(DocumentTools.WRITE + "` (from")

        // Part of a paragraph: the model is shown the block it lives in, to keep the rest of it.
        received.clear()
        ask(id, modelId, listOf(mapOf("role" to "user", "content" to "capitalise this", "selection" to selection("rav", listOf("rav"), 2, 2))))
        assertThat(firstPrompt()).contains("<selection>\nrav\n</selection>", "top-level block 2,", "That block reads in full:\n<blocks>\nBravo\n</blocks>")

        // Words no longer there: the model is sent to look for them rather than at a block.
        received.clear()
        ask(id, modelId, listOf(mapOf("role" to "user", "content" to "shorten this", "selection" to selection("Zulu", listOf("Zulu"), 2, 2))))
        assertThat(firstPrompt()).contains("no longer in it as they were", DocumentTools.FIND).doesNotContain("They are in top-level")
    }

    @Test
    fun `an older turn's selection is quoted without a place, the newest one is placed`() {
        val id = brief()
        val modelId = model(serve { """{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{"prompt_tokens":1,"completion_tokens":1}}""" })
        ask(
            id, modelId,
            listOf(
                mapOf("role" to "user", "content" to "what is this?", "selection" to selection("Alpha", listOf("Alpha"), 1, 1, section = "Plan")),
                mapOf("role" to "assistant", "content" to "The first step."),
                mapOf("role" to "user", "content" to "and this?", "selection" to selection("Delta", listOf("Delta"), 4, 4)),
            ),
            readOnly = true,
        )
        val prompt = firstPrompt()
        assertThat(prompt).contains("<selection>\nAlpha\n</selection>\nThey were under the heading \"Plan\".")
        assertThat(prompt).contains("<selection>\nDelta\n</selection>\nThey are in top-level block 4,")
        assertThat(prompt).doesNotContain("top-level block 1,")
    }

    /** Cells selected down a column are not one run of the table's words; each is in it, so the table is where they are. */
    @Test
    fun `cells selected down a column are placed in their table`() {
        fun cell(text: String) = mapOf("type" to "tableCell", "content" to listOf(paragraph(text)))
        fun row(vararg cells: String) = mapOf("type" to "tableRow", "content" to cells.map { cell(it) })
        val tree = mapper.valueToTree<tools.jackson.databind.JsonNode>(
            mapOf("type" to "doc", "content" to listOf(paragraph("Intro"), mapOf("type" to "table", "content" to listOf(row("a1", "b1"), row("a2", "b2"))))),
        )
        val column = mapper.writeValueAsString(listOf(mapOf("type" to "table", "content" to listOf(row("a1"), row("a2")))))
        val selections = DocumentSelections(mapper, 10_000)
        val selected = DocumentSelectionInput(text = "a1\na2", content = column, firstBlock = 1, lastBlock = 1)
        assertThat(selections.place(selected, tree)).isEqualTo(SelectionPlace.At(1, 1, moved = false))
        assertThat(selections.quoted(selected)).contains("| a1 |").contains("| a2 |")
    }

    private fun serve(answer: (String) -> String): String {
        val started = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        started.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val bytes = answer(body).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        started.start()
        server = started
        return "http://${started.address.hostString}:${started.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub ${System.nanoTime()}", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }
}
