package io.mszymanski.orknux.server.design

import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.openxml4j.opc.PackagePart
import org.apache.poi.openxml4j.util.ZipSecureFile
import org.apache.poi.ss.SpreadsheetVersion
import org.apache.poi.ss.util.AreaReference
import org.apache.poi.ss.util.CellReference
import org.apache.poi.util.XMLHelper
import org.apache.poi.xssf.eventusermodel.XSSFReader
import org.apache.poi.xssf.usermodel.XSSFRelation
import org.apache.poi.xssf.usermodel.XSSFSheet
import org.w3c.dom.Element
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.nio.file.Files
import javax.xml.namespace.QName
import javax.xml.stream.XMLStreamConstants

/**
 * A tab's tables and frozen panes, out to an .xlsx and in from one.
 *
 * Out, each table is a real Excel table - its built-in style, its banding,
 * its autoFilter with the values somebody filtered on - and the rows a filter
 * hides are written hidden, because Excel draws a file's filter as it was
 * saved and does not work it out again on opening.
 *
 * The filter's own elements are written with a cursor rather than through
 * typed classes: POI's slimmed schema jar carries the autoFilter but not the
 * filterColumn inside it, and bringing in the full one (some fifteen
 * megabytes) for three elements would be the wrong trade. In, the table parts
 * are read as plain XML for the same reason, and a sheet's pane is read off
 * the top of its part, before its cells, so a large sheet is not read twice.
 */
object SheetXlsxTables {

    private const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

    /** What one tab of a file held beyond its cells: its tables, as a workbook would say them, and its frozen pane. */
    data class Found(val tables: List<JsonNode>, val freeze: SheetFreeze?)

    /**
     * [tab]'s tables and freeze written onto [sheet]. [shown] is what each cell
     * comes to, as written: a header's name is what its cell shows, and a
     * filter keeps a row by what it shows.
     */
    fun write(sheet: XSSFSheet, tab: SheetTab, shown: Map<String, SheetEngine.Value>) {
        tab.freeze?.let { sheet.createFreezePane(it.columns, it.rows) }
        tab.tables.forEach { table ->
            val names = headers(table, tab, shown)
            // Excel holds a header as the text its column is named, and repairs a file where the two differ.
            val headerRow = sheet.getRow(table.first.row) ?: sheet.createRow(table.first.row)
            names.forEachIndexed { at, name ->
                val column = table.first.column + at
                (headerRow.getCell(column) ?: headerRow.createCell(column)).setCellValue(name)
            }
            val area = AreaReference(
                CellReference(table.first.row, table.first.column),
                CellReference(table.last.row, table.last.column),
                SpreadsheetVersion.EXCEL2007,
            )
            val made = sheet.createTable(area)
            made.name = table.name
            made.displayName = table.name
            val ct = made.ctTable
            ct.tableColumns.tableColumnList.forEachIndexed { at, column -> names.getOrNull(at)?.let { column.name = it } }
            val style = if (ct.isSetTableStyleInfo) ct.tableStyleInfo else ct.addNewTableStyleInfo()
            style.name = SheetTables.STYLES.getValue(table.style)
            style.showRowStripes = table.bandedRows
            style.showColumnStripes = false
            style.showFirstColumn = false
            style.showLastColumn = false
            if (table.filterButtons) {
                val filter = if (ct.isSetAutoFilter) ct.autoFilter else ct.addNewAutoFilter()
                filter.ref = table.range
                val cursor = filter.newCursor()
                try {
                    cursor.toEndToken()
                    table.filters.forEach { (letters, values) ->
                        val offset = requireNotNull(SheetCellAt.columnOf(letters)) - table.first.column
                        cursor.beginElement(QName(MAIN, "filterColumn"))
                        cursor.insertAttributeWithValue("colId", offset.toString())
                        cursor.beginElement(QName(MAIN, "filters"))
                        if ("" in values) cursor.insertAttributeWithValue("blank", "1")
                        values.filter { it.isNotEmpty() }.forEach { value ->
                            cursor.beginElement(QName(MAIN, "filter"))
                            cursor.insertAttributeWithValue("val", value)
                            cursor.toNextToken()
                        }
                        cursor.toNextToken()
                        cursor.toNextToken()
                    }
                } finally {
                    cursor.close()
                }
                for (row in table.first.row + 1..table.last.row) {
                    if (!SheetFilters.shows(table, row) { address -> shown[address]?.shown ?: "" }) {
                        (sheet.getRow(row) ?: sheet.createRow(row)).zeroHeight = true
                    }
                }
            } else if (ct.isSetAutoFilter) {
                ct.unsetAutoFilter()
            }
        }
    }

    /**
     * A table's column names as Excel requires them: each one what its header
     * shows, a blank one Column1, Column2 by its place - as Excel names one -
     * and one already taken numbered on, since Excel tells two apart without
     * regard to case. Only the file is given them; the sheet keeps its blanks.
     */
    fun headers(table: SheetTable, tab: SheetTab, shown: Map<String, SheetEngine.Value>): List<String> {
        val taken = mutableSetOf<String>()
        return (table.first.column..table.last.column).mapIndexed { at, column ->
            val address = SheetCellAt(column, table.first.row).name
            val said = (shown[address]?.shown ?: tab.cells[address]?.removePrefix("'") ?: "").replace(Regex("[\\r\\n]+"), " ").trim()
            val stem = said.ifEmpty { "Column${at + 1}" }
            var name = stem
            var n = 2
            while (name.lowercase() in taken) name = "$stem${n++}"
            taken += name.lowercase()
            name
        }
    }

    /**
     * Each tab's tables and frozen pane, in the order of the file's tabs; null
     * where the file is not one this reads, which leaves the tabs as they came.
     */
    fun read(bytes: ByteArray, unpackedBytes: Long): List<Found>? {
        ZipSecureFile.setMaxEntrySize(unpackedBytes)
        val file = Files.createTempFile("orknux-sheet-tables-", ".xlsx")
        return try {
            Files.write(file, bytes)
            OPCPackage.open(file.toFile(), PackageAccess.READ).use { pkg ->
                val sheets = XSSFReader(pkg).sheetsData as XSSFReader.SheetIterator
                buildList {
                    while (sheets.hasNext()) {
                        sheets.next().close()
                        val part = sheets.sheetPart
                        add(Found(tables(part), freeze(part)))
                    }
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun tables(sheet: PackagePart): List<JsonNode> =
        sheet.getRelationshipsByType(XSSFRelation.TABLE.relation).mapNotNull { relation ->
            runCatching { sheet.getRelatedPart(relation).inputStream.use { table(XMLHelper.newDocumentBuilder().parse(it).documentElement) } }.getOrNull()
        }

    /** One table part as a workbook would say the table; null for one this cannot be - no header, or no body. */
    private fun table(root: Element): JsonNode? {
        val nodes = JsonNodeFactory.instance
        if ((root.getAttribute("headerRowCount").toIntOrNull() ?: 1) == 0) return null
        val ends = root.getAttribute("ref").split(':')
        val first = SheetCellAt.of(ends.getOrNull(0)) ?: return null
        var last = SheetCellAt.of(ends.getOrNull(1)) ?: return null
        // A totals row is kept as cells: a table here has none.
        last = last.copy(row = last.row - (root.getAttribute("totalsRowCount").toIntOrNull() ?: 0))
        if (last.row <= first.row) return null
        val style = children(root, "tableStyleInfo").firstOrNull()
        val filter = children(root, "autoFilter").firstOrNull()
        val made = nodes.objectNode()
        made.put("name", root.getAttribute("displayName").ifEmpty { root.getAttribute("name") })
        made.put("range", "${first.name}:${last.name}")
        made.put("style", SheetTables.closest(style?.getAttribute("name")))
        made.put("bandedRows", style?.getAttribute("showRowStripes").let { it == "1" || it == "true" })
        made.put("filterButtons", filter != null)
        if (filter != null) {
            val filters = nodes.objectNode()
            children(filter, "filterColumn").forEach { column ->
                // Only a filter by values is one here; a custom one, a top ten or a colour is let go.
                val values = children(column, "filters").firstOrNull() ?: return@forEach
                val at = column.getAttribute("colId").toIntOrNull() ?: return@forEach
                val list = nodes.arrayNode()
                if (values.getAttribute("blank").let { it == "1" || it == "true" }) list.add("")
                children(values, "filter").forEach { list.add(it.getAttribute("val")) }
                filters.set(SheetCellAt.columnName(first.column + at), list)
            }
            if (!filters.isEmpty) made.set("filters", filters)
        }
        return made
    }

    private fun children(parent: Element, name: String): List<Element> {
        val found = mutableListOf<Element>()
        var child = parent.firstChild
        while (child != null) {
            if (child is Element && (child.localName ?: child.nodeName.substringAfter(':')) == name) found += child
            child = child.nextSibling
        }
        return found
    }

    /** The frozen pane at the top of a sheet's part, read up to its cells and no further. */
    private fun freeze(sheet: PackagePart): SheetFreeze? = runCatching {
        sheet.inputStream.use { stream ->
            val reader = XMLHelper.newXMLInputFactory().createXMLStreamReader(stream)
            try {
                while (reader.hasNext()) {
                    if (reader.next() != XMLStreamConstants.START_ELEMENT) continue
                    when (reader.localName) {
                        "sheetData" -> return@use null
                        "pane" -> {
                            val state = reader.getAttributeValue(null, "state")
                            if (state != "frozen" && state != "frozenSplit") return@use null
                            val columns = reader.getAttributeValue(null, "xSplit")?.toDoubleOrNull()?.toInt() ?: 0
                            val rows = reader.getAttributeValue(null, "ySplit")?.toDoubleOrNull()?.toInt() ?: 0
                            return@use if (rows <= 0 && columns <= 0) null else SheetFreeze(rows.coerceAtLeast(0), columns.coerceAtLeast(0))
                        }
                    }
                }
                null
            } finally {
                reader.close()
            }
        }
    }.getOrNull()
}

/** Which of a table's rows its filters show; the one rule the export's hidden rows and anything else that asks share. */
object SheetFilters {
    /** Whether body row [row] of [table] is shown, [shown] giving what a cell shows by address. */
    fun shows(table: SheetTable, row: Int, shown: (String) -> String): Boolean =
        table.filters.all { (letters, values) ->
            val column = SheetCellAt.columnOf(letters) ?: return@all true
            shown(SheetCellAt(column, row).name) in values
        }
}
