package io.mszymanski.orknux.server.design

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * A sheet: a spreadsheet kept in the Design perspective beside the workspace's
 * documents and wireframes, filled in by hand in the editor and by a model
 * through the orknux_* sheet tools.
 *
 * The workbook is one JSON document ([SheetWorkbook]) rather than a row per
 * cell, for the reason a wireframe's drawing is one: it is saved and read
 * whole, and nothing asks for one cell across sheets. It holds what was typed
 * into each cell and never what a formula came to - that is worked out by
 * [SheetEngine] whenever it is asked for, so a stored value can never disagree
 * with the formula beside it. [revision] counts the saves, so a save made
 * against a workbook that has changed since is refused instead of written over
 * what changed it.
 */
@Entity
@Table(name = "sheet")
class Sheet(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(nullable = false, length = Sheets.NAME_LENGTH)
    var name: String,

    /** `{"tabs": [...]}`, as [SheetWorkbook.write] writes it. */
    @Column(nullable = false, columnDefinition = "text")
    var workbook: String,

    @Column(nullable = false)
    var revision: Int = 1,

    @Column(name = "created_by", nullable = false, length = 255)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "updated_by", nullable = false, length = 255)
    var updatedBy: String,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),

    /** The sheet catalog it is filed in; null is the workspace's default, as it is for a row an older release wrote. */
    @Column(name = "catalog_id")
    var catalogId: Long? = null,
)

interface SheetRepository : JpaRepository<Sheet, Long> {

    /** Locks the row where it is still at [revision], changing nothing; 0 where somebody saved since. Issue #683. */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query("update Sheet s set s.revision = s.revision where s.id = :id and s.revision = :revision")
    fun holdRevision(@org.springframework.data.repository.query.Param("id") id: Long, @org.springframework.data.repository.query.Param("revision") revision: Int): Int

    /** A workspace's sheets, the one worked on last first. */
    fun findByWorkspaceIdOrderByUpdatedAtDescIdDesc(workspaceId: Long): List<Sheet>
}

/** The formats a sheet is held to; how many cells it may hold is a Tunable. */
object Sheets {
    const val NAME_LENGTH = 200

    /** What a tab may be called: Excel's own limit, so an export never has to shorten one. */
    const val TAB_NAME_LENGTH = 31

    /** Tabs in one workbook. */
    const val TABS_MOST = 50

    /** What one cell may hold, typed or formula: Excel's own limit. */
    const val CELL_LENGTH = 32_767

    /** The last column and row Excel has, XFD and 1,048,576, so whatever is here can be exported. */
    const val COLUMNS_MOST = 16_384
    const val ROWS_MOST = 1_048_576

    /** A column narrower than this cannot be clicked, and one wider than this is not a column. */
    const val WIDTH_LEAST = 16
    const val WIDTH_MOST = 2_000

    /** What a new sheet's tab is called, and the stem a tab added without a name is numbered from. */
    const val FIRST_TAB = "Sheet1"

    /** The characters Excel refuses in a tab's name; refused here so an export never meets one. */
    const val TAB_NAME_REFUSED = "[]:*?/\\"
}

/**
 * One tab of a workbook: what was typed, by cell (`B4`), the widths given to
 * columns, by letter, and how cells are drawn, by cell - a cell may be
 * formatted and hold nothing, so [formats] is not keyed on [cells]. [tables]
 * are the blocks formatted as tables, and [freeze] the rows and columns that
 * stay in view while the rest scrolls.
 */
data class SheetTab(
    val name: String,
    val cells: Map<String, String>,
    val widths: Map<String, Int> = emptyMap(),
    val formats: Map<String, SheetCellFormat> = emptyMap(),
    val tables: List<SheetTable> = emptyList(),
    val freeze: SheetFreeze? = null,
)

/**
 * A block of a tab formatted as a table, as Excel's Format as Table makes one:
 * its first row the header, the rest its body. What it draws - a header in the
 * style's colour, banded rows, an outline - is drawn from [style] rather than
 * written into the cells' formats, so a table removed takes its look with it
 * and leaves the data and whatever the cells were given by hand.
 *
 * [filters] is a view, not a change: by column letter, the values a body row
 * may show in that column to be shown at all, as each cell writes it. It is
 * kept so that what somebody filtered is still filtered when they come back,
 * and goes out as the table's autoFilter.
 */
data class SheetTable(
    val name: String,
    val first: SheetCellAt,
    val last: SheetCellAt,
    val style: String = SheetTables.USUAL,
    val bandedRows: Boolean = true,
    val filterButtons: Boolean = true,
    val filters: Map<String, List<String>> = emptyMap(),
) {
    val range: String get() = "${first.name}:${last.name}"

    fun holds(at: SheetCellAt) = at.column in first.column..last.column && at.row in first.row..last.row

    fun overlaps(other: SheetTable) =
        first.column <= other.last.column && other.first.column <= last.column && first.row <= other.last.row && other.first.row <= last.row

    /** As the workbook stores it and the tools answer it. */
    fun asMap(): Map<String, Any> = buildMap {
        put("name", name)
        put("range", range)
        put("style", style)
        put("bandedRows", bandedRows)
        put("filterButtons", filterButtons)
        if (filters.isNotEmpty()) put("filters", filters.toSortedMap(compareBy({ it.length }, { it })))
    }
}

/** The rows at the top and the columns at the left that stay in view while the rest of a tab scrolls. */
data class SheetFreeze(val rows: Int, val columns: Int) {
    fun asMap(): Map<String, Int> = mapOf("rows" to rows, "columns" to columns)
}

/** What a table may be called and look like. */
object SheetTables {
    /**
     * The looks a table is drawn in, each one of Excel's built-in table styles
     * in the colour of the same name, so a table exported is drawn by Excel in
     * the colour it was drawn in here. A few words rather than Excel's sixty
     * names: a model writes "green" reliably and TableStyleMedium7 unreliably.
     */
    val STYLES: Map<String, String> = linkedMapOf(
        "blue" to "TableStyleMedium2",
        "orange" to "TableStyleMedium3",
        "grey" to "TableStyleMedium4",
        "gold" to "TableStyleMedium5",
        "green" to "TableStyleMedium7",
    )

    const val USUAL = "blue"

    /** Excel's own most for a table's name. */
    const val NAME_LENGTH = 255

    /** Excel's rule: a letter or an underscore first, then letters, digits, underscores and periods. */
    private val NAME = Regex("^[\\p{L}_][\\p{L}\\p{N}_.]*$")

    /** Excel refuses these as names, as they mean a row or a column in R1C1 references. */
    private val R1C1 = Regex("^([Rr]|[Cc])$|^[Rr][0-9]*[Cc][0-9]*$")

    /** Why [name] cannot name a table, or null where it can. */
    fun refusal(name: String): String? = when {
        name.isEmpty() -> "a table needs a name"
        name.length > NAME_LENGTH -> "table $name has a name longer than $NAME_LENGTH characters"
        !NAME.matches(name) ->
            "table $name has a name Excel refuses: it starts with a letter or an underscore and holds only letters, digits, underscores and periods, with no spaces"
        SheetCellAt.of(name) != null || R1C1.matches(name) -> "table $name has a name that reads as a cell address"
        else -> null
    }

    /**
     * The look nearest to one of Excel's table style names, for a file brought
     * in. Excel's Light, Medium and Dark styles go round its theme's colours in
     * sevens - none, then its six accents - so the number says the colour.
     */
    fun closest(excel: String?): String {
        val match = Regex("^TableStyle(Light|Medium|Dark)([0-9]+)$").matchEntire(excel?.trim().orEmpty()) ?: return USUAL
        return when ((match.groupValues[2].toInt() - 1) % 7) {
            2 -> "orange"
            0, 3 -> "grey"
            4 -> "gold"
            6 -> "green"
            else -> "blue"
        }
    }
}

/** A cell address taken apart: column and row from 0. */
data class SheetCellAt(val column: Int, val row: Int) {
    val name: String get() = columnName(column) + (row + 1)

    companion object {
        private val SHAPE = Regex("^([A-Za-z]{1,3})([1-9][0-9]{0,6})$")

        /** `b4` and `B4` are both B4; anything else is null. */
        fun of(said: String?): SheetCellAt? {
            val match = SHAPE.matchEntire(said?.trim().orEmpty()) ?: return null
            val column = columnOf(match.groupValues[1]) ?: return null
            val row = match.groupValues[2].toInt() - 1
            return if (row < Sheets.ROWS_MOST) SheetCellAt(column, row) else null
        }

        /** `A` is 0, `Z` 25, `AA` 26; past XFD, null. */
        fun columnOf(letters: String): Int? {
            if (letters.isEmpty() || letters.length > 3 || !letters.all { it.isLetter() }) return null
            val column = letters.uppercase().fold(0) { sum, letter -> sum * 26 + (letter - 'A' + 1) } - 1
            return column.takeIf { it < Sheets.COLUMNS_MOST }
        }

        fun columnName(column: Int): String {
            var left = column + 1
            val letters = StringBuilder()
            while (left > 0) {
                val at = (left - 1) % 26
                letters.append('A' + at)
                left = (left - 1) / 26
            }
            return letters.reverse().toString()
        }
    }
}

/**
 * Reads, checks and writes a sheet's workbook.
 *
 * Everything that reaches the table comes through [read], from the editor, an
 * import and a model alike, so the three cannot come to store different shapes.
 * What it refuses it says, tab by tab and cell by cell, because the reader of
 * the refusal is as often a model as a person and a model can only correct what
 * it is told. An empty cell is not kept: a cell given "" is a cell cleared.
 */
class SheetWorkbook(private val mapper: ObjectMapper) {

    /** The tabs of a workbook as it is stored or as sent; an empty text is one empty tab. */
    fun read(workbook: String?): List<SheetTab> {
        if (workbook.isNullOrBlank()) return listOf(SheetTab(Sheets.FIRST_TAB, emptyMap()))
        val tree = try {
            mapper.readTree(workbook)
        } catch (_: Exception) {
            throw SheetWorkbookInvalidException("it is not JSON")
        }
        val list = when {
            tree.isObject && tree.path("tabs").isArray -> tree.path("tabs")
            tree.isArray -> tree
            else -> throw SheetWorkbookInvalidException("tabs has to be a list")
        }
        if (list.isEmpty) throw SheetWorkbookInvalidException("a workbook needs at least one tab")
        if (list.size() > Sheets.TABS_MOST) throw SheetWorkbookInvalidException("a workbook holds at most ${Sheets.TABS_MOST} tabs")
        val taken = mutableSetOf<String>()
        val tabs = (0 until list.size()).map { at ->
            tab(list.get(at), at, taken).also { taken += it.name.lowercase() }
        }
        // A table's name is the workbook's, as Excel's is: a formula naming one must mean one table.
        val named = mutableSetOf<String>()
        tabs.forEach { tab ->
            tab.tables.forEach { table ->
                if (!named.add(table.name.lowercase())) throw SheetWorkbookInvalidException("two tables are called ${table.name}")
            }
        }
        return tabs
    }

    /** The workbook as it is stored. */
    fun write(tabs: List<SheetTab>): String = mapper.writeValueAsString(mapOf("tabs" to tabs.map(::shown)))

    /** One tab as a map, the way the workbook and the tools both give it, cells in reading order. */
    fun shown(tab: SheetTab): Map<String, Any?> = buildMap {
        put("name", tab.name)
        put("cells", ordered(tab.cells))
        if (tab.widths.isNotEmpty()) put("widths", tab.widths.toSortedMap(compareBy({ it.length }, { it })))
        // Left out where there is none, so a workbook nobody formatted is written exactly as it was before there was formatting.
        if (tab.formats.isNotEmpty()) put("formats", ordered(tab.formats).mapValues { it.value.asMap() })
        if (tab.tables.isNotEmpty()) put("tables", tab.tables.map { it.asMap() })
        tab.freeze?.let { put("freeze", it.asMap()) }
    }

    /**
     * A tab's name checked against the others in the workbook, which [taken]
     * holds lower-cased: Excel tells two tabs apart without regard to case, and
     * a formula naming one would otherwise mean whichever came first.
     */
    fun tabName(said: String?, taken: Set<String>, at: Int): String {
        val name = said?.trim().orEmpty()
        if (name.isEmpty()) throw SheetWorkbookInvalidException("tab ${at + 1} needs a name")
        if (name.length > Sheets.TAB_NAME_LENGTH) {
            throw SheetWorkbookInvalidException("tab $name has a name longer than ${Sheets.TAB_NAME_LENGTH} characters")
        }
        if (name.any { it in Sheets.TAB_NAME_REFUSED } || name.startsWith("'") || name.endsWith("'")) {
            throw SheetWorkbookInvalidException("tab $name has a name with one of ${Sheets.TAB_NAME_REFUSED} in it, or starts or ends with an apostrophe")
        }
        if (name.lowercase() in taken) throw SheetWorkbookInvalidException("two tabs are called $name")
        return name
    }

    /** A cell's address and what it holds, checked; null where it holds nothing and is therefore not kept. */
    fun cell(address: String, value: String?, tab: String): Pair<String, String>? {
        val at = SheetCellAt.of(address)
            ?: throw SheetWorkbookInvalidException("$address in tab $tab is not a cell; a cell is a column and a row, such as B4")
        if (value.isNullOrEmpty()) return null
        if (value.length > Sheets.CELL_LENGTH) {
            throw SheetWorkbookInvalidException("${at.name} in tab $tab holds more than ${Sheets.CELL_LENGTH} characters")
        }
        return at.name to value
    }

    private fun tab(node: JsonNode, at: Int, taken: Set<String>): SheetTab {
        if (!node.isObject) throw SheetWorkbookInvalidException("tab ${at + 1} is not an object")
        val name = tabName(text(node.path("name")), taken, at)
        val cells = node.path("cells")
        if (!cells.isMissingNode && !cells.isNull && !cells.isObject) {
            throw SheetWorkbookInvalidException("the cells of tab $name have to be an object, from address to what it holds")
        }
        val held = linkedMapOf<String, String>()
        if (cells.isObject) {
            cells.properties().forEach { (address, value) ->
                val said = when {
                    value.isNull -> null
                    value.isString -> value.stringValue()
                    value.isNumber || value.isBoolean -> value.asText().let { if (value.isBoolean) it.uppercase() else it }
                    else -> throw SheetWorkbookInvalidException("$address in tab $name has to hold text or a number")
                }
                cell(address, said, name)?.let { (cellName, kept) ->
                    if (cellName in held) throw SheetWorkbookInvalidException("tab $name names $cellName twice")
                    held[cellName] = kept
                }
            }
        }
        return SheetTab(
            name = name,
            cells = held,
            widths = widths(node.path("widths"), name),
            formats = formats(node.path("formats"), name),
            tables = tables(node.path("tables"), name),
            freeze = freeze(node.path("freeze"), name),
        )
    }

    /** A tab's tables, each checked, and none overlapping another: a cell is in one table or in none. */
    private fun tables(node: JsonNode, tab: String): List<SheetTable> {
        if (node.isMissingNode || node.isNull) return emptyList()
        if (!node.isArray) throw SheetWorkbookInvalidException("the tables of tab $tab have to be a list")
        val made = mutableListOf<SheetTable>()
        node.forEach { said ->
            val table = table(said, tab)
            made.firstOrNull { it.overlaps(table) }?.let {
                throw SheetWorkbookInvalidException("tables ${it.name} and ${table.name} in tab $tab overlap; a cell is in one table at most")
            }
            made += table
        }
        return made
    }

    /**
     * One table as it is sent, checked and said back in words. Unknown keys are
     * refused, as a format's are, so a model that wrote `colour` is told.
     */
    fun table(node: JsonNode, tab: String): SheetTable {
        if (!node.isObject) throw SheetWorkbookInvalidException("a table in tab $tab has to be an object, such as {\"name\": \"Sales\", \"range\": \"A1:D20\"}")
        val name = text(node.path("name"))?.trim().orEmpty()
        SheetTables.refusal(name)?.let { throw SheetWorkbookInvalidException("$it (tab $tab)") }
        node.propertyNames().firstOrNull { it !in TABLE_KEYS }?.let {
            throw SheetWorkbookInvalidException("table $name has nothing called $it; a table has ${TABLE_KEYS.joinToString(", ")}")
        }
        val range = text(node.path("range"))?.trim().orEmpty()
        val ends = range.split(':')
        val a = ends.getOrNull(0)?.let { SheetCellAt.of(it) }
        val b = ends.getOrNull(1)?.let { SheetCellAt.of(it) }
        if (ends.size != 2 || a == null || b == null) {
            throw SheetWorkbookInvalidException("the range of table $name is not a block of cells such as A1:D20")
        }
        val first = SheetCellAt(minOf(a.column, b.column), minOf(a.row, b.row))
        val last = SheetCellAt(maxOf(a.column, b.column), maxOf(a.row, b.row))
        if (last.row == first.row) {
            throw SheetWorkbookInvalidException("table $name needs a header row and at least one row under it, and $range is one row")
        }
        val style = node.path("style").let { if (it.isMissingNode || it.isNull) SheetTables.USUAL else text(it)?.trim()?.lowercase().orEmpty() }
        if (style !in SheetTables.STYLES) {
            throw SheetWorkbookInvalidException("the style of table $name is one of ${SheetTables.STYLES.keys.joinToString(", ")}")
        }
        val banded = flag(node.path("bandedRows"), "bandedRows", name)
        val buttons = flag(node.path("filterButtons"), "filterButtons", name)
        val filters = filters(node.path("filters"), name, first, last)
        if (!buttons && filters.isNotEmpty()) {
            throw SheetWorkbookInvalidException("table $name is filtered and has no filter buttons; a filter needs them, or take the filters away")
        }
        return SheetTable(name, first, last, style, banded, buttons, filters)
    }

    private fun flag(node: JsonNode, key: String, table: String): Boolean = when {
        node.isMissingNode || node.isNull -> true
        node.isBoolean -> node.booleanValue()
        else -> throw SheetWorkbookInvalidException("$key of table $table is true or false")
    }

    /** By column letter, the values a row shows in it to be shown; a column showing everything is not kept. */
    private fun filters(node: JsonNode, table: String, first: SheetCellAt, last: SheetCellAt): Map<String, List<String>> {
        if (node.isMissingNode || node.isNull) return emptyMap()
        if (!node.isObject) throw SheetWorkbookInvalidException("the filters of table $table have to be an object, from column letter to the values shown")
        val held = linkedMapOf<String, List<String>>()
        node.properties().forEach { (letters, values) ->
            val column = SheetCellAt.columnOf(letters.trim())
                ?: throw SheetWorkbookInvalidException("$letters in the filters of table $table is not a column")
            if (column !in first.column..last.column) {
                throw SheetWorkbookInvalidException("column $letters is not in table $table, which is ${first.name}:${last.name}")
            }
            if (values.isNull) return@forEach
            if (!values.isArray || values.any { !it.isString && !it.isNumber }) {
                throw SheetWorkbookInvalidException("the filter on column $letters of table $table is a list of the values shown, such as [\"Poland\", \"\"]")
            }
            held[SheetCellAt.columnName(column)] = (0 until values.size()).map { at -> values.get(at).let { if (it.isString) it.stringValue() else it.asText() } }.distinct()
        }
        return held
    }

    private fun freeze(node: JsonNode, tab: String): SheetFreeze? {
        if (node.isMissingNode || node.isNull) return null
        if (!node.isObject) throw SheetWorkbookInvalidException("freeze in tab $tab is an object, such as {\"rows\": 1, \"columns\": 0}")
        node.propertyNames().firstOrNull { it != "rows" && it != "columns" }?.let {
            throw SheetWorkbookInvalidException("freeze in tab $tab has nothing called $it; it has rows and columns")
        }
        fun count(key: String, most: Int): Int {
            val said = node.path(key)
            if (said.isMissingNode || said.isNull) return 0
            if (!said.isNumber || said.asDouble() != Math.rint(said.asDouble()) || said.asInt() !in 0 until most) {
                throw SheetWorkbookInvalidException("$key in the freeze of tab $tab is a whole number from 0")
            }
            return said.asInt()
        }
        val rows = count("rows", Sheets.ROWS_MOST)
        val columns = count("columns", Sheets.COLUMNS_MOST)
        // Nothing frozen is no freeze, so a tab unfrozen is written as one that never was.
        return if (rows == 0 && columns == 0) null else SheetFreeze(rows, columns)
    }

    /** A tab's formatting by cell; a cell given null, or formatting that draws nothing, is not kept. */
    private fun formats(node: JsonNode, tab: String): Map<String, SheetCellFormat> {
        if (node.isMissingNode || node.isNull) return emptyMap()
        if (!node.isObject) throw SheetWorkbookInvalidException("the formats of tab $tab have to be an object, from address to formatting")
        val held = linkedMapOf<String, SheetCellFormat>()
        node.properties().forEach { (address, said) ->
            val at = SheetCellAt.of(address)
                ?: throw SheetWorkbookInvalidException("$address in the formats of tab $tab is not a cell; a cell is a column and a row, such as B4")
            if (at.name in held) throw SheetWorkbookInvalidException("the formats of tab $tab name ${at.name} twice")
            if (said.isNull) return@forEach
            SheetFormats.read(said, "${at.name} in tab $tab").takeUnless { it.isEmpty }?.let { held[at.name] = it }
        }
        return held
    }

    private fun widths(node: JsonNode, tab: String): Map<String, Int> {
        if (node.isMissingNode || node.isNull) return emptyMap()
        if (!node.isObject) throw SheetWorkbookInvalidException("the widths of tab $tab have to be an object, from column to pixels")
        return buildMap {
            node.properties().forEach { (letters, width) ->
                val column = SheetCellAt.columnOf(letters.trim())
                    ?: throw SheetWorkbookInvalidException("$letters in the widths of tab $tab is not a column")
                if (!width.isNumber) throw SheetWorkbookInvalidException("the width of column $letters in tab $tab has to be a number")
                put(SheetCellAt.columnName(column), width.asDouble().toInt().coerceIn(Sheets.WIDTH_LEAST, Sheets.WIDTH_MOST))
            }
        }
    }

    private fun text(node: JsonNode): String? = when {
        node.isString -> node.stringValue()
        node.isNumber -> node.asText()
        else -> null
    }

    companion object {
        val TABLE_KEYS = listOf("name", "range", "style", "bandedRows", "filterButtons", "filters")

        /** Cells row by row and, within a row, column by column - how a person reads a sheet, and how a model is handed one. */
        fun <T> ordered(cells: Map<String, T>): Map<String, T> =
            cells.entries
                .sortedWith(compareBy({ SheetCellAt.of(it.key)?.row ?: 0 }, { SheetCellAt.of(it.key)?.column ?: 0 }))
                .associateTo(linkedMapOf()) { it.key to it.value }
    }
}

class SheetNotFoundException(val id: Long) : RuntimeException("No sheet with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class SheetNameInvalidException :
    RuntimeException("A sheet needs a name, ${Sheets.NAME_LENGTH} characters at most")

class SheetWorkbookInvalidException(val why: String) :
    RuntimeException("The sheet cannot be saved: $why"), Refusal {
    override val arguments get() = mapOf("why" to why)
}

class SheetTooLargeException(val count: Int, val most: Int) :
    RuntimeException("A sheet holds at most $most filled cells, and this one would hold $count"), Refusal {
    override val arguments get() = mapOf("count" to count, "most" to most)
}

class SheetChangedException(val name: String) :
    RuntimeException("Sheet $name was changed since it was opened; open it again before saving"), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class SheetAnswerFailedException(val reason: String) :
    RuntimeException("The model could not answer: $reason"), Refusal {
    override val arguments get() = mapOf("reason" to reason)
}

/** A file brought in as a sheet that is not one of the kinds a sheet is made from, or cannot be read as one. */
class SheetImportRefusedException(val reason: String) :
    RuntimeException("That file cannot be made into a sheet: $reason"), Refusal {
    override val arguments get() = mapOf("reason" to reason)
}

/** An export asked for in a format a sheet is not written in. */
class SheetFormatUnknownException(val asked: String) :
    RuntimeException("A sheet is exported as xlsx or csv, not $asked"), Refusal {
    override val arguments get() = mapOf("asked" to asked)
}
