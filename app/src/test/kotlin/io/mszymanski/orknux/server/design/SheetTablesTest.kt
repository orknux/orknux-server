package io.mszymanski.orknux.server.design

import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.mcp.SheetTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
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

/**
 * A sheet's tables and frozen rows: what a workbook may say about them and
 * what it is refused, the orknux_* tools making, changing, removing and
 * reading them, and an .xlsx carrying them out as real Excel tables and
 * bringing them back in.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SheetTablesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val sheets: SheetRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
    @Autowired val context: WebApplicationContext,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "tables-${System.nanoTime()}")).id)
    }

    private val data = """"A1":"Name","B1":"Country","C1":"Score","A2":"Ada","B2":"Poland","C2":"9",
        "A3":"Bob","B3":"Spain","C3":"7","A4":"Cy","B4":"Poland","C4":"=C2-1""""

    @Test
    fun `a table and a freeze are saved and read back, and a workbook without them is written as it was`() {
        val plain = """{"tabs":[{"name":"Sheet1","cells":{"A1":"1"}}]}"""
        assertThat(sheets.findById(create("Old", plain)).get().workbook).isEqualTo(plain)

        val id = create(
            "Ranked",
            """{"tabs":[{"name":"Sheet1","cells":{$data},
                 "tables":[{"name":"Ranking","range":"C4:A1","style":"Green","filters":{"b":["Poland"]}}],
                 "freeze":{"rows":1,"columns":0}}]}""",
        )
        val tab = tabsOf(id).get(0)
        assertThat(tab.path("tables").toString()).isEqualTo(
            """[{"name":"Ranking","range":"A1:C4","style":"green","bandedRows":true,"filterButtons":true,"filters":{"B":["Poland"]}}]""",
        )
        assertThat(tab.path("freeze").toString()).isEqualTo("""{"rows":1,"columns":0}""")

        // Unfrozen is no freeze at all.
        save(id, """{"tabs":[{"name":"Sheet1","cells":{"A1":"x"},"freeze":{"rows":0,"columns":0}}]}""")
        assertThat(tabsOf(id).get(0).has("freeze")).isFalse()
    }

    @Test
    fun `a table that could not be one is refused in words`() {
        val id = create("Refused")
        fun refused(tables: String, says: String) {
            save(id, """{"tabs":[{"name":"Sheet1","cells":{$data},"tables":$tables}]}""").errors()
                .expect { it.message?.contains(says) == true }.verify()
        }
        refused(
            """[{"name":"One","range":"A1:B3"},{"name":"Two","range":"B2:C4"}]""",
            "tables One and Two in tab Sheet1 overlap",
        )
        refused("""[{"name":"My table","range":"A1:C4"}]""", "table My table has a name Excel refuses")
        refused("""[{"name":"1st","range":"A1:C4"}]""", "table 1st has a name Excel refuses")
        refused("""[{"name":"B2","range":"A1:C4"}]""", "table B2 has a name that reads as a cell address")
        refused("""[{"name":"Ranking","range":"A1"}]""", "the range of table Ranking is not a block of cells such as A1:D20")
        refused("""[{"name":"Ranking","range":"A1:C1"}]""", "table Ranking needs a header row and at least one row under it")
        refused("""[{"name":"Ranking","range":"A1:C4","style":"pink"}]""", "the style of table Ranking is one of blue, orange, grey, gold, green")
        refused("""[{"name":"Ranking","range":"A1:C4","filters":{"F":["x"]}}]""", "column F is not in table Ranking")
        refused("""[{"name":"Ranking","range":"A1:C4","colour":"red"}]""", "table Ranking has nothing called colour")
        save(
            id,
            """{"tabs":[{"name":"Sheet1","cells":{},"tables":[{"name":"Same","range":"A1:B2"}]},
                        {"name":"Sheet2","cells":{},"tables":[{"name":"same","range":"A1:B2"}]}]}""",
        ).errors().expect { it.message == "The sheet cannot be saved: two tables are called same" }.verify()
        save(id, """{"tabs":[{"name":"Sheet1","cells":{},"freeze":{"rows":-1}}]}""").errors()
            .expect { it.message?.contains("rows in the freeze of tab Sheet1 is a whole number from 0") == true }.verify()
    }

    @Test
    fun `the orknux tools make, change, read and remove a table and a freeze`() {
        SecurityContextHolder.clearContext()
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Analyst")
        fun call(name: String, arguments: String): JsonNode = mapper.readTree(tools.run(scope, name, arguments))

        val made = call(
            SheetTools.CREATE,
            """{"name":"League","tabs":[{"name":"Sheet1","cells":{$data}}],
                "tables":[{"name":"Ranking","range":"A1:C4","style":"orange"}],"freeze":{"rows":1}}""",
        )
        assertThat(made.has("error")).describedAs(made.toString()).isFalse()
        val id = made.path("id").asLong()
        assertThat(made.path("tables").toString()).isEqualTo("""[{"tab":"Sheet1","name":"Ranking","range":"A1:C4","style":"orange"}]""")
        assertThat(tabsOf(id).get(0).path("freeze").path("rows").asInt()).isEqualTo(1)

        // Only the keys given change; the filter buttons off take the filter with them.
        val changed = call(
            SheetTools.WRITE,
            """{"sheet":"League","cells":{"A5":"Di"},"tables":[{"name":"ranking","range":"A1:C5","style":"grey","bandedRows":false,
                "filters":{"B":["Spain"]}}],"freeze":null}""",
        )
        assertThat(changed.has("error")).describedAs(changed.toString()).isFalse()
        var table = tabsOf(id).get(0).path("tables").get(0)
        assertThat(table.toString()).isEqualTo(
            """{"name":"Ranking","range":"A1:C5","style":"grey","bandedRows":false,"filterButtons":true,"filters":{"B":["Spain"]}}""",
        )
        assertThat(tabsOf(id).get(0).has("freeze")).isFalse()
        call(SheetTools.WRITE, """{"sheet":"$id","tables":[{"name":"Ranking","filterButtons":false,"rename":"Top"}]}""")
        table = tabsOf(id).get(0).path("tables").get(0)
        assertThat(table.path("name").stringValue()).isEqualTo("Top")
        assertThat(table.has("filters")).isFalse()

        val read = call(SheetTools.READ, """{"sheet":"$id"}""")
        assertThat(read.path("tabs").get(0).path("tables").get(0).path("range").stringValue()).isEqualTo("A1:C5")

        assertThat(call(SheetTools.WRITE, """{"sheet":"$id","tables":[{"name":"Other","range":"B2:D6"}]}""").path("error").stringValue())
            .contains("tables Top and Other in tab Sheet1 overlap")
        assertThat(call(SheetTools.WRITE, """{"sheet":"$id","tables":[{"name":"Nope","style":"blue"}]}""").path("error").stringValue())
            .contains("give range to make one")

        val removed = call(SheetTools.WRITE, """{"sheet":"$id","tables":[{"name":"Top","remove":true}]}""")
        assertThat(removed.has("error")).describedAs(removed.toString()).isFalse()
        assertThat(tabsOf(id).get(0).has("tables")).isFalse()
        // The data stays.
        assertThat(tabsOf(id).get(0).path("cells").path("A5").stringValue()).isEqualTo("Di")
    }

    @Test
    fun `a table goes out as a real Excel table with its style, banding, filter and freeze, and comes back in`() {
        val id = create(
            "Out",
            """{"tabs":[{"name":"Main","cells":{$data,"A6":"after"},
                 "tables":[{"name":"Ranking","range":"A1:C4","style":"green","bandedRows":false,"filters":{"B":["Poland"]}},
                           {"name":"Blank","range":"E1:F2"}],
                 "freeze":{"rows":1,"columns":1}}]}""",
        )
        val xlsx = download("/api/sheets/$id/export/xlsx")
        XSSFWorkbook(ByteArrayInputStream(xlsx)).use { book ->
            val sheet = book.getSheetAt(0)
            val ranking = sheet.tables.single { it.name == "Ranking" }
            assertThat(ranking.area.formatAsString()).isEqualTo("A1:C4")
            assertThat(ranking.ctTable.tableStyleInfo.name).isEqualTo("TableStyleMedium7")
            assertThat(ranking.ctTable.tableStyleInfo.showRowStripes).isFalse()
            assertThat(ranking.ctTable.tableColumns.tableColumnList.map { it.name }).containsExactly("Name", "Country", "Score")
            assertThat(ranking.ctTable.autoFilter.xmlText()).contains("colId=\"1\"").contains("val=\"Poland\"")
            // Spain's row is hidden, as Excel would have hidden it.
            assertThat(sheet.getRow(2).zeroHeight).isTrue()
            assertThat(sheet.getRow(1).zeroHeight).isFalse()
            // A blank header is named as Excel names one, in the file only.
            assertThat(sheet.tables.single { it.name == "Blank" }.ctTable.tableColumns.tableColumnList.map { it.name })
                .containsExactly("Column1", "Column2")
            assertThat(sheet.paneInformation.isFreezePane).isTrue()
            assertThat(sheet.paneInformation.horizontalSplitPosition.toInt()).isEqualTo(1)
            assertThat(sheet.paneInformation.verticalSplitPosition.toInt()).isEqualTo(1)
        }

        val again = import("Out copy.xlsx", xlsx)
        val tab = tabsOf(again).get(0)
        assertThat(tab.path("tables").get(0).toString()).isEqualTo(
            """{"name":"Ranking","range":"A1:C4","style":"green","bandedRows":false,"filterButtons":true,"filters":{"B":["Poland"]}}""",
        )
        assertThat(tab.path("tables").get(1).path("name").stringValue()).isEqualTo("Blank")
        assertThat(tab.path("freeze").toString()).isEqualTo("""{"rows":1,"columns":1}""")
        assertThat(tab.path("cells").path("C4").stringValue()).isEqualTo("=C2-1")
    }

    private fun create(name: String, workbook: String? = null): Long = graphQlTester.document(
        """mutation(${'$'}w: String) { createSheet(workspaceId: $workspaceId, name: "$name", workbook: ${'$'}w) { id } }""",
    ).variable("w", workbook).execute().path("createSheet.id").entity(Long::class.java).get()

    private fun save(id: Long, workbook: String) = graphQlTester.document(
        """mutation(${'$'}id: ID!, ${'$'}w: String!) { saveSheet(id: ${'$'}id, workbook: ${'$'}w) { revision } }""",
    ).variable("id", id).variable("w", workbook).execute()

    private fun import(filename: String, bytes: ByteArray): Long = graphQlTester.document(
        """mutation(${'$'}f: String!) { importSheet(workspaceId: $workspaceId, filename: "$filename", file: ${'$'}f) { id } }""",
    ).variable("f", "data:application/octet-stream;base64," + Base64.getEncoder().encodeToString(bytes))
        .execute().path("importSheet.id").entity(Long::class.java).get()

    private fun tabsOf(id: Long): JsonNode = mapper.readTree(sheets.findById(id).get().workbook).path("tabs")

    private fun download(path: String): ByteArray {
        val signedIn = SecurityContextHolder.getContext()
        try {
            val mvc = MockMvcBuilders.webAppContextSetup(context).apply<DefaultMockMvcBuilder>(springSecurity()).build()
            return mvc.perform(get(path)).andReturn().response.contentAsByteArray
        } finally {
            SecurityContextHolder.setContext(signedIn)
        }
    }
}
