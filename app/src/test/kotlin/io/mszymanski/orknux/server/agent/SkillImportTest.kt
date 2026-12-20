package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.revision.ComponentRevisionKind
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Pageable
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The Skills page's export and import (issue #18): what the export writes the
 * import reads back as the same skills, in another workspace; an import adds,
 * updates and leaves alone, and one bad skill writes nothing; a Claude skill
 * folder becomes one page that names what it lost; and `allowed-tools` changes
 * nothing about what any agent can do.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SkillImportTest(
    @Autowired val imports: SkillImport,
    @Autowired val api: SkillExportAPI,
    @Autowired val catalogs: SkillCatalogRepository,
    @Autowired val skills: AgentSkillRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val agentApi: AgentAPI,
    @Autowired val tools: AgentToolRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audits: WorkspaceAuditRepository,
    @Autowired val revisions: ComponentRevisionRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private var mine: Long = 0
    private var other: Long = 0

    @BeforeEach
    fun seed() {
        mine = requireNotNull(workspaces.save(Workspace(name = "mine-${UUID.randomUUID()}")).id)
        other = requireNotNull(workspaces.save(Workspace(name = "other-${UUID.randomUUID()}")).id)
    }

    private fun page(name: String, description: String, body: String) = "---\nname: $name\ndescription: $description\n---\n\n$body"

    private fun zipOf(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            files.forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun catalog(workspace: Long, name: String) = catalogs.save(SkillCatalog(workspaceId = workspace, name = name, createdBy = "alice"))

    private fun skill(catalog: SkillCatalog, name: String, key: String, content: String, description: String? = "What it is for", enabled: Boolean = true) =
        skills.save(AgentSkill(workspaceId = catalog.workspaceId, catalogId = requireNotNull(catalog.id), name = name, key = key, description = description, content = content, enabled = enabled, lastModifiedBy = "bob"))

    private fun heldIn(workspace: Long, catalog: String): List<AgentSkill> =
        skills.findByCatalogId(requireNotNull(catalogs.findByWorkspaceIdAndName(workspace, catalog)!!.id)).sortedBy { it.key }

    private fun everything(workspace: Long): Map<SkillCatalog, List<AgentSkill>> =
        catalogs.findByWorkspaceIdOrderByNameAsc(workspace).associateWith { skills.findByCatalogId(requireNotNull(it.id)).sortedBy { skill -> skill.key } }

    private fun statuses(plan: SkillImportPlan) = plan.catalogs.flatMap { it.skills }.associate { it.name to it.status }

    /** A Claude skills folder as somebody would zip it: three skills, one with files beside it and fields Orknux has no place for. */
    private fun claudeFolder() = zipOf(
        "skills/rotate-keys/SKILL.md" to "---\nname: rotate-keys\ndescription: Rotate the signing keys. Use when: a key is due or leaked\nlicense: MIT\nallowed-tools: Bash, Write\nmetadata:\n  author: ola\n  version: \"1.2\"\ncolour: teal\n---\n\n# Rotating keys\n\nRun `python scripts/rotate.py`.\n",
        "skills/rotate-keys/scripts/rotate.py" to "print('rotated')",
        "skills/rotate-keys/references/policy.md" to "# Policy",
        "skills/rotate-keys/assets/logo.png" to "png",
        "skills/pdf2/SKILL.md" to "\uFEFF---\r\nname: pdf2\r\ndescription: >\r\n  Fill in PDF forms,\r\n  and read them.\r\n---\r\n\r\nUse the form tool.\r\n",
        "skills/No Header Name/SKILL.md" to "---\ndescription: Answer in a thread\n---\n\nAlways reply in the thread.\n",
        "skills/.DS_Store" to "junk",
    )

    @Test
    fun `the archive holds a folder per catalog and a file per skill, called by its id and holding its page as written`() {
        val guides = catalog(mine, "Guides: main")
        val review = skill(guides, "Code review", "code-review", page("Code review", "How to review", "# Review\n\nRead it twice."))
        skill(guides, "Threads", "threads", page("Threads", "Where to answer", "Answer in the thread.\n"))

        val files = LinkedHashMap<String, String>()
        ZipInputStream(SkillExportAPI.zip(everything(mine)).inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertThat(files.keys).containsExactly("Guides- main/", "Guides- main/code-review.md", "Guides- main/threads.md")
        assertThat(files["Guides- main/code-review.md"]).isEqualTo(review.content + "\n")
        assertThat(files["Guides- main/threads.md"]).endsWith("Answer in the thread.\n").doesNotEndWith("\n\n")
    }

    @Test
    fun `the csv has a row per skill, quoted, and a page - which opens with hyphens - is kept from running as a formula`() {
        val guides = catalog(mine, "Guides")
        skill(guides, "Code review", "code-review", page("Code review", "How to review", "Say \"why\", not what"), enabled = false)

        val text = SkillExportAPI.csv(everything(mine)).toString(Charsets.UTF_8)
        assertThat(text).startsWith("\uFEFF\"catalog\",\"key\",\"name\",\"description\",\"enabled\",\"content\",\"modified\",\"modified_by\"\r\n")
        assertThat(text).contains("\"Guides\",\"code-review\",\"Code review\",\"What it is for\",\"false\",\"'---\nname: Code review\n")
        assertThat(text).contains("Say \"\"why\"\", not what")
    }

    @Test
    fun `what one workspace exports another imports as the same skills, from the zip and from the csv`() {
        val guides = catalog(mine, "Guides")
        val house = catalog(mine, "House rules")
        skill(guides, "Code review", "code-review", page("Code review", "How to review: twice", "# Review\n\n- read it\n- =SUM(A1), \"quoted\""))
        skill(guides, "Threads", "threads-kept", page("Threads", "Where to answer", "Answer in the thread."), enabled = false)
        skill(house, "Tone", "tone", page("Tone", "How we write", "Plainly."))
        val exported = everything(mine)

        for ((file, bytes) in listOf("everything.zip" to SkillExportAPI.zip(exported), "everything.csv" to SkillExportAPI.csv(exported))) {
            val into = requireNotNull(workspaces.save(Workspace(name = "copy-${UUID.randomUUID()}")).id)
            val done = imports.import(into, null, file, bytes, "alice")

            assertThat(done.importable).isTrue()
            assertThat(listOf(done.found, done.created, done.updated, done.unchanged)).containsExactly(3, 3, 0, 0)
            assertThat(catalogs.findByWorkspaceIdOrderByNameAsc(into).map { it.name }).containsExactly("Guides", "House rules")
            for ((catalog, inside) in exported) {
                val copied = heldIn(into, catalog.name)
                assertThat(copied.map { it.key }).describedAs(file).isEqualTo(inside.map { it.key })
                assertThat(copied.map { it.name }).isEqualTo(inside.map { it.name })
                assertThat(copied.map { it.content }).isEqualTo(inside.map { it.content })
                assertThat(copied.all { SkillFormat.check(it.content).valid }).isTrue()
                assertThat(copied.all { it.lastModifiedBy == "alice" }).isTrue()
            }
            // The page's header is what a .zip carries; the sheet carries the columns as well.
            assertThat(heldIn(into, "Guides").map { it.description }).isEqualTo(
                if (file.endsWith(".csv")) listOf("What it is for", "What it is for") else listOf("How to review: twice", "Where to answer"),
            )
            assertThat(heldIn(into, "Guides").map { it.enabled }).isEqualTo(if (file.endsWith(".csv")) listOf(true, false) else listOf(true, true))

            // And importing it again changes nothing.
            val again = imports.import(into, null, file, bytes, "alice")
            assertThat(listOf(again.created, again.updated, again.unchanged)).containsExactly(0, 0, 3)
        }
    }

    @Test
    fun `an import adds what is new, updates what differs keeping what it said as a version, and leaves the same alone`() {
        val guides = catalog(mine, "Guides")
        val review = skill(guides, "Code review", "code-review", page("Code review", "How to review", "Read it once."))
        val threads = skill(guides, "Threads", "threads", page("Threads", "Where to answer", "Answer in the thread."))
        val file = zipOf(
            "Guides/code-review.md" to page("Code review", "How to review, properly", "Read it twice."),
            // The same page, with a Windows editor's line endings and a blank line at its end: it says the same.
            "Guides/threads.md" to threads.content.replace("\n", "\r\n") + "\r\n\r\n",
            "Guides/tone.md" to page("Tone", "How we write", "Plainly."),
        )

        val plan = imports.plan(mine, "Guides", "Guides.zip", file)
        assertThat(statuses(plan)).isEqualTo(mapOf("Code review" to SkillImportStatus.UPDATE, "Threads" to SkillImportStatus.UNCHANGED, "Tone" to SkillImportStatus.NEW))
        assertThat(plan.catalogs.single().exists).isTrue()
        // A preview writes nothing.
        assertThat(heldIn(mine, "Guides").map { it.content }).containsExactly(review.content, threads.content)

        val done = imports.import(mine, "Guides", "Guides.zip", file, "alice")
        assertThat(statuses(done)).isEqualTo(statuses(plan))
        val held = heldIn(mine, "Guides").associateBy { it.key }
        assertThat(held.getValue("code-review").content).contains("Read it twice.")
        assertThat(held.getValue("code-review").description).isEqualTo("How to review, properly")
        assertThat(held.getValue("code-review").lastModifiedBy).isEqualTo("alice")
        assertThat(held.getValue("threads").lastModifiedBy).isEqualTo("bob")
        assertThat(held.getValue("tone").name).isEqualTo("Tone")
        assertThat(revisions.findAll().filter { it.kind == ComponentRevisionKind.SKILL && it.componentId == review.id }.map { it.snapshot })
            .singleElement().asString().contains("Read it once.")
        assertThat(audits.findAll().filter { it.workspaceId == mine }.map { it.message }).contains("Skill catalog Guides imported: 1 added, 1 updated")
    }

    @Test
    fun `one skill that cannot be imported imports nothing, and the refusal names the file`() {
        catalog(mine, "Guides")
        val file = zipOf(
            "Guides/tone.md" to page("Tone", "How we write", "Plainly."),
            "Guides/broken.md" to "---\nname: Broken\n---\n\nNo description at all.",
        )

        val plan = imports.plan(mine, "Guides", "Guides.zip", file)
        assertThat(plan.importable).isFalse()
        val broken = plan.catalogs.single().skills.single { it.status == SkillImportStatus.REFUSED }
        assertThat(broken.file).isEqualTo("Guides/broken.md")
        assertThat(broken.reason).contains("no description")

        assertThatThrownBy { imports.import(mine, "Guides", "Guides.zip", file, "alice") }
            .isInstanceOf(SkillImportRefusedException::class.java)
            .hasMessageContaining("Guides/broken.md").hasMessageContaining("no description")
        assertThat(heldIn(mine, "Guides")).isEmpty()

        // A CSV names the row.
        val sheet = "name,content\r\n\"Tone\",\"${page("Tone", "How we write", "Plainly.")}\"\r\n\"Empty\",\"---\nname: Empty\ndescription: Nothing under it\n---\n\"\r\n"
        assertThatThrownBy { imports.import(mine, "Guides", "skills.csv", sheet.toByteArray(), "alice") }
            .hasMessageContaining("row 3").hasMessageContaining("no body")
        assertThat(heldIn(mine, "Guides")).isEmpty()
    }

    @Test
    fun `a skill of the same name in another catalog is refused rather than moved or overwritten`() {
        val guides = catalog(mine, "Guides")
        val held = skill(guides, "Tone", "tone", page("Tone", "How we write", "Plainly."))

        val plan = imports.plan(mine, null, "House rules.zip", zipOf("House rules/SKILL.md" to page("Tone", "Another tone", "Loudly.")))
        val refused = plan.catalogs.single().skills.single()
        assertThat(plan.catalogs.single().name).isEqualTo("House rules")
        assertThat(plan.catalogs.single().exists).isFalse()
        assertThat(refused.status).isEqualTo(SkillImportStatus.REFUSED)
        assertThat(refused.reason).contains("already in the catalog Guides")
        assertThat(skills.findById(requireNotNull(held.id)).get().content).contains("Plainly.")
    }

    @Test
    fun `a new skill whose id is held by another gets the next free one, and is told so`() {
        val guides = catalog(mine, "Guides")
        skill(guides, "Review of code", "review", page("Review of code", "How to review", "Read it."))

        // Named differently, and its file - so its id - is the held one's: in another workspace's export it was `review`.
        val plan = imports.plan(mine, "Imported", "Imported.zip", zipOf("Imported/Review.md" to page("Peer review", "How to review a peer", "Kindly.")))
        // The id names the skill here, so it is the same skill - in another catalog, which is refused.
        assertThat(plan.catalogs.single().skills.single().reason).contains("Review of code").contains("already in the catalog Guides")

        // With no id of its own, a name whose id is taken is given the next one.
        val claude = imports.import(mine, "Imported", "SKILL.md", page("review", "How to review a peer", "Kindly.").toByteArray(), "alice")
        val made = claude.catalogs.single().skills.single()
        assertThat(made.status).isEqualTo(SkillImportStatus.NEW)
        assertThat(made.key).isEqualTo("review-b")
        assertThat(made.warnings).anyMatch { it.contains("review-b") }
    }

    @Test
    fun `a zip of a Claude skills folder imports every skill in it, each a well-formed page with its body intact`() {
        val done = imports.import(mine, null, "my-skills.zip", claudeFolder(), "alice")

        assertThat(done.dialect).isEqualTo("Claude")
        assertThat(done.catalogs.single().name).isEqualTo("my-skills")
        assertThat(listOf(done.found, done.created)).containsExactly(3, 3)
        val held = heldIn(mine, "my-skills").associateBy { it.name }
        assertThat(held.keys).containsExactlyInAnyOrder("rotate-keys", "pdf2", "No Header Name")
        assertThat(held.values.all { SkillFormat.check(it.content).valid }).isTrue()

        val rotate = held.getValue("rotate-keys")
        assertThat(rotate.key).isEqualTo("rotate-keys")
        // An unquoted colon is not YAML, and is what Claude descriptions are full of: read anyway, whole.
        assertThat(rotate.description).isEqualTo("Rotate the signing keys. Use when: a key is due or leaked")
        assertThat(rotate.content).startsWith("---\nname: rotate-keys\ndescription: Rotate the signing keys. Use when: a key is due or leaked\n---\n\n# Rotating keys\n\nRun `python scripts/rotate.py`.\n")

        // A folded description, a byte-order mark and CRLF: one line, and an id without the digit an Orknux id cannot hold.
        val pdf = held.getValue("pdf2")
        assertThat(pdf.description).isEqualTo("Fill in PDF forms, and read them.")
        assertThat(pdf.key).isEqualTo("pdf")
        assertThat(pdf.content).doesNotContain("\r").doesNotContain("\uFEFF").contains("\n\nUse the form tool.")
        assertThat(done.catalogs.single().skills.single { it.name == "pdf2" }.warnings).anyMatch { it.contains("its id here is pdf") }

        // No name in the header: its folder's, and said.
        assertThat(held.getValue("No Header Name").key).isEqualTo("no-header-name")
        assertThat(done.catalogs.single().skills.single { it.name == "No Header Name" }.warnings).anyMatch { it.contains("named after its folder") }

        // The same folder again: nothing to do.
        val again = imports.plan(mine, "my-skills", "my-skills.zip", claudeFolder())
        assertThat(listOf(again.created, again.updated, again.unchanged)).containsExactly(0, 0, 3)
        assertThat(audits.findAll().filter { it.workspaceId == mine }.map { it.message }).contains("Skill catalog my-skills imported from Claude: 3 added, 0 updated")
    }

    @Test
    fun `the files beside SKILL md and the fields Orknux has no place for are reported, in the plan and in the page`() {
        val plan = imports.plan(mine, null, "my-skills.zip", claudeFolder())
        val rotate = plan.catalogs.single().skills.single { it.name == "rotate-keys" }

        assertThat(rotate.dropped).containsExactly("assets/logo.png", "references/policy.md", "scripts/rotate.py")
        assertThat(rotate.droppedCount).isEqualTo(3)
        assertThat(rotate.recorded).containsExactly(
            "license: MIT",
            "allowed-tools: Bash, Write - not applied: Orknux grants tools per agent, not per skill",
            "metadata: author: ola, version: 1.2",
            "colour: teal",
        )
        assertThat(plan.catalogs.single().skills.single { it.name == "pdf2" }.dropped).isEmpty()

        imports.import(mine, null, "my-skills.zip", claudeFolder(), "alice")
        val page = heldIn(mine, "my-skills").single { it.name == "rotate-keys" }.content
        assertThat(page).contains("## Imported from Claude\n\n- license: MIT\n- allowed-tools: Bash, Write - not applied")
        assertThat(page).contains("## Files in the Claude folder that were not imported")
        assertThat(page).endsWith("- `assets/logo.png`\n- `references/policy.md`\n- `scripts/rotate.py`")
        // A skill with nothing beside it and nothing extra gets neither section.
        assertThat(heldIn(mine, "my-skills").single { it.name == "pdf2" }.content).doesNotContain("Imported from Claude").doesNotContain("not imported")
    }

    @Test
    fun `allowed-tools changes nothing about what any agent can do`() {
        val granted = catalog(mine, "my-skills")
        val agent = agents.save(Agent(workspaceId = mine, name = "Desk", type = AgentType.LLM).also { it.skillCatalogs = mutableListOf(granted.name) })
        val bystander = agents.save(Agent(workspaceId = mine, name = "Bystander", type = AgentType.LLM))
        fun seen() = listOf(agent, bystander).map { mapper.writeValueAsString(agentApi.agent(requireNotNull(it.id))) }
        val before = seen()
        val toolsBefore = tools.findByWorkspaceId(mine, Pageable.unpaged()).content.map { it.name }

        // Into the very catalog the agent is granted, which is the most an import could reach.
        val done = imports.import(mine, granted.name, "my-skills.zip", claudeFolder(), "alice")

        assertThat(done.created).isEqualTo(3)
        assertThat(seen()).isEqualTo(before)
        assertThat(tools.findByWorkspaceId(mine, Pageable.unpaged()).content.map { it.name }).isEqualTo(toolsBefore)
        assertThat(agents.findById(requireNotNull(agent.id)).get().skillCatalogs).containsExactly(granted.name)
        // It is recorded, in words that say it was not applied, and nowhere but the page.
        val rotate = heldIn(mine, granted.name).single { it.name == "rotate-keys" }
        assertThat(rotate.content.lines().filter { it.contains("allowed-tools") }).containsExactly("- allowed-tools: Bash, Write - not applied: Orknux grants tools per agent, not per skill")
        assertThat(rotate.content.substringBefore("\n---\n\n")).doesNotContain("allowed-tools")
    }

    @Test
    fun `a Claude skill with no description, no body or no header is refused with the reason, and a single SKILL md passes`() {
        fun reason(text: String) = imports.plan(mine, "Imported", "SKILL.md", text.toByteArray()).catalogs.single().skills.single().reason

        assertThat(reason("---\nname: quiet\n---\n\nDoes things.")).contains("no description")
        assertThat(reason("---\nname: quiet\ndescription: Says nothing\n---\n")).contains("no body")
        assertThat(reason("# Just notes\n\nNo header.")).contains("does not open with a --- header")
        assertThatThrownBy { imports.import(mine, "Imported", "SKILL.md", "---\nname: quiet\n---\n\nDoes things.".toByteArray(), "alice") }
            .hasMessageContaining("SKILL.md").hasMessageContaining("no description")
        assertThat(catalogs.findByWorkspaceIdAndName(mine, "Imported")).isNull()

        // With no catalog named, a lone SKILL.md makes one named after the skill - not one called SKILL.
        val done = imports.import(mine, null, "SKILL.md", "---\nname: answering\ndescription: Answer in threads\n---\n\nReply in the thread.".toByteArray(), "alice")
        assertThat(done.catalogs.single().name).isEqualTo("answering")
        assertThat(heldIn(mine, "answering").single().key).isEqualTo("answering")

        // A description longer than the list keeps: whole in the page, shortened where agents are shown it, and said.
        val long = "Use this when " + "the user asks about rotating keys, ".repeat(20)
        val plan = imports.import(mine, "answering", "SKILL.md", "---\nname: long-one\ndescription: $long\n---\n\nBody.".toByteArray(), "alice")
        val made = heldIn(mine, "answering").single { it.name == "long-one" }
        assertThat(made.description).hasSizeLessThanOrEqualTo(SkillFiles.DESCRIPTION_MAX).endsWith("…").startsWith("Use this when the user asks")
        assertThat(made.content).contains("description: ${long.trim()}\n")
        assertThat(plan.catalogs.single().skills.single().warnings).anyMatch { it.contains("${long.trim().length} characters") }
    }

    @Test
    fun `slash commands and subagents are not skills - said beside the skills, and said plainly where there is nothing else`() {
        val mixed = zipOf(
            ".claude/skills/tone/SKILL.md" to page("tone", "How we write", "Plainly."),
            ".claude/commands/deploy.md" to "---\ndescription: Deploy it\n---\n\nRun the deploy.",
            ".claude/commands/ops/restart.md" to "Restart the service.",
            ".claude/agents/reviewer.md" to "---\nname: reviewer\ndescription: Reviews code\ntools: Read, Grep\n---\n\nYou review code.",
            ".claude/settings.json" to "{}",
        )
        val plan = imports.plan(mine, null, "dot-claude.zip", mixed)
        assertThat(plan.catalogs.single().skills.map { it.name }).containsExactly("tone")
        assertThat(plan.notes).anyMatch { it.contains("2 Claude slash commands and 1 subagent are not skills") }
        assertThat(plan.notes).anyMatch { it.contains("1 file outside any skill's folder was not imported: .claude/settings.json") }

        val only = zipOf(
            "commands/deploy.md" to "---\ndescription: Deploy it\n---\n\nRun the deploy.",
            "commands/ship.md" to "Ship it.",
            "agents/reviewer.md" to "---\nname: reviewer\ndescription: Reviews code\nmodel: sonnet\n---\n\nYou review code.",
        )
        assertThatThrownBy { imports.plan(mine, null, "claude.zip", only) }
            .isInstanceOf(SkillImportRefusedException::class.java)
            .hasMessageContaining("2 Claude slash commands and 1 subagent and no skills")

        // A catalog that happens to be called agents, holding skills, is a catalog.
        val catalog = imports.plan(mine, null, "agents.zip", zipOf("agents/tone.md" to page("Tone", "How we write", "Plainly.")))
        assertThat(catalog.catalogs.single().name).isEqualTo("agents")
        assertThat(catalog.catalogs.single().skills.single().status).isEqualTo(SkillImportStatus.NEW)
    }

    @Test
    fun `a file of several catalogs goes into each of its own, or into the one named, and one that holds nothing is refused whole`() {
        val several = zipOf(
            "Guides/tone.md" to page("Tone", "How we write", "Plainly."),
            "House rules/threads.md" to page("Threads", "Where to answer", "In the thread."),
        )
        assertThat(imports.plan(mine, null, "all.zip", several).catalogs.map { it.name }).containsExactly("Guides", "House rules")
        val one = imports.plan(mine, "House rules", "all.zip", several)
        assertThat(one.catalogs.single().skills.map { it.name }).containsExactly("Threads")
        assertThat(one.notes).anyMatch { it.contains("only House rules is imported") }
        assertThatThrownBy { imports.plan(mine, "Elsewhere", "all.zip", several) }.hasMessageContaining("Guides, House rules")

        assertThatThrownBy { imports.plan(mine, null, "pictures.zip", zipOf("a/b.png" to "png")) }.hasMessageContaining("holds no skills")
        assertThatThrownBy { imports.plan(mine, null, "notes.txt", "just, some, text\n1,2,3\n".toByteArray()) }.hasMessageContaining("content column")
        assertThatThrownBy { imports.plan(mine, null, "broken.zip", byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 9, 9, 9)) }
            .isInstanceOf(SkillImportRefusedException::class.java)
    }

    @Test
    fun `the page's doors answer a preview that writes nothing, an import, a refusal in words and the export`() {
        val file = MockMultipartFile("file", "my-skills.zip", "application/zip", claudeFolder())

        val preview = api.preview(mine, file, null)
        assertThat(preview.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((preview.body as SkillImportPlan).created).isEqualTo(3)
        assertThat(catalogs.findByWorkspaceIdOrderByNameAsc(mine)).isEmpty()
        // The answer as the browser reads it.
        val json = mapper.readTree(mapper.writeValueAsString(preview.body))
        assertThat(json.path("dialect").asString()).isEqualTo("Claude")
        assertThat(json.path("importable").asBoolean()).isTrue()
        assertThat(json.path("catalogs").get(0).path("exists").asBoolean()).isFalse()
        assertThat(json.path("catalogs").get(0).path("skills").get(0).path("status").asString()).isEqualTo("NEW")

        assertThat(api.import(mine, file, null).statusCode).isEqualTo(HttpStatus.OK)
        assertThat(heldIn(mine, "my-skills")).hasSize(3)

        val bad = api.import(mine, MockMultipartFile("file", "SKILL.md", "text/markdown", "---\nname: quiet\n---\n\nDoes things.".toByteArray()), "my-skills")
        assertThat(bad.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat((bad.body as Map<*, *>)["error"].toString()).startsWith("Nothing was imported: SKILL.md: it has no description")
        assertThat(api.preview(mine, MockMultipartFile("file", "x.zip", "application/zip", zipOf("a.png" to "x")), null).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        val id = requireNotNull(catalogs.findByWorkspaceIdAndName(mine, "my-skills")!!.id)
        val zip = api.export(mine, id, null)
        assertThat(zip.headers.getFirst("Content-Disposition")).contains("my-skills.zip")
        assertThat(SkillFiles.read("my-skills.zip", requireNotNull(zip.body)).skills.map { it.key }).containsExactly("no-header-name", "pdf", "rotate-keys")
        assertThat(api.export(mine, null, "csv").headers.contentType.toString()).startsWith("text/csv")
        assertThat(api.export(mine, null, "pdf").statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        // Another workspace's catalog is not this one's to export.
        assertThat(api.export(other, id, null).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(audits.findAll().filter { it.workspaceId == mine }.map { it.message }).contains("Skill catalog my-skills exported as a zip: 3 skills")
    }
}
