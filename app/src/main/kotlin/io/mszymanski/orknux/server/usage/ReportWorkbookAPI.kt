package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * A report's rows as an .xlsx workbook, for its Export button. The page reads
 * the rows - every page of them, under the filters it shows - and hands them
 * here as a table of text, so one door serves every report and none of them
 * grows an exporter of its own; what is a number goes into the sheet as one,
 * so a column can be summed. Administrators only, as the reports are.
 */
@Controller
class ReportWorkbookAPI(private val access: WorkspaceAccess) {

    @QueryMapping
    fun reportWorkbook(@Argument name: String, @Argument columns: List<String>, @Argument rows: List<List<String?>>): String {
        access.requireAdmin()
        if (rows.size > ReportWorkbook.MOST_ROWS) throw IllegalArgumentException("A report exports at most ${ReportWorkbook.MOST_ROWS} rows")
        return ReportWorkbook.encoded(name, columns, rows)
    }
}

/**
 * The one writer of an exported table: [rows] of text under [columns], as an
 * .xlsx workbook. Whoever calls it has decided who may have the rows - the
 * reports' door above, a board's export in the tracker - so that an export
 * added later is a caller of this and not a second writer.
 */
object ReportWorkbook {

    /** The workbook, base64: how a GraphQL answer carries bytes. */
    fun encoded(name: String, columns: List<String>, rows: List<List<String?>>): String {
        XSSFWorkbook().use { book ->
            // A sheet name is 31 characters at most, and refuses a few of them.
            val sheet = book.createSheet(name.replace(Regex("""[\\/?*\[\]:]"""), " ").take(31).ifBlank { "Report" })
            val bold = book.createCellStyle().apply { setFont(book.createFont().apply { this.bold = true }) }
            sheet.createRow(0).let { head -> columns.forEachIndexed { at, label -> head.createCell(at).apply { setCellValue(label); cellStyle = bold } } }
            rows.forEachIndexed { line, values ->
                val row = sheet.createRow(line + 1)
                values.forEachIndexed { at, value ->
                    val cell = row.createCell(at)
                    val number = value?.takeIf { NUMBER.matches(it) }?.toDoubleOrNull()
                    if (number != null) cell.setCellValue(number) else cell.setCellValue(value.orEmpty())
                }
            }
            sheet.createFreezePane(0, 1)
            columns.indices.forEach { sheet.setColumnWidth(it, (columnWidth(columns[it], rows.map { row -> row.getOrNull(it) }) * 256).coerceAtMost(MOST_WIDTH)) }
            val out = ByteArrayOutputStream()
            book.write(out)
            return Base64.getEncoder().encodeToString(out.toByteArray())
        }
    }

    private fun columnWidth(label: String, values: List<String?>): Int = (listOf(label.length) + values.map { it?.length ?: 0 }).max() + 2

    const val MOST_ROWS = 100_000

    /** In POI's 1/256ths of a character: about 80 characters. */
    private const val MOST_WIDTH = 80 * 256

    /** Plain decimal numbers only: an id with leading zeros, or a date, stays text. */
    private val NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?""")
}
