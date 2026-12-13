package io.mszymanski.orknux.server.design

import io.mszymanski.orknux.server.mcp.DocumentTools
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.revision.ComponentRevisionKind
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.ZipInputStream

/**
 * A to-do list through every door a document has: the editor's save and its
 * read back, the search, the Markdown export and import, the PDF and the ODT,
 * a version's history, and the orknux_* tools an agent reads which items are
 * ticked through and ticks one with.
 *
 * Pinned on the tick itself, because that is what a door loses quietly: a box
 * kept as a box but forgotten as ticked reads as a list that was never done.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class DocumentTodoTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val documents: DesignDocumentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val revisions: ComponentRevisionRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val context: WebApplicationContext,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        audit.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "document-todo-${System.nanoTime()}")).id)
    }

    private fun create(name: String, content: String): Long = graphQlTester.document(
        """mutation(${'$'}w: ID!, ${'$'}n: String!, ${'$'}d: String) { createDocument(workspaceId: ${'$'}w, name: ${'$'}n, content: ${'$'}d) { id } }""",
    ).variable("w", workspaceId).variable("n", name).variable("d", content).execute().path("createDocument.id").entity(Long::class.java).get()

    private fun save(id: Long, content: String): JsonNode = mapper.readTree(
        graphQlTester.document("""mutation(${'$'}id: ID!, ${'$'}d: String!) { saveDocument(id: ${'$'}id, content: ${'$'}d) { content } }""")
            .variable("id", id).variable("d", content).execute().path("saveDocument.content").entity(String::class.java).get(),
    )

    private fun download(id: Long, format: String): MockHttpServletResponse =
        MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
            .perform(get("/api/documents/$id/export/$format")).andReturn().response

    private fun boxes(doc: JsonNode): List<Pair<String, Boolean>> {
        val found = mutableListOf<Pair<String, Boolean>>()
        fun walk(node: JsonNode) {
            if (node.path("type").asText() == "taskItem") {
                val first = node.path("content").get(0)
                found += DocumentContent(mapper).plainText(first) to node.path("attrs").path("checked").asBoolean()
            }
            val inner = node.path("content")
            for (at in 0 until inner.size()) walk(inner.get(at))
        }
        walk(doc)
        return found
    }

    @Test
    fun `a to-do list the editor saves comes back ticked as it was, and is found and exported with its ticks`() {
        val id = create("Plan for today", PLAN)
        assertThat(boxes(mapper.readTree(documents.findById(id).get().content)))
            .containsExactly("Buy milk" to true, "Call the plumber" to false, "Ask about the boiler" to false)
        // Ticking one is a save like any other, and is kept.
        val ticked = save(id, PLAN.replace("\"checked\":false,\"x\":1", "\"checked\":true"))
        assertThat(boxes(ticked)).containsExactly("Buy milk" to true, "Call the plumber" to true, "Ask about the boiler" to false)

        // The search reads the words of every item.
        graphQlTester.document("""{ searchDocuments(workspaceId: $workspaceId, text: "plumber") { document { name } snippet } }""").execute()
            .path("searchDocuments[0].document.name").entity(String::class.java).isEqualTo("Plan for today")
        assertThat(documents.findById(id).get().plainText).contains("Buy milk\nCall the plumber\nAsk about the boiler")

        // The version that save displaced, read as Markdown as GitHub writes a to-do list - and the export the same.
        val version = revisions.findAll().filter { it.workspaceId == workspaceId && it.kind == ComponentRevisionKind.DOCUMENT && it.componentId == id }.maxBy { it.id!! }
        graphQlTester.document("""{ componentRevision(id: ${version.id}) { readable } }""").execute()
            .path("componentRevision.readable").entity(String::class.java)
            .isEqualTo("Plan for today:\n\n- [x] Buy milk\n- [ ] Call the plumber\n  - [ ] Ask about the boiler\n")
        // A download signs the mock user out of this thread, so it comes after every GraphQL call.
        val md = download(id, "md").getContentAsString(Charsets.UTF_8)
        assertThat(md).isEqualTo("Plan for today:\n\n- [x] Buy milk\n- [x] Call the plumber\n  - [ ] Ask about the boiler\n")

        // On paper a box, with an x in it for a ticked item; in the ODT a ballot box for a bullet, ticked by an override.
        val page = DocumentHtml().page("Plan", ticked, DocumentPage(210.0, 297.0, 25.0))
        assertThat(page).contains("<ul class=\"todo\"><li class=\"done\"><span class=\"box\">x</span><p>Buy milk</p>", "<li><span class=\"box\"></span><p>Ask about the boiler</p>")
        Loader.loadPDF(download(id, "pdf").contentAsByteArray).use { pdf ->
            assertThat(PDFTextStripper().getText(pdf)).contains("Buy milk", "Call the plumber", "Ask about the boiler")
        }
        val odt = String(requireNotNull(unzip(download(id, "odt").contentAsByteArray)["content.xml"]), Charsets.UTF_8)
        assertThat(odt).contains("text:bullet-char=\"☐\"", "text:bullet-char=\"☑\"", "text:style-override=", "Call the plumber")
    }

    @Test
    fun `Markdown and HTML with boxes are imported as to-do lists, ticks and all`() {
        val id = create("Imported", DocumentAPITest.PARAGRAPH("x"))
        val file = "# Shopping\n\n- [ ] Bread\n- [X] Eggs\n- [ ]\n\n1. First\n2. Second\n".toByteArray()
        val answer = graphQlTester.document(
            """mutation(${'$'}id: ID!, ${'$'}name: String!, ${'$'}file: String!) {
                 importDocumentFile(id: ${'$'}id, filename: ${'$'}name, file: ${'$'}file) { content } }""",
        ).variable("id", id).variable("name", "list.md").variable("file", "data:text/markdown;base64," + Base64.getEncoder().encodeToString(file))
            .execute().path("importDocumentFile.content").entity(String::class.java).get()
        val doc = mapper.readTree(answer)
        assertThat((0 until doc.path("content").size()).map { doc.path("content").get(it).path("type").asText() })
            .containsExactly("heading", "taskList", "orderedList")
        assertThat(boxes(doc)).containsExactly("Bread" to false, "Eggs" to true, "" to false)

        // HTML as the editor copies a to-do list, and as GitHub draws one: a checkbox in each item.
        val html = "<ul data-type=\"taskList\"><li data-type=\"taskItem\" data-checked=\"true\"><label><input type=\"checkbox\" checked><span></span></label>" +
            "<div><p>Copied</p></div></li></ul><ul><li><input type=\"checkbox\" disabled> Open</li><li><input type=\"checkbox\" checked disabled> Shut</li></ul>" +
            "<ul><li>Plain</li></ul>"
        val fromHtml = mapper.readTree(
            graphQlTester.document(
                """mutation(${'$'}id: ID!, ${'$'}name: String!, ${'$'}file: String!) {
                     importDocumentFile(id: ${'$'}id, filename: ${'$'}name, file: ${'$'}file) { content } }""",
            ).variable("id", id).variable("name", "list.html").variable("file", "data:text/html;base64," + Base64.getEncoder().encodeToString(html.toByteArray()))
                .execute().path("importDocumentFile.content").entity(String::class.java).get(),
        )
        assertThat((0 until fromHtml.path("content").size()).map { fromHtml.path("content").get(it).path("type").asText() })
            .containsExactly("taskList", "taskList", "bulletList")
        assertThat(boxes(fromHtml)).containsExactly("Copied" to true, "Open" to false, "Shut" to true)
    }

    @Test
    fun `an agent reads which items are ticked, ticks one, and adds a list of its own`() {
        val id = create("Plan for today", PLAN)
        SecurityContextHolder.clearContext()
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Writer")
        fun call(name: String, arguments: String): JsonNode = mapper.readTree(tools.run(scope, name, arguments)).also {
            assertThat(it.has("error")).describedAs("$name: $it").isFalse()
        }
        assertThat(tools.specs(scope).first { it.name == DocumentTools.WRITE }.description).contains("- [ ]", "- [x]")

        val read = call(DocumentTools.READ, """{"document":"$id"}""")
        assertThat(read.path("markdown").stringValue()).contains("- [x] Buy milk\n- [ ] Call the plumber\n  - [ ] Ask about the boiler")
        assertThat(read.path("blocks").get(1).path("type").stringValue()).isEqualTo("taskList")
        assertThat(call(DocumentTools.FIND, """{"document":"$id","text":"plumber"}""").path("matches").get(0).path("block").asInt()).isEqualTo(1)

        call(DocumentTools.WRITE, """{"document":"$id","from":1,"to":1,"markdown":"- [x] Buy milk\n- [x] Call the plumber\n  - [ ] Ask about the boiler"}""")
        call(DocumentTools.APPEND, """{"document":"$id","heading":"Tomorrow","markdown":"- [ ] Post the letter"}""")
        assertThat(boxes(mapper.readTree(documents.findById(id).get().content))).containsExactly(
            "Buy milk" to true, "Call the plumber" to true, "Ask about the boiler" to false, "Post the letter" to false,
        )
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val out = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                out[entry.name] = zip.readBytes()
            }
        }
        return out
    }

    companion object {
        /** As the editor saves one: a ticked item, one not, and one nested under it. `x` marks the box the test ticks. */
        val PLAN = """{"type":"doc","content":[
            {"type":"paragraph","content":[{"type":"text","text":"Plan for today:"}]},
            {"type":"taskList","content":[
              {"type":"taskItem","attrs":{"checked":true},"content":[{"type":"paragraph","content":[{"type":"text","text":"Buy milk"}]}]},
              {"type":"taskItem","attrs":{"checked":false,"x":1},"content":[
                {"type":"paragraph","content":[{"type":"text","text":"Call the plumber"}]},
                {"type":"taskList","content":[
                  {"type":"taskItem","attrs":{"checked":false},"content":[{"type":"paragraph","content":[{"type":"text","text":"Ask about the boiler"}]}]}
                ]}
              ]}
            ]}
        ]}""".replace(Regex("\\s*\n\\s*"), "")
    }
}
