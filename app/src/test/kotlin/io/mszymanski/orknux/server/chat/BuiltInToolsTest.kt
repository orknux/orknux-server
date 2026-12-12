package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.mcp.DiagramTools

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.agent.FinishAnswerTools
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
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

/**
 * The server's own tools, switched on the agent's Tools list. Issue #444.
 *
 * Until this, an agent's Tools list showed three of the tools the server
 * brings itself and the round handed out the rest without asking, so the one
 * list somebody reads to see what an agent may do was wrong about most of what
 * it could do. Every built-in is a row now, and the round reads the same list:
 * what is pinned here is that hiding a row is the server withholding the tool -
 * declared to no model, and refused if a model guesses the name anyway - and
 * that a fresh agent starts with all of them, so nothing changes for anybody
 * who never opens the list.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BuiltInToolsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val builtIns: BuiltInTools,
    @Autowired val tools: AgentTools,
    @Autowired val notes: NoteTools,
    @Autowired val agents: AgentRepository,
    @Autowired val sessions: LlmSessionRecorder,
    @Autowired val store: io.mszymanski.orknux.server.llm.LlmSessionStore,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val flagMarks: io.mszymanski.orknux.server.flag.SessionFlagToolMarks,
) {

    /*
     * The flag tools are Admin Settings' to list and mark - off by default,
     * which holds them at Always and leaves their rows out (SessionFlagToolMarksTest).
     * These tests are about built-ins as a family, so the flag tools are let
     * be marked like the rest for their duration and put back after.
     */
    @BeforeEach
    fun flagMarksAdjustable() {
        flagMarks.set(true, "test")
    }

    @AfterEach
    fun flagMarksHeld() {
        flagMarks.set(false, "test")
    }

    private var workspaceId: Long = 0

    @BeforeEach
    fun make() {
        val workspace = workspaces.findByName("built-ins") ?: workspaces.save(Workspace(name = "built-ins"))
        /*
         * Hiding a built-in is the workspace's to allow. Issue #482: the tools
         * the server brings are offered to every agent unless a workspace has
         * said, in as many words, that it will take the risk of taking one
         * away - and these tests are about what happens when it has. The gate
         * itself is pinned below.
         */
        workspace.unsafeBuiltInTools = true
        workspaces.save(workspace)
        workspaceId = requireNotNull(workspace.id)
    }

    /**
     * And the gate: while a workspace has not allowed it, nothing hides.
     *
     * Issue #482. An agent without a clock invents today's date and an agent
     * that cannot say it has finished answers in prose - behaviour nothing here
     * can stand behind, and none of it reads as a missing tool to the person
     * watching. So a save that names no built-in leaves them all offered, on
     * every door: the screen draws those rows fixed, and this is what makes it
     * true for the MCP, a script and an import as well.
     */
    @Test
    fun `an agent may carry as many tools at once as a provider may be set to take`() {
        val id = created("Wide")
        graphQlTester.document("""mutation { updateAgent(id: $id, input: { name: "Wide", maxTools: 200 }) { maxTools } }""").execute()
            .path("updateAgent.maxTools").entity(Int::class.java).isEqualTo(200)
        graphQlTester.document("""mutation { updateAgent(id: $id, input: { name: "Wide", maxTools: 1025 }) { maxTools } }""").execute()
            .errors().expect { it.message?.contains("1024") == true }
    }

    @Test
    fun `a workspace that has not allowed it keeps every built-in offered`() {
        val workspace = requireNotNull(workspaces.findByName("built-ins"))
        workspace.unsafeBuiltInTools = false
        workspaces.save(workspace)
        try {
            val id = created("Fixed")
            graphQlTester.document(
                """mutation { updateAgent(id: $id, input: { name: "Fixed", tools: [] }) { tools } }""",
            ).execute().path("updateAgent.tools").entityList(String::class.java).get()
                .let { held -> assertThat(held).containsAll(BuiltInTools.GRANTED - BuiltInTools.OPTIONAL) }

            assertThat(requireNotNull(agents.findByIdOrNull(id)).hiddenTools)
                .describedAs("nothing is hidden while the workspace has not allowed it, but what may be hidden anyway")
                // And the orknux_* tools that start hidden on every agent, kept as they were.
                .containsExactlyInAnyOrderElementsOf(BuiltInTools.OPTIONAL + io.mszymanski.orknux.server.mcp.OrknuxTools.STARTS_HIDDEN)
        } finally {
            workspace.unsafeBuiltInTools = true
            workspaces.save(workspace)
        }
    }

    /**
     * finish_answer stays Always while the workspace keeps its built-ins fixed.
     *
     * Reported from production: an agent under a ceiling held it at Offer, so
     * it was found rather than carried, and the agent promised to check back
     * and ended without the one thing that brings it back. The form drew the
     * row as Always all along. With the switch on, it is the agent's to demote.
     */
    @Test
    fun `finish_answer stays marked Always unless the workspace allows it otherwise`() {
        val workspace = requireNotNull(workspaces.findByName("built-ins"))
        workspace.unsafeBuiltInTools = false
        workspaces.save(workspace)
        try {
            val id = created("Always finishing")
            graphQlTester.document(
                """mutation { updateAgent(id: $id, input: { name: "Always finishing", maxTools: 10, requiredTools: [] }) { id } }""",
            ).execute()
            assertThat(requireNotNull(agents.findByIdOrNull(id)).requiredTools)
                .describedAs("fixed built-ins: finish_answer is carried whatever the save said")
                .contains(FinishAnswerTools.FINISH)

            workspace.unsafeBuiltInTools = true
            workspaces.save(workspace)
            graphQlTester.document(
                """mutation { updateAgent(id: $id, input: { name: "Always finishing", requiredTools: [] }) { id } }""",
            ).execute()
            assertThat(requireNotNull(agents.findByIdOrNull(id)).requiredTools)
                .describedAs("allowed: the agent may hold it at Offer")
                .doesNotContain(FinishAnswerTools.FINISH)
        } finally {
            workspace.unsafeBuiltInTools = true
            workspaces.save(workspace)
        }
    }

    /**
     * The orknux_* tools are switched one by one, inside the Orknux access grant.
     *
     * Asked for: the grant was all or nothing. A name left out of the save is
     * hidden - not offered, refused if called, and absent from what the form
     * reads back - and the rest are still offered. No unsafe switch needed:
     * hiding one narrows what an agent may do.
     */
    @Test
    fun `one orknux tool can be switched off while the rest stay`() {
        val workspace = requireNotNull(workspaces.findByName("built-ins"))
        workspace.unsafeBuiltInTools = false
        workspaces.save(workspace)
        try {
            val id = created("Reads runs only")
            val names = builtIns.orknuxNames()
            val kept = names - "orknux_run_workflow"
            val list = (BuiltInTools.GRANTED + kept).joinToString(",") { "\"$it\"" }
            val back = graphQlTester.document(
                """mutation { updateAgent(id: $id, input: { name: "Reads runs only", orknuxAccess: true, tools: [$list] }) { tools } }""",
            ).execute().path("updateAgent.tools").entityList(String::class.java).get()
            assertThat(back).contains("orknux_workflows").doesNotContain("orknux_run_workflow")

            val agent = requireNotNull(agents.findByIdOrNull(id))
            val offered = tools.specsFor(agent).map { it.name }
            assertThat(offered).contains("orknux_workflows").doesNotContain("orknux_run_workflow")
            assertThat(agent.hiddenTools).describedAs("the unsafe switch does not gate it").contains("orknux_run_workflow")
        } finally {
            workspace.unsafeBuiltInTools = true
            workspaces.save(workspace)
        }
    }

    /* ------------------------------------------------------ the inventory -- */

    /**
     * One list, read by the form and by the round. Every name the grant list
     * governs is in it, and so is every tool that comes with a wider grant,
     * saying which grant.
     */
    @Test
    fun `the inventory names every built-in and what switches it`() {
        val listed = builtIns.all()

        assertThat(listed.filter { it.governance == BuiltInGovernance.GRANT }.map { it.name })
            .containsExactlyElementsOf(BuiltInTools.GRANTED - BuiltInTools.OPTIONAL)
        assertThat(listed.filter { it.governance == BuiltInGovernance.GRANT_OPTIONAL }.map { it.name })
            .containsExactly(io.mszymanski.orknux.server.rating.RatingTools.RATE, io.mszymanski.orknux.server.rating.RatingTools.REMOVE)
        // The skill tools are switched by name now, like the rest: the server's
        // own skills reach every agent, whatever catalogs it was granted.
        assertThat(listed.filter { it.governance == BuiltInGovernance.SKILL_CATALOGS }).isEmpty()
        assertThat(BuiltInTools.GRANTED).contains("skill_list", "skill_load", "skill_search")
        assertThat(listed.filter { it.governance == BuiltInGovernance.MEMORY_CATALOGS }.map { it.name })
            .containsExactlyInAnyOrder("memory_search", "memory_save", "memory_update", "memory_delete")
        assertThat(listed.filter { it.governance == BuiltInGovernance.ORKNUX_ACCESS }.map { it.name })
            .isNotEmpty
            .allMatch { it.startsWith("orknux_") }
        assertThat(listed.filter { it.governance == BuiltInGovernance.BOX_ACCESS }.map { it.name })
            .contains("orkbox_open", "orkbox_exec", "orkbox_close")
            .allMatch { it.startsWith("orkbox_") }
        // A name once, or the form draws two rows with one control between them.
        assertThat(listed.map { it.name }).doesNotHaveDuplicates()
    }

    /** The same list over the API, which is what the form reads. */
    @Test
    fun `the form reads the inventory over the API`() {
        val names = graphQlTester.document("{ builtInTools { name governance } }")
            .execute()
            .path("builtInTools[*].name").entityList(String::class.java).get()

        assertThat(names).containsAll(BuiltInTools.GRANTED)
        assertThat(names).contains("skill_load", "memory_save")
    }

    /**
     * Each built-in carries a line for the form's hover card, read off what the
     * model is told - so a person hovering a row reads what the agent reads.
     */
    @Test
    fun `a built-in says what it does in one sentence`() {
        val tools = graphQlTester.document("{ builtInTools { name summary } }")
            .execute()
            .path("builtInTools").entityList(Map::class.java).get()
        val said = tools.associate { it["name"] as String to it["summary"] as String? }

        for (name in listOf(ScratchpadTools.WRITE, TimerTools.SET, AgentTools.SAVE_ARTIFACT, DateTools.NOW, "skill_load", "memory_save")) {
            assertThat(said[name]).describedAs(name).isNotBlank()
        }
        assertThat(said[AgentTools.SAVE_ARTIFACT]).describedAs("one sentence, not the model's whole page").doesNotContain(". ")
    }

    @Test
    fun `the first sentence is where the first full stop and a space are`() {
        assertThat(BuiltInToolSummaries.firstSentence("Saves a file.  Then more for the model."))
            .isEqualTo("Saves a file.")
        assertThat(BuiltInToolSummaries.firstSentence("No full stop at all")).isEqualTo("No full stop at all")
        assertThat(BuiltInToolSummaries.firstSentence("Reads v1.2 files.\nMore.")).isEqualTo("Reads v1.2 files.")
    }

    /* ------------------------------------------------------ a fresh agent -- */

    /**
     * On for every one of them, so an agent made today is offered exactly what
     * one made yesterday was, with the browser besides, and Always for all but the ones that start at
     * Offer - which a tool limit leaves to be found. The three switches that
     * were columns read as they always did.
     */
    @Test
    fun `a fresh agent starts with every built-in on, Always but the ones that start at Offer`() {
        val id = created("Fresh")

        graphQlTester.document("{ agent(id: $id) { tools requiredTools artifactAccess finishAccess pictureLinkAccess } }")
            .execute()
            // And the person's Chrome, the one reaching built-in a new agent is given (STARTS_GRANTED), listed first as its own grant.
            .path("agent.tools").entityList(String::class.java)
            .containsExactly(*(BuiltInTools.STARTS_GRANTED + BuiltInTools.GRANTED).toTypedArray())
            .path("agent.requiredTools").entityList(String::class.java).containsExactly(*BuiltInTools.startingAlways().toTypedArray())
            .path("agent.artifactAccess").entity(Boolean::class.java).isEqualTo(true)
            .path("agent.finishAccess").entity(Boolean::class.java).isEqualTo(true)
            .path("agent.pictureLinkAccess").entity(Boolean::class.java).isEqualTo(true)
    }

    /**
     * Which start at Offer, as asked for: rating, pictures, MIDI and the format
     * readers past the basic two, which stay Always because the note on an
     * attached PDF or spreadsheet names them. Every name is a real built-in.
     */
    @Test
    fun `the ones that start at Offer are the rating, picture, midi and less basic reading tools`() {
        assertThat(BuiltInTools.GRANTED).containsAll(BuiltInTools.STARTS_OFFERED)
        assertThat(BuiltInTools.STARTS_OFFERED).contains(
            "rate_session", "remove_session_rating", "picture_view", "svg_draw", "svg_toPng", "pdf_toPng",
            "midi_read", "midi_write", "midi_render", "svg_read", "svg_measure", "xml_query", "pdf_search", "sqlite_tables", "sqlite_query",
        )
        assertThat(BuiltInTools.startingAlways()).contains("pdf_read", "sheet_read", "finish_answer", "note_to_self", "save_artifact")
        assertThat(BuiltInTools.STARTS_OFFERED).doesNotContain("pdf_read", "sheet_read", "finish_answer")
        // And every orknux_* and orkbox_* tool, by family rather than by list.
        assertThat(builtIns.orknuxNames()).allMatch(BuiltInTools::startsOffered)
        assertThat(io.mszymanski.orknux.server.box.BoxTools.SPECS.map { it.name }).allMatch(BuiltInTools::startsOffered)
        graphQlTester.document("{ builtInTools { name startsOffered } }").execute()
            .path("builtInTools[?(@.startsOffered == true)].name").entityList(String::class.java)
            .contains("rate_session", "orknux_news", "orkbox_exec")
            .doesNotContain("pdf_read", "note_to_self")
    }

    /**
     * The tools that answer a question about a large file without reading it
     * whole - chat 981 - reach a new agent, at Offer: found under a tool limit,
     * and carried without one.
     */
    @Test
    fun `a fresh agent is offered the questions about a file, at Offer`() {
        val asking = listOf(
            io.mszymanski.orknux.server.embedded.XmlCapability.QUERY_TOOL,
            io.mszymanski.orknux.server.embedded.SvgCapability.MEASURE_TOOL,
            io.mszymanski.orknux.server.embedded.PdfCapability.SEARCH_TOOL,
        )
        val id = created("Asking")

        graphQlTester.document("{ agent(id: $id) { tools requiredTools } }")
            .execute()
            .path("agent.tools").entityList(String::class.java).contains(*asking.toTypedArray())
            .path("agent.requiredTools").entityList(String::class.java).doesNotContain(*asking.toTypedArray())

        val agent = requireNotNull(agents.findByIdOrNull(id))
        assertThat(tools.offeringFor(agent).core.map { it.name }).containsAll(asking)
        val capped = requireNotNull(agents.findByIdOrNull(id)).also { it.maxTools = 10 }
        assertThat(tools.offeringFor(capped).searchable.map { it.name }).containsAll(asking)
        assertThat(tools.offeringFor(capped).core.map { it.name }).doesNotContainAnyElementsOf(asking).contains("pdf_read")
    }

    /**
     * The booleans still work as switches on the list, for a caller written
     * against them: off takes the name out, and reads back as off.
     */
    @Test
    fun `the old switches move the names on the list`() {
        val id = created("Switched")

        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "Switched", finishAccess: false, artifactAccess: false }) {
                 tools requiredTools finishAccess artifactAccess pictureLinkAccess } }""",
        ).execute()
            .path("updateAgent.finishAccess").entity(Boolean::class.java).isEqualTo(false)
            .path("updateAgent.artifactAccess").entity(Boolean::class.java).isEqualTo(false)
            .path("updateAgent.pictureLinkAccess").entity(Boolean::class.java).isEqualTo(true)
            .path("updateAgent.tools").entityList(String::class.java)
            .doesNotContain("finish_answer", "save_artifact", "base64_encode", "base64_decode")
            .path("updateAgent.requiredTools").entityList(String::class.java).doesNotContain("finish_answer")

        // And the list is the other door onto the same switch.
        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "Switched", tools: ["finish_answer"] }) { finishAccess requiredTools } }""",
        ).execute()
            .path("updateAgent.finishAccess").entity(Boolean::class.java).isEqualTo(true)
            // A grant taken away takes its Always mark with it, sent or not.
            .path("updateAgent.requiredTools").entityList(String::class.java).hasSize(0)
    }

    /* ------------------------------------------------- hiding one withholds it */

    /**
     * The lent tools go through the agent's grants once, where the round takes
     * the shed: a note hidden on the agent's page is neither declared nor
     * answered, and the lender never learns about grants.
     */
    @Test
    fun `a hidden note_to_self is neither declared nor answered`() {
        val session = sessions.open(workspaceId, "test", "built-ins-${System.nanoTime()}")
        val shed = requireNotNull(notes.shed(session, "Responder"))

        val hiding = agent(tools = BuiltInTools.GRANTED - NoteTools.NOTE)
        val lent = requireNotNull(BuiltInTools.lentTo(hiding, shed))
        assertThat(lent.specs()).isEmpty()
        assertThat(lent.handles(NoteTools.NOTE)).isFalse()

        // And the round's own tools refuse the name as one that does not exist,
        // which for this agent is the truth.
        val refused = tools.run(hiding, ToolCall("1", NoteTools.NOTE, """{"note":"Steps 1-6 done."}"""))
        assertThat(refused).contains("There is no tool called note_to_self")

        val showing = agent(tools = BuiltInTools.GRANTED)
        val offered = requireNotNull(BuiltInTools.lentTo(showing, shed))
        assertThat(offered.specs().map { it.name }).containsExactly(NoteTools.NOTE)
        assertThat(offered.handles(NoteTools.NOTE)).isTrue()
        assertThat(offered.run(ToolCall("1", NoteTools.NOTE, """{"note":"Steps 1-6 done."}"""))).contains("\"written\":true")
    }

    /**
     * What a shed lends is in the list of the agent's tools, marked. Issue #546:
     * the list said a tool not in it is not one you have, and zip_files - lent
     * with the scratchpads - was never in it.
     */
    @Test
    fun `a lent tool is merged into the one list of tools, marked loaded or load it first`() {
        val session = sessions.open(workspaceId, "test", "built-ins-${System.nanoTime()}")
        val shed = requireNotNull(notes.shed(session, "Responder"))
        val nl = 10.toChar().toString()
        val briefing = listOf(
            "These are the tools you have.",
            "- agent_asks (loaded): Lists the agents you asked",
            "- web_search (load it first): Searches the web",
            "",
            "Something after the list.",
        ).joinToString(nl)

        val found = agent(tools = BuiltInTools.GRANTED, required = emptyList(), ceiling = 10)
        val lent = requireNotNull(BuiltInTools.lentTo(found, shed)).specs()
        // Marked by what the turn carries: agent_asks is, the lent note and web_search are behind the search.
        val merged = requireNotNull(BuiltInTools.listed(briefing, lent, setOf("agent_asks"), hunting = true)).split(nl)
        assertThat(merged).containsSubsequence(
            "- agent_asks (loaded): Lists the agents you asked",
            merged.first { it.startsWith("- note_to_self (load it first)") },
            "- web_search (load it first): Searches the web",
            "",
            "Something after the list.",
        )
        assertThat(merged.joinToString(nl)).doesNotContain("These are yours too")

        assertThat(BuiltInTools.listed(briefing, lent, setOf("agent_asks", "note_to_self"), hunting = true))
            .contains("- note_to_self (loaded)")
        // Nothing to find, nothing marked to load: the mark is what the request carries, not a guess at it.
        assertThat(BuiltInTools.listed(briefing, lent, setOf("agent_asks", "web_search"), hunting = false))
            .contains("- web_search (loaded)").doesNotContain("(load it first)")
        // And one the array does not carry, with nothing to find, came after it: called through tool_run.
        assertThat(BuiltInTools.listed(briefing, lent, setOf("agent_asks"), hunting = false))
            .contains("- web_search (" + BuiltInTools.THROUGH_RUN + ")").doesNotContain("(load it first)")
    }

    /**
     * The picture behind a key, shown to the model. Issue #561: a screenshot
     * reached a model as a key and nothing turned it back into a picture.
     */
    @Test
    fun `picture_view shows a picture a key holds, and says so for text or nothing`() {
        val session = sessions.open(workspaceId, "test", "view-${System.nanoTime()}")
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        store.put(session, "shot.png", "\"" + png + "\"", io.mszymanski.orknux.workflow.script.StoredKind("image/png", true))
        store.put(session, "page.html", "\"<h1>x</h1>\"", io.mszymanski.orknux.workflow.script.StoredKind("text/html", false))
        val agent = agent(tools = BuiltInTools.GRANTED)
        assertThat(tools.specsFor(agent).map { it.name }).contains(AgentTools.VIEW)

        fun view(key: String) = tools.run(agent, ToolCall("1", AgentTools.VIEW, """{"contentKey":"$key"}"""), session)
        val seen = view("shot.png")
        assertThat(AgentTools.pictureIn(seen)).isNotNull()
        assertThat(seen).contains("\"pictureType\":\"image/png\"")
        assertThat(view("page.html")).contains("holds text")
        assertThat(view("nothing")).contains("Nothing in this session")
    }

    /** A shed's own names - `task_done`, the chat's drawing - are not the list's to switch. */
    @Test
    fun `a name the list does not govern passes through`() {
        val bare = agent(tools = emptyList())
        assertThat(BuiltInTools.granted(bare, "task_done")).isTrue()
        assertThat(BuiltInTools.granted(bare, "jira_search")).isTrue()
        assertThat(BuiltInTools.granted(bare, FinishAnswerTools.FINISH)).isFalse()
    }

    /**
     * The same rule for the built-ins the round offers itself rather than
     * borrows: saving a file is on the list, and off the list it is not offered.
     */
    @Test
    fun `a hidden save_artifact is not offered, and a shown one is`() {
        val hiding = agent(tools = BuiltInTools.GRANTED - AgentTools.ARTIFACT_TOOL_NAMES)
        assertThat(tools.specsFor(hiding).map { it.name }).doesNotContain(AgentTools.SAVE_ARTIFACT)

        val showing = agent(tools = BuiltInTools.GRANTED)
        assertThat(tools.specsFor(showing).map { it.name }).contains(AgentTools.SAVE_ARTIFACT, AgentTools.BASE64_ENCODE)
    }

    /**
     * Under a ceiling a built-in left at Offer is found like any other tool,
     * and one marked Always is carried. Without a ceiling nothing is found.
     */
    @Test
    fun `under a ceiling a built-in is carried or found per its Always mark`() {
        val pinned = agent(tools = BuiltInTools.GRANTED, required = listOf(AgentTools.SAVE_ARTIFACT), ceiling = 10)
        val held = tools.offeringFor(pinned)
        assertThat(held.core.map { it.name }).contains(AgentTools.SAVE_ARTIFACT)
        assertThat(held.searchable.map { it.name }).contains(AgentTools.BASE64_ENCODE)
        assertThat(BuiltInTools.carried(pinned, NoteTools.NOTE)).isFalse()
        assertThat(BuiltInTools.carried(pinned, AgentTools.SAVE_ARTIFACT)).isTrue()

        val uncapped = agent(tools = BuiltInTools.GRANTED, required = emptyList(), ceiling = null)
        assertThat(tools.offeringFor(uncapped).core.map { it.name }).contains(AgentTools.SAVE_ARTIFACT, AgentTools.BASE64_ENCODE)
        assertThat(BuiltInTools.carried(uncapped, NoteTools.NOTE)).isTrue()
    }

    private fun created(name: String): Long {
        agents.findByWorkspaceIdAndName(workspaceId, name)?.let { agents.delete(it) }
        return graphQlTester.document(
            // Without the orknux_* grant a new agent now starts with: these tests are about the built-ins,
            // and that default is AgentAPITest's to hold.
            """mutation { createAgent(input: { carryAllTools: true, workspaceId: $workspaceId, name: "$name", type: LLM, orknuxAccess: false }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
    }

    /**
     * An agent as the round sees it, never saved: the rule is about the row's
     * lists, not the database.
     *
     * `tools` is what the agent holds, said the way the screen says it - and
     * turned into what the row keeps, which since #455 is the built-ins it does
     * *not* hold. The same translation the door makes, so a test that says
     * "this agent has all but the note" reads as one.
     */
    private fun agent(tools: List<String>, required: List<String> = tools, ceiling: Int? = null) = Agent(
        workspaceId = workspaceId,
        name = "Scratch",
        type = AgentType.LLM,
        tools = tools.filterNot { BuiltInTools.switchable(it) }.toMutableList(),
        hiddenTools = BuiltInTools.hiddenBy(tools),
        requiredTools = required.toMutableList(),
        maxTools = ceiling,
    )

    /* ---------------------------------------- a built-in nobody has judged -- */

    /**
     * The case the list of grants got wrong, and the reason for #455.
     *
     * A row that says nothing about a built-in - an agent made before the name
     * existed, or by a door that never heard of it - holds it. Under the old
     * rule the answer was no, so a built-in shipped in a later release would
     * have arrived switched off on every agent in every installation, silently,
     * and the only cure would have been another migration.
     */
    @Test
    fun `a built-in nobody has hidden is offered, whatever the row says`() {
        val quiet = Agent(workspaceId = workspaceId, name = "Quiet", type = AgentType.LLM)

        BuiltInTools.GRANTED.forEach { name ->
            assertThat(BuiltInTools.granted(quiet, name)).describedAs(name).isTrue()
            assertThat(BuiltInTools.carried(quiet, name)).describedAs(name).isTrue()
        }
        assertThat(quiet.finishAccess).isTrue()
        assertThat(quiet.artifactAccess).isTrue()
        assertThat(quiet.pictureLinkAccess).isTrue()
        // `ask_agent` waits on a grant of its own - agents to ask - and says
        // nothing about this rule either way. `find_connections` does not: it
        // is offered holding no connection at all, and says so when asked.
        assertThat(tools.offeringFor(quiet).core.map { it.name })
            .contains(AgentTools.SAVE_ARTIFACT, AgentTools.BASE64_ENCODE, ConnectionTools.FIND)

        // And one deliberately hidden is still hidden, which is the whole of
        // the other half of the rule.
        val hiding = agent(tools = BuiltInTools.GRANTED - NoteTools.NOTE)
        assertThat(BuiltInTools.granted(hiding, NoteTools.NOTE)).isFalse()
        assertThat(BuiltInTools.granted(hiding, DateTools.NOW)).isTrue()
    }

    /**
     * What the screen is shown is what the screen sent, and what is stored is
     * the other half of it. A save that names no built-in hides them all -
     * which is what "these are its tools" has always meant - and naming one
     * again brings it back.
     */
    @Test
    fun `the API keeps the list the form sends, and stores what is hidden`() {
        val id = created("Stored")

        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "Stored", tools: ["note_to_self", "current_time"] }) { tools } }""",
        ).execute().path("updateAgent.tools").entityList(String::class.java)
            .containsExactly(NoteTools.NOTE, DateTools.NOW)

        val stored = requireNotNull(agents.findByIdOrNull(id))
        assertThat(stored.tools).describedAs("no built-in is a grant any more").isEmpty()
        assertThat(stored.hiddenTools).contains(FinishAnswerTools.FINISH, AgentTools.SAVE_ARTIFACT)
        assertThat(stored.hiddenTools).doesNotContain(NoteTools.NOTE, DateTools.NOW)

        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "Stored", tools: [] }) { tools } }""",
        ).execute().path("updateAgent.tools").entityList(String::class.java).hasSize(0)
        assertThat(requireNotNull(agents.findByIdOrNull(id)).hiddenTools)
            .containsExactlyInAnyOrderElementsOf(BuiltInTools.GRANTED + io.mszymanski.orknux.server.mcp.OrknuxTools.STARTS_HIDDEN)
    }
}
