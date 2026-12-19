package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.ObjectMapper
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * The Memory page's export and import, and the workflow action that imports:
 * what the export writes the import reads back unchanged; an import adds,
 * updates, leaves alone and, with prune, deletes; a file with one bad entry
 * writes nothing; and nothing reaches somebody else's private catalog.
 */
@SpringBootTest
@org.springframework.security.test.context.support.WithMockUser(username = "alice")
class MemoryImportTest(
    @Autowired val imports: MemoryImport,
    @Autowired val action: MemoryImportAction,
    @Autowired val catalogs: MemoryCatalogRepository,
    @Autowired val memories: MemoryRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audits: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private var mine: Long = 0

    @BeforeEach
    fun seed() {
        mine = requireNotNull(workspaces.save(Workspace(name = "mine-${UUID.randomUUID()}")).id)
    }

    private fun held(catalog: String) =
        memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(requireNotNull(catalogs.findByWorkspaceIdAndName(mine, catalog)!!.id)))
            .associate { it.title to it.content }

    private fun titlesOf(catalog: MemoryCatalog) =
        memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(requireNotNull(catalog.id))).sortedBy { it.title }

    @Test
    fun `the archive holds a folder per catalog and a Markdown file per memory`() {
        val wiki = catalogs.save(MemoryCatalog(workspaceId = mine, name = "Wiki: main"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "A/B \"quoted\"", content = "Body", createdBy = "alice", lastModifiedBy = "bob"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "A-B \"quoted\"", content = "Other", createdBy = "alice", lastModifiedBy = "alice"))

        val files = LinkedHashMap<String, String>()
        ZipInputStream(MemoryExportAPI.zip(mapOf(wiki to titlesOf(wiki))).inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertThat(files.keys).contains("Wiki- main/", "Wiki- main/A-B -quoted.md", "Wiki- main/A-B -quoted (2).md")
        assertThat(files.values.joinToString()).contains("title: \"A/B \\\"quoted\\\"\"", "created_by: \"alice\"", "modified_by: \"bob\"", "\n---\n\nBody\n")
    }

    @Test
    fun `the csv has a row per memory, quoted, and a cell a spreadsheet would run is made text`() {
        val wiki = catalogs.save(MemoryCatalog(workspaceId = mine, name = "Wiki"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "Rota", content = "Mon: Ola, \"Tue\"\nWed: =SUM(A1)", createdBy = "alice", lastModifiedBy = "bob"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "=cmd", content = "x", createdBy = "alice", lastModifiedBy = "alice"))

        val text = MemoryExportAPI.csv(mapOf(wiki to titlesOf(wiki))).toString(Charsets.UTF_8)
        assertThat(text).startsWith("﻿\"catalog\",\"title\",\"content\",\"created\",\"created_by\",\"modified\",\"modified_by\"\r\n")
        assertThat(text).contains("\"Wiki\",\"Rota\",\"Mon: Ola, \"\"Tue\"\"\nWed: =SUM(A1)\",")
        assertThat(text).contains("\"Wiki\",\"'=cmd\",\"x\",")
        assertThat(text.split("\r\n").filter { it.isNotEmpty() }).hasSize(3)
    }

    @Test
    fun `what the export writes, zip or csv, the import reads back as it was`() {
        val wiki = catalogs.save(MemoryCatalog(workspaceId = mine, name = "Wiki"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "A/B \"quoted\": yes", content = "Line one\n\n=SUM(A1), \"two\"", createdBy = "alice", lastModifiedBy = "bob"))
        memories.save(Memory(catalogId = requireNotNull(wiki.id), title = "=cmd", content = "x", createdBy = "alice", lastModifiedBy = "alice"))
        val expected = mapOf("A/B \"quoted\": yes" to "Line one\n\n=SUM(A1), \"two\"", "=cmd" to "x")

        for (file in listOf(MemoryExportAPI.zip(mapOf(wiki to titlesOf(wiki))), MemoryExportAPI.csv(mapOf(wiki to titlesOf(wiki))))) {
            val read = MemoryImport.read(file)
            assertThat(read.keys).containsExactly("Wiki")
            assertThat(read.getValue("Wiki").associate { it.title to it.content }).isEqualTo(expected)
        }
    }

    @Test
    fun `an import adds, updates, leaves alone and with prune deletes, as the person who did it`() {
        val first = imports.import(mine, "Rota", "title,content\nMon,Ola\nTue,Ben\n".toByteArray(), prune = false, person = "alice")
        assertThat(first).isEqualTo(MemoryImportResult("Rota", 2, 0, 0, 0))
        assertThat(memories.findByCatalogIdAndTitle(requireNotNull(catalogs.findByWorkspaceIdAndName(mine, "Rota")!!.id), "Mon")!!.createdBy).isEqualTo("alice")

        val second = imports.import(mine, "Rota", "title,content\nMon,Ola\nTue,Kim\nWed,Ada\n".toByteArray(), prune = false, person = "alice")
        assertThat(second).isEqualTo(MemoryImportResult("Rota", 1, 1, 1, 0))

        val third = imports.import(mine, "Rota", "Title,Content\nWed,Ada\n".toByteArray(), prune = true, person = "alice")
        assertThat(third).isEqualTo(MemoryImportResult("Rota", 0, 0, 1, 2))
        assertThat(held("Rota")).isEqualTo(mapOf("Wed" to "Ada"))
        assertThat(audits.findAll().filter { it.workspaceId == mine }.map { it.message })
            .contains("Memory catalog Rota imported: 0 added, 0 updated, 2 deleted")
    }

    @Test
    fun `one bad entry, or a file that is neither, and nothing is written`() {
        assertThatThrownBy { imports.import(mine, "Clean", "title,content\nGood,fine\nBad,\n".toByteArray(), false, "alice") }
            .hasMessageContaining("memory 2 (Bad) says nothing")
        assertThatThrownBy { imports.import(mine, "Clean", "title,content\nSame,a\nSame,b\n".toByteArray(), false, "alice") }
            .hasMessageContaining("the title Same is in the file twice")
        assertThatThrownBy { imports.import(mine, "Clean", "name,text\nx,y\n".toByteArray(), false, "alice") }
            .hasMessageContaining("no title column")
        assertThat(catalogs.findByWorkspaceIdAndName(mine, "Clean")).isNull()
    }

    @Test
    fun `a file of several catalogs is narrowed to the one named`() {
        val file = "catalog,title,content\nWiki,Holidays,Shut\nRota,Mon,Ola\n".toByteArray()
        assertThatThrownBy { imports.import(mine, null, file, false, "alice") }.hasMessageContaining("holds the catalogs Wiki, Rota")
        assertThat(imports.import(mine, "Rota", file, false, "alice")).isEqualTo(MemoryImportResult("Rota", 1, 0, 0, 0))
        assertThat(imports.import(mine, null, "catalog,title,content\nWiki,Holidays,Shut\n".toByteArray(), false, "alice").catalog).isEqualTo("Wiki")
    }

    @Test
    fun `nobody writes into somebody else's private catalog, and a workflow into nobody's`() {
        catalogs.save(MemoryCatalog(workspaceId = mine, name = "Private (alice)", ownerUserId = "alice"))
        val file = "title,content\nx,y\n".toByteArray()
        assertThatThrownBy { imports.import(mine, "Private (alice)", file, false, "bob") }.hasMessageContaining("no catalog Private (alice) you may write to")
        assertThatThrownBy { imports.import(mine, "Private (alice)", file, false, null) }.hasMessageContaining("no catalog Private (alice) you may write to")
        assertThat(imports.import(mine, "Private (alice)", file, false, "alice").created).isEqualTo(1)
    }

    @Test
    fun `the workflow action takes CSV text, base64 or a data address, and writes as workflow`() {
        val csv = "title,content\nHolidays,Shut 24-26 Dec\n"
        val zip = MemoryExportAPI.zip(
            mapOf(MemoryCatalog(workspaceId = mine, name = "Wiki") to listOf(Memory(catalogId = 0, title = "On call", content = "Ola", createdBy = "x", lastModifiedBy = "x"))),
        )
        fun run(file: String, prune: Boolean = false) =
            action.run(mine, mapper.createObjectNode().put("catalog", "Wiki").put("file", file).put("prune", prune))

        assertThat(run(csv)).containsEntry("created", 1)
        assertThat(run(Base64.getEncoder().encodeToString(zip))).containsEntry("created", 1).containsEntry("unchanged", 0)
        assertThat(run("data:text/csv;base64," + Base64.getEncoder().encodeToString(csv.toByteArray()), prune = true))
            .containsEntry("unchanged", 1).containsEntry("removed", 1)
        assertThat(held("Wiki")).isEqualTo(mapOf("Holidays" to "Shut 24-26 Dec"))
        assertThat(memories.findByCatalogIdAndTitle(requireNotNull(catalogs.findByWorkspaceIdAndName(mine, "Wiki")!!.id), "Holidays")!!.createdBy).isEqualTo("workflow")
        assertThat(audits.findAll().filter { it.workspaceId == mine }.map { it.message }).anyMatch { it.startsWith("Memory catalog Wiki imported by a workflow") }
        assertThatThrownBy { action.run(mine, mapper.createObjectNode().put("catalog", "Wiki")) }.hasMessageContaining("no file")
    }
}
