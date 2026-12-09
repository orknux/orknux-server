package io.mszymanski.orknux.server.design

import io.mszymanski.orknux.server.embedded.SheetReader
import org.apache.poi.common.usermodel.HyperlinkType
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Links in a sheet: which cells lead somewhere and where, what an .xlsx is
 * given for them, and a file's links brought in as cells that lead there.
 */
class SheetLinksTest {

    private val engine = SheetEngine()

    private fun valuesOf(vararg cells: Pair<String, String>): Map<String, SheetEngine.Value> =
        engine.values(listOf(SheetTab("Links", linkedMapOf(*cells)))).single().second

    @Test
    fun `an address alone in a cell leads there, and only a web or mail one`() {
        val values = valuesOf(
            "A1" to "https://example.com/report?q=1",
            "A2" to "www.example.com",
            "A3" to "mailto:someone@example.com",
            "A4" to "see https://example.com",
            "A5" to "'https://example.com",
            "A6" to "javascript:alert(1)",
            "A7" to "ftp://example.com",
            "A8" to "12",
        )
        assertThat(values.mapValues { it.value.link }).containsExactlyEntriesOf(
            linkedMapOf(
                "A1" to "https://example.com/report?q=1",
                "A2" to "https://www.example.com",
                "A3" to "mailto:someone@example.com",
                "A4" to null,
                "A5" to null,
                "A6" to null,
                "A7" to null,
                "A8" to null,
            ),
        )
        assertThat(values.getValue("A2").shown).isEqualTo("www.example.com")
        assertThat(values.getValue("A1").asMap()).containsEntry("l", "https://example.com/report?q=1")
        assertThat(values.getValue("A8").asMap()).doesNotContainKey("l")
    }

    @Test
    fun `a HYPERLINK shows its words and leads to its address, worked out where it is a formula`() {
        val values = valuesOf(
            "A1" to "=HYPERLINK(\"https://example.com/?a=1,2\",\"Report (draft)\")",
            "A2" to "=hyperlink( \"https://example.com/only\" )",
            "B1" to "https://example.com/base/",
            "B2" to "42",
            "A3" to "=HYPERLINK(B1&B2,\"Item \"&B2)",
            "A4" to "=HYPERLINK(\"javascript:alert(1)\",\"Click\")",
            "A5" to "=HYPERLINK(\"https://example.com\",\"a\")&UPPER(\"b\")",
            "A6" to "=HYPERLINK(\"say \"\"hi\"\"\",\"x\")",
            "C1" to "=COUNTA(A:A)",
        )
        assertThat(values.getValue("A1").shown).isEqualTo("Report (draft)")
        assertThat(values.getValue("A1").link).isEqualTo("https://example.com/?a=1,2")
        assertThat(values.getValue("A2").link).isEqualTo("https://example.com/only")
        assertThat(values.getValue("A3").shown).isEqualTo("Item 42")
        assertThat(values.getValue("A3").link).isEqualTo("https://example.com/base/42")
        assertThat(values.getValue("A4").link).isNull()
        assertThat(values.getValue("A5").link).isNull()
        assertThat(values.getValue("A6").link).isNull()
        // Working an address out puts nothing in the sheet a formula reads.
        assertThat(values.getValue("C1").shown).isEqualTo("6")
    }

    @Test
    fun `an xlsx gives a typed address a hyperlink and draws every link as Excel does`() {
        val tabs = listOf(
            SheetTab(
                "Links",
                linkedMapOf(
                    "A1" to "https://example.com",
                    "A2" to "mailto:someone@example.com",
                    "A3" to "=HYPERLINK(\"https://example.com/x\",\"X\")",
                    "A4" to "https://example.com/red",
                    "A5" to "plain",
                ),
                formats = mapOf("A4" to SheetCellFormat(color = "#ff0000")),
            ),
        )
        XSSFWorkbook(ByteArrayInputStream(engine.xlsx(tabs))).use { book ->
            val sheet = book.getSheetAt(0)
            fun cell(row: Int) = sheet.getRow(row).getCell(0)
            assertThat(cell(0).hyperlink.address).isEqualTo("https://example.com")
            assertThat(cell(0).hyperlink.type).isEqualTo(HyperlinkType.URL)
            assertThat(cell(1).hyperlink.type).isEqualTo(HyperlinkType.EMAIL)
            assertThat(cell(2).hyperlink).isNull()
            assertThat(cell(2).cellFormula).isEqualTo("HYPERLINK(\"https://example.com/x\",\"X\")")
            assertThat(cell(4).hyperlink).isNull()
            fun font(row: Int) = book.getFontAt(cell(row).cellStyle.fontIndex)
            assertThat(font(0).underline).isNotEqualTo(0.toByte())
            assertThat(font(2).underline).isNotEqualTo(0.toByte())
            assertThat((font(0) as org.apache.poi.xssf.usermodel.XSSFFont).xssfColor.argbHex.lowercase()).endsWith("0563c1")
            // A colour given by hand is kept.
            assertThat((font(3) as org.apache.poi.xssf.usermodel.XSSFFont).xssfColor.argbHex.lowercase()).endsWith("ff0000")
            assertThat(font(4).underline).isEqualTo(0.toByte())
        }
    }

    private fun fileWithLinks(book: Workbook): ByteArray {
        val sheet = book.createSheet("Links")
        fun put(row: Int, text: String, link: String?, type: HyperlinkType = HyperlinkType.URL) {
            val cell = sheet.createRow(row).createCell(0)
            cell.setCellValue(text)
            if (link != null) cell.hyperlink = book.creationHelper.createHyperlink(type).apply { address = link }
        }
        put(0, "Docs", "https://docs.example.com/")
        put(1, "https://example.com", "https://example.com")
        put(2, "Say \"hi\"", "mailto:someone@example.com", HyperlinkType.EMAIL)
        put(3, "Elsewhere", "'Other'!A1", HyperlinkType.DOCUMENT)
        put(4, "Script", "javascript:alert(1)")
        put(5, "Plain", null)
        return ByteArrayOutputStream().also(book::write).toByteArray()
    }

    private fun imported(bytes: ByteArray): Map<String, String> {
        val reader = SheetReader()
        val limits = SheetReader.Limits(rows = 1000, characters = 1_000_000, unpackedBytes = 10_000_000)
        return engine.imported(reader.workbook(bytes, null, 1, null, limits, styled = true)) { name ->
            reader.workbook(bytes, name, 1, null, limits, styled = true)
        }.single().cells
    }

    @Test
    fun `a file's links come in as cells that lead there, from an xlsx and an xls`() {
        for (book in listOf(XSSFWorkbook(), HSSFWorkbook())) {
            val cells = book.use { imported(fileWithLinks(it)) }
            assertThat(cells).describedAs(book.javaClass.simpleName).containsExactlyEntriesOf(
                linkedMapOf(
                    "A1" to "=HYPERLINK(\"https://docs.example.com/\",\"Docs\")",
                    "A2" to "https://example.com",
                    "A3" to "=HYPERLINK(\"mailto:someone@example.com\",\"Say \"\"hi\"\"\")",
                    "A4" to "Elsewhere",
                    "A5" to "Script",
                    "A6" to "Plain",
                ),
            )
            val values = engine.values(listOf(SheetTab("Links", cells))).single().second
            assertThat(values.getValue("A1").shown).isEqualTo("Docs")
            assertThat(values.getValue("A1").link).isEqualTo("https://docs.example.com/")
            assertThat(values.getValue("A3").shown).isEqualTo("Say \"hi\"")
        }
    }
}
