package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Duplicating a workspace. Issue #570.
 *
 * One component that could not be copied - an agent on a model provider the
 * copy does not have - was caught and logged, but had already marked the
 * duplicate's transaction rollback-only, so the whole copy was thrown away and
 * the screen said INTERNAL_ERROR. What is pinned: the copy is made, what could
 * come came, and what could not is named in the answer.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceDuplicateTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val functions: io.mszymanski.orknux.server.action.WorkflowFunctionRepository,
    @Autowired val providers: io.mszymanski.orknux.connector.model.ModelProviderRepository,
    @Autowired val models: io.mszymanski.orknux.connector.model.LlmModelRepository,
    @Autowired val skillCatalogs: io.mszymanski.orknux.server.agent.SkillCatalogRepository,
    @Autowired val skills: io.mszymanski.orknux.server.agent.AgentSkillRepository,
    @Autowired val duplicator: WorkspaceDuplicator,
    @Autowired val transactions: org.springframework.transaction.PlatformTransactionManager,
    @Autowired val workspaceWorkflows: io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository,
    @Autowired val variableCatalogs: io.mszymanski.orknux.server.variable.VariableCatalogRepository,
    @Autowired val variables: io.mszymanski.orknux.server.variable.WorkspaceVariableRepository,
    @Autowired val memoryCatalogs: io.mszymanski.orknux.server.memory.MemoryCatalogRepository,
    @Autowired val memories: io.mszymanski.orknux.server.memory.MemoryRepository,
    @Autowired val actions: io.mszymanski.orknux.server.action.WorkflowActionRepository,
    @Autowired val workspaceApi: io.mszymanski.orknux.server.workspace.WorkspaceAPI,
    @Autowired val researchModes: io.mszymanski.orknux.server.research.ResearchModeRepository,
    @Autowired val researches: io.mszymanski.orknux.server.research.ResearchRepository,
    @Autowired val workflowNodes: io.mszymanski.orknux.server.workflow.WorkflowNodeRepository,
    @Autowired val designImages: io.mszymanski.orknux.server.design.DesignImageRepository,
    @Autowired val layerRows: io.mszymanski.orknux.server.design.DesignImageLayerRepository,
    @Autowired val layers: io.mszymanski.orknux.server.design.DesignImageLayers,
    @Autowired val documentCatalogs: io.mszymanski.orknux.server.design.DocumentCatalogRepository,
    @Autowired val documents: io.mszymanski.orknux.server.design.DesignDocumentRepository,
    @Autowired val diagramCatalogs: io.mszymanski.orknux.server.diagram.DiagramCatalogRepository,
    @Autowired val diagrams: io.mszymanski.orknux.server.diagram.DiagramRepository,
    @Autowired val plugins: io.mszymanski.orknux.server.plugin.PluginRepository,
    @Autowired val pluginParameters: io.mszymanski.orknux.server.plugin.PluginParameterSettingRepository,
    @Autowired val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository,
    @Autowired val mcpServers: io.mszymanski.orknux.connector.connection.McpServerRepository,
) {

    /** A document is written work, like a picture: a copy carries neither it nor its catalog. */
    @Test
    fun `a copy carries no document and no document catalog`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-documents-$stamp")).id)
        val catalog = documentCatalogs.save(io.mszymanski.orknux.server.design.DocumentCatalog(workspaceId = source, name = "Notes", createdBy = "alice"))
        documents.save(
            io.mszymanski.orknux.server.design.DesignDocument(
                workspaceId = source, catalogId = requireNotNull(catalog.id), name = "Plan",
                content = """{"type":"doc","content":[{"type":"paragraph"}]}""", createdBy = "alice", updatedBy = "alice",
            ),
        )

        val copy = duplicator.duplicate(source, "dup-documents-copy-$stamp", "alice").workspaceId

        assertThat(documentCatalogs.findByWorkspaceIdOrderByNameAsc(copy)).isEmpty()
        assertThat(documents.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(copy)).isEmpty()
        assertThat(documents.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(source).map { it.name }).containsExactly("Plan")
    }

    /**
     * A diagram is work drawn in a workspace, as a Design picture is, and is
     * left behind for the same reason - and so is its catalog, which would be
     * an empty folder in the copy. Deleting the workspace takes both with it.
     */
    @Test
    fun `a copy carries no diagram, and deleting the workspace takes its diagrams`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-diagrams-$stamp")).id)
        val catalog = diagramCatalogs.save(io.mszymanski.orknux.server.diagram.DiagramCatalog(workspaceId = source, name = "Systems", createdBy = "alice"))
        val diagram = diagrams.save(
            io.mszymanski.orknux.server.diagram.Diagram(
                workspaceId = source, catalogId = requireNotNull(catalog.id), name = "Landscape", createdBy = "alice", updatedBy = "alice",
            ),
        )

        val copy = duplicator.duplicate(source, "dup-diagrams-copy-$stamp", "alice").workspaceId

        assertThat(diagrams.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(copy)).isEmpty()
        assertThat(diagramCatalogs.findByWorkspaceIdOrderByNameAsc(copy)).isEmpty()

        graphQlTester.document("mutation { deleteWorkspace(id: $source) }").execute()
        assertThat(diagrams.findById(requireNotNull(diagram.id))).isEmpty
        assertThat(diagramCatalogs.findById(requireNotNull(catalog.id))).isEmpty
    }

    /**
     * What was drawn in Design is work done in a workspace, not how it is set
     * up, so a copy carries no picture - and so none of a picture's layers
     * from the image editor either, which would belong to nothing there.
     */
    @Test
    fun `a copy carries no Design picture and none of its layers`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-layers-$stamp")).id)
        val pixel = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
        )
        val picture = designImages.save(
            io.mszymanski.orknux.server.design.DesignImage(
                workspaceId = source, modelId = null, modelName = "Drawer", prompt = "A dot", size = null, quality = null,
                style = null, filename = "dot.png", contentType = "image/png", sizeBytes = pixel.size.toLong(),
                location = "nowhere/dot.png", drawnBy = "alice", name = "Dot",
            ),
        )
        layers.keep(
            source,
            "DESIGN-${picture.id}",
            listOf(
                io.mszymanski.orknux.server.design.LayerPixels(null, visible = true, picture = true, png = pixel),
                io.mszymanski.orknux.server.design.LayerPixels("Eyes", visible = true, picture = false, png = pixel),
            ),
        )

        val copy = duplicator.duplicate(source, "dup-layers-copy-$stamp", "alice").workspaceId

        assertThat(designImages.findByWorkspaceIdAndVersionOfIsNull(copy)).isEmpty()
        assertThat(layerRows.findAll().filter { it.workspaceId == copy }).isEmpty()
        assertThat(layers.of(source, "DESIGN-${picture.id}").map { it.name }).containsExactly(null, "Eyes")
    }

    /**
     * A copy says how far it has got as it goes. Issue #572: a large copy showed
     * nothing until it ended. Told after each component, with the kind under way
     * and how many of how many, ending at everything carried - and nothing is
     * left behind under the key once the copy has answered.
     */
    @Test
    fun `a copy reports its progress kind by kind, and forgets the key when it is done`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-progress-$stamp")).id)
        val folder = requireNotNull(skillCatalogs.save(
            io.mszymanski.orknux.server.agent.SkillCatalog(workspaceId = source, name = "Playbooks $stamp"),
        ).id)
        listOf("One", "Two", "Three").forEach { name ->
            skills.save(
                io.mszymanski.orknux.server.agent.AgentSkill(
                    workspaceId = source, catalogId = folder, name = name, key = name.lowercase(),
                    content = "---\nname: $name\ndescription: How.\n---\n\n# $name\n\nDo it.\n",
                ),
            )
        }

        val steps = mutableListOf<WorkspaceCopyProgress.Step>()
        duplicator.duplicate(source, "dup-progress-copy-$stamp", "alice") { steps += it }

        assertThat(steps).isNotEmpty()
        assertThat(steps.first().overallDone).isZero()
        val last = steps.last()
        assertThat(last.overallDone).isEqualTo(last.overallTotal)
        val skillSteps = steps.filter { it.kind == "skill" }
        assertThat(skillSteps.map { it.done }).containsSubsequence(1, 2, 3)
        assertThat(skillSteps.all { it.total == 3 }).isTrue()

        // Through the API: a key reads null when nothing runs under it, before and after.
        graphQlTester.document("""{ workspaceCopyProgress(key: "dup-$stamp") { done } }""").execute()
            .path("workspaceCopyProgress").valueIsNull()
        graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-progress-api-$stamp", progressKey: "dup-$stamp") { problems } }""",
        ).execute().errors().verify()
        graphQlTester.document("""{ workspaceCopyProgress(key: "dup-$stamp") { done } }""").execute()
            .path("workspaceCopyProgress").valueIsNull()
    }

    /**
     * Somebody else gets a transaction while a copy runs. Issue #572, on SQLite:
     * the copy commits a component and begins the next at once, and SQLite's
     * busy wait - sleep, look again - never looked in the gap, so the page
     * asking how far the copy had got could not even load its session until
     * the copy was over, and the bar never moved. On Postgres nothing queues.
     *
     * A transaction on another thread, asked for while the copy is under way,
     * has to be answered within a few components of asking.
     */
    @Test
    fun `a transaction asked for during a copy is answered during it`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-fair-$stamp")).id)
        val folder = requireNotNull(skillCatalogs.save(
            io.mszymanski.orknux.server.agent.SkillCatalog(workspaceId = source, name = "Playbooks $stamp"),
        ).id)
        val many = 150
        skills.saveAll((1..many).map { at ->
            val name = "Skill ${at.toString().map { 'a' + (it - '0') }.joinToString("")}"
            io.mszymanski.orknux.server.agent.AgentSkill(
                workspaceId = source, catalogId = folder, name = name,
                key = io.mszymanski.orknux.server.agent.SkillKeys.derive(name),
                content = "---\nname: $name\ndescription: How.\n---\n\n# $name\n\nDo it.\n",
            )
        })

        /*
         * Asked five times, at even points through the copy, one question at a
         * time: a single answer could be luck, since SQLite does look now and
         * again and the gap between two components is not always missed.
         */
        val carried = java.util.concurrent.atomic.AtomicInteger()
        val askAt = (1..5).map { it * many / 7 }
        val answers = java.util.concurrent.ConcurrentHashMap<Int, Int>()
        val observer = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            // The thread started and a transaction run on it before the copy: the first
            // question once paid for both, and on a slow CI runner came in 13 components late.
            observer.submit { org.springframework.transaction.support.TransactionTemplate(transactions).execute { workspaces.count() } }
                .get(30, java.util.concurrent.TimeUnit.SECONDS)
            duplicator.duplicate(source, "dup-fair-copy-$stamp", "alice") { step ->
                carried.set(step.overallDone)
                if (step.overallDone in askAt) {
                    observer.execute {
                        runCatching {
                            org.springframework.transaction.support.TransactionTemplate(transactions)
                                .execute { workspaces.count() }
                        }
                        answers[step.overallDone] = carried.get()
                    }
                }
            }
            observer.shutdown()
            observer.awaitTermination(60, java.util.concurrent.TimeUnit.SECONDS)
            // Within a few components of asking, where a fair queue puts it;
            // starved, it is answered only once the copy is over.
            val late = askAt.filter { asked -> (answers[asked] ?: many) >= asked + 10 }
                .map { it to answers[it] }
            assertThat(late)
                .describedAs("asked at, and carried when answered, of $many; all were ${askAt.map { it to answers[it] }}")
                .isEmpty()
        } finally {
            observer.shutdownNow()
        }
    }

    /**
     * Skills keep their commands. Issue #570, again: the importer never set a
     * skill's key, so the second skill in the copy broke the unique index, and
     * the failed insert left the shared session unusable for everything after.
     */
    /**
     * A copy named by nobody takes the first free name. Reported: the page always
     * asked for "<name> copy", so a second copy was refused as taken.
     */
    @Test
    fun `an unnamed copy takes the next free copy name, counting on from the original`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-name-$stamp")).id)
        fun copyOf(id: Long): Pair<Long, String> {
            val made = graphQlTester.document(
                """mutation { duplicateWorkspace(id: $id) { workspace { id name } } }""",
            ).execute()
            return made.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get() to
                made.path("duplicateWorkspace.workspace.name").entity(String::class.java).get()
        }

        val (firstId, first) = copyOf(source)
        assertThat(first).isEqualTo("dup-name-$stamp copy")
        assertThat(copyOf(source).second).isEqualTo("dup-name-$stamp copy 2")
        // A copy of a copy counts on from the original, not "copy copy".
        assertThat(copyOf(firstId).second).isEqualTo("dup-name-$stamp copy 3")
    }

    /**
     * Variables and memories come too, and before the components that name
     * them. A value comes with its variable, and a secret with its value too.
     * They were only ever named, after the components, so every function taking
     * a variable failed to copy and everything built on it after.
     */
    @Test
    fun `variables and memories are copied, a secret with its value`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-vars-$stamp")).id)
        val keys = requireNotNull(variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = source, name = "Keys")).id)
        variables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = keys, name = "region",
                kind = io.mszymanski.orknux.server.variable.VariableKind.VALUE, value = "westeurope",
            ),
        )
        variables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = keys, name = "token",
                kind = io.mszymanski.orknux.server.variable.VariableKind.SECRET, value = "s3cret",
            ),
        )
        val notes = requireNotNull(
            memoryCatalogs.save(io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = source, name = "General", isDefault = true)).id,
        )
        memories.save(io.mszymanski.orknux.server.memory.Memory(catalogId = notes, title = "Escalation", content = "Page the on-call."))

        val copy = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-vars-copy-$stamp") { workspace { id } variablesToSet carried { kind count } } }""",
        ).execute()
        copy.errors().verify()
        val into = copy.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()

        val copied = variables.findByWorkspaceId(into).associateBy { it.name }
        assertThat(copied.getValue("region").value).isEqualTo("westeurope")
        assertThat(copied.getValue("token").value).isEqualTo("s3cret")
        copy.path("duplicateWorkspace.variablesToSet").entityList(String::class.java).hasSize(0)
        val catalog = memoryCatalogs.findByWorkspaceIdAndName(into, "General")
        assertThat(catalog?.isDefault).isTrue()
        assertThat(memories.findByCatalogIdAndTitle(requireNotNull(catalog?.id), "Escalation")?.content).isEqualTo("Page the on-call.")
    }

    /**
     * What the workspace answered its plugins with comes too: a typed value as
     * typed, a typed secret with its value, and a variable or a connection
     * pointed at the copy's own of that name. They were left behind, so every
     * plugin in a copy asked again for what the original had been told. One
     * whose variable did not come is named rather than pointed at the original's.
     */
    @Test
    fun `a plugin's parameters are copied, pointing at the copy's own variable and connection`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-plugin-$stamp")).id)
        val plugin = requireNotNull(
            plugins.save(
                io.mszymanski.orknux.server.plugin.Plugin(
                    key = "dup-tracker-$stamp", name = "Tracker $stamp", filename = "tracker.js", source = "",
                    sizeBytes = 0, apiVersion = 1, sha256 = "0".repeat(64),
                    declaredParameters = """[
                        {"name":"baseUrl","type":"string","required":true},
                        {"name":"token","type":"string","required":true,"secret":true},
                        {"name":"project","type":"string","required":true},
                        {"name":"host","type":"connection","required":true,"connectionType":"HTTP"}
                    ]""",
                ),
            ).id,
        )
        val keys = requireNotNull(variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = source, name = "Keys")).id)
        val project = variables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = keys, name = "project",
                kind = io.mszymanski.orknux.server.variable.VariableKind.VALUE, value = "OPS",
            ),
        )
        val host = connections.save(
            io.mszymanski.orknux.connector.connection.WorkspaceConnection(
                workspaceId = source, name = "Tracker host",
                type = io.mszymanski.orknux.connector.connection.ConnectionType.HTTP, url = "https://tracker.invalid",
            ),
        )
        fun answer(name: String, literal: String? = null, secret: String? = null, variable: Long? = null) = pluginParameters.save(
            io.mszymanski.orknux.server.plugin.PluginParameterSetting(
                pluginId = plugin, workspaceId = source, name = name, literalValue = literal, secretValue = secret, variableId = variable,
            ),
        )
        answer("baseUrl", literal = "https://tracker.invalid")
        answer("token", secret = "t0ken")
        answer("project", variable = project.id)
        answer("host", literal = host.id.toString())

        val into = duplicator.duplicate(source, "dup-plugin-copy-$stamp", "alice").workspaceId

        val copied = pluginParameters.findByPluginIdAndWorkspaceId(plugin, into).associateBy { it.name }
        assertThat(copied.getValue("baseUrl").literalValue).isEqualTo("https://tracker.invalid")
        assertThat(copied.getValue("token").secretValue).isEqualTo("t0ken")
        val copiedProject = requireNotNull(copied.getValue("project").variableId)
        assertThat(copiedProject).isNotEqualTo(project.id)
        assertThat(variables.findByIdOrNull(copiedProject)?.workspaceId).isEqualTo(into)
        val copiedHost = connections.findByWorkspaceIdAndName(into, "Tracker host")
        assertThat(copied.getValue("host").literalValue).isEqualTo(copiedHost?.id.toString())
        assertThat(pluginParameters.findByPluginIdAndWorkspaceId(plugin, source)).hasSize(4)

        // Without its variables, the answer that read one is named, not pointed at the original's.
        val bare = duplicator.duplicate(
            source, "dup-plugin-bare-$stamp", "alice",
            parts = WorkspaceCopyPart.entries.toSet() - WorkspaceCopyPart.VARIABLES,
        )
        assertThat(pluginParameters.findByPluginIdAndWorkspaceId(plugin, bare.workspaceId).map { it.name })
            .containsExactlyInAnyOrder("baseUrl", "token", "host")
        assertThat(bare.credentialsToSet).contains("plugin Tracker $stamp parameter project")
    }

    /** What is switched off stays behind, and the workspace's own memory catalog comes whatever is left out. */
    @Test
    fun `a copy carries only the parts asked for`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-parts-$stamp")).id)
        val keys = requireNotNull(variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = source, name = "Keys")).id)
        variables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = keys, name = "region",
                kind = io.mszymanski.orknux.server.variable.VariableKind.VALUE, value = "westeurope",
            ),
        )
        val notes = requireNotNull(
            memoryCatalogs.save(io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = source, name = "General", isDefault = true)).id,
        )
        memories.save(io.mszymanski.orknux.server.memory.Memory(catalogId = notes, title = "Escalation", content = "Page the on-call."))
        agents.save(io.mszymanski.orknux.server.agent.Agent(workspaceId = source, name = "Helper", type = io.mszymanski.orknux.server.agent.AgentType.LLM))

        val copy = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-parts-copy-$stamp", parts: [AGENTS]) { workspace { id } } }""",
        ).execute()
        copy.errors().verify()
        val into = copy.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()

        assertThat(agents.findByWorkspaceId(into, org.springframework.data.domain.Pageable.unpaged()).content.map { it.name }).containsExactly("Helper")
        assertThat(variables.findByWorkspaceId(into)).isEmpty()
        val catalog = memoryCatalogs.findByWorkspaceIdAndName(into, "General")
        assertThat(catalog?.isDefault).isTrue()
        assertThat(memories.countByCatalogId(requireNotNull(catalog?.id))).isZero()
    }

    /** A speech action says something, and the copy says the same: it arrived with nothing and broke the action's CHECK. */
    @Test
    fun `a speech action is copied with what it says`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-speak-$stamp")).id)
        graphQlTester.document(
            """mutation { createAction(input: { workspaceId: $source, name: "Announce", type: EXECUTE, subtype: SPEAK,
                 speechText: "The build is green", speechVoice: "alloy" }) { id } }""",
        ).execute().errors().verify()

        val copy = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-speak-copy-$stamp") { workspace { id } problems } }""",
        ).execute()
        copy.path("duplicateWorkspace.problems").entityList(String::class.java).hasSize(0)
        val into = copy.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()
        val spoken = actions.findByWorkspaceId(into, org.springframework.data.domain.Pageable.unpaged()).content.single()
        assertThat(spoken.speechText).isEqualTo("The build is green")
        assertThat(spoken.speechVoice).isEqualTo("alloy")
    }

    /** A copied workflow runs like its original: published, in a workspace copy and as a duplicate alike; an empty one stays a draft. */
    @Test
    fun `a copied workflow arrives published`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-pub-$stamp")).id)
        fun workflow(name: String) = graphQlTester.document(
            """mutation { createWorkflow(input: { workspaceId: $source, name: "$name" }) { workflowId } }""",
        ).execute().path("createWorkflow.workflowId").entity(Long::class.java).get()
        val drawn = workflow("dup-pub-drawn-$stamp")
        workflow("dup-pub-empty-$stamp")
        graphQlTester.document(
            """mutation { saveWorkflowGraph(workspaceId: $source, workflowId: $drawn, input: {
                 nodes: [{ key: "pic", kind: IMAGE, name: "Picture", x: 0, y: 0 }], edges: [] }) { workflowId } }""",
        ).execute().errors().verify()

        fun statuses(workspace: Long) = workspaceWorkflows.findByWorkspaceId(workspace, org.springframework.data.domain.Pageable.unpaged())
            .content.associate { it.workflow.name to it.workflow.status.name }

        val into = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-pub-copy-$stamp") { workspace { id } } }""",
        ).execute().path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()
        val copied = statuses(into)
        assertThat(copied.filterKeys { it.startsWith("dup-pub-drawn-$stamp") }.values).containsExactly("PUBLISHED")
        assertThat(copied.filterKeys { it.startsWith("dup-pub-empty-$stamp") }.values).containsExactly("DRAFT")

        graphQlTester.document("""mutation { duplicateComponent(workspaceId: $source, kind: WORKFLOW, id: $drawn) { name } }""")
            .execute().errors().verify()
        assertThat(statuses(source).filterKeys { it != "dup-pub-drawn-$stamp" && it.startsWith("dup-pub-drawn-$stamp") }.values)
            .containsExactly("PUBLISHED")
    }

    @Test
    fun `skills are copied with their commands, however many there are`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-skills-$stamp")).id)
        val folder = requireNotNull(skillCatalogs.save(
            io.mszymanski.orknux.server.agent.SkillCatalog(workspaceId = source, name = "Playbooks $stamp"),
        ).id)
        listOf("When to escalate", "Answering in a thread").forEach { name ->
            val key = io.mszymanski.orknux.server.agent.SkillKeys.derive(name)
            skills.save(
                io.mszymanski.orknux.server.agent.AgentSkill(
                    workspaceId = source, catalogId = folder, name = name, key = key,
                    content = "---\nname: $name\ndescription: How.\n---\n\n# $name\n\nDo it well.\n",
                ),
            )
        }

        val copy = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-skills-copy-$stamp") { workspace { id } problems } }""",
        ).execute()
        copy.errors().verify()
        val copiedId = copy.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()

        assertThat(copy.path("duplicateWorkspace.problems").entityList(String::class.java).get()).isEmpty()
        assertThat(skills.findByWorkspaceIdAndKeyIgnoreCase(copiedId, "when-to-escalate")).isNotNull()
        assertThat(skills.findByWorkspaceIdAndKeyIgnoreCase(copiedId, "answering-in-a-thread")).isNotNull()
    }

    /**
     * What components point at comes too. Issue #570: connections, model
     * providers and MCP servers were never copied, so an agent on a model and
     * every workflow built on a connection were left behind. They are copied
     * under the same names with their credentials, the agent comes with them,
     * and the workspace's own model settings point at the copies.
     */
    @Test
    fun `an agent comes with its model, and the provider with its key`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-source-$stamp")).id)

        graphQlTester.document(
            """mutation { createFunction(input: { workspaceId: $source, name: "greet$stamp" }) { id } }""",
        ).execute().errors().verify()

        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $source, name: "Local $stamp", endpoint: "http://localhost:9/v1", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Gemma $stamp", modelId: "gemma", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        agents.save(Agent(workspaceId = source, name = "Tester $stamp", type = AgentType.LLM, modelId = modelId))
        workspaces.findByIdOrNull(source)!!.let { it.quickChatModelId = modelId; workspaces.save(it) }

        val copy = graphQlTester.document(
            """mutation { duplicateWorkspace(id: $source, name: "dup-copy-$stamp") {
                 workspace { id } carried { kind count } credentialsToSet problems } }""",
        ).execute()
        copy.errors().verify()
        val copiedId = copy.path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()

        assertThat(copy.path("duplicateWorkspace.problems").entityList(String::class.java).get()).isEmpty()
        assertThat(copy.path("duplicateWorkspace.credentialsToSet").entityList(String::class.java).get()).isEmpty()
        assertThat(functions.findByWorkspaceIdAndName(copiedId, "greet$stamp")).isNotNull()

        val copiedProvider = requireNotNull(providers.findByWorkspaceIdAndName(copiedId, "Local $stamp"))
        assertThat(copiedProvider.secret).isEqualTo("sk-test")
        val copiedModel = requireNotNull(models.findByProviderIdAndName(copiedProvider.id!!, "Gemma $stamp"))
        assertThat(agents.findByWorkspaceIdAndName(copiedId, "Tester $stamp")!!.modelId).isEqualTo(copiedModel.id)
        assertThat(workspaces.findByIdOrNull(copiedId)!!.quickChatModelId).isEqualTo(copiedModel.id)
    }

    /**
     * An agent keeps the colleagues it may ask, whichever order they are
     * copied in. Each agent is imported alone, so one made before the agent it
     * asks found nobody of that name and lost the grant.
     */
    @Test
    fun `an agent keeps the agents it may ask, even one copied after it`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-asks-$stamp")).id)
        val asker = agents.save(Agent(workspaceId = source, name = "Lead", type = AgentType.LLM))
        val asked = agents.save(Agent(workspaceId = source, name = "Researcher", type = AgentType.LLM))
        asker.agents = mutableListOf(requireNotNull(asked.id))
        agents.save(asker)

        val into = duplicator.duplicate(source, "dup-asks-copy-$stamp", "alice").workspaceId

        val lead = requireNotNull(agents.findByWorkspaceIdAndName(into, "Lead"))
        val researcher = requireNotNull(agents.findByWorkspaceIdAndName(into, "Researcher"))
        assertThat(lead.agents).containsExactly(researcher.id)
    }

    /**
     * Credentials come with what holds them: a connection's own tokens as its
     * own, and an MCP server reading a workspace secret reads the copy's secret
     * of that name rather than the original's. A Slack connection's three
     * tokens all come, the app-level one included, so the copy can listen.
     * Without the variables, the reference cannot be pointed anywhere, and is
     * named instead.
     */
    @Test
    fun `credentials come with the copy, pointed at the copy's own variables`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaces.save(Workspace(name = "dup-creds-$stamp")).id)
        val keys = requireNotNull(variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = source, name = "Keys")).id)
        val token = variables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = keys, name = "search-key",
                kind = io.mszymanski.orknux.server.variable.VariableKind.SECRET, value = "bs-key",
            ),
        )
        connections.save(
            io.mszymanski.orknux.connector.connection.WorkspaceConnection(
                workspaceId = source, name = "Desk",
                type = io.mszymanski.orknux.connector.connection.ConnectionType.SLACK, url = "https://slack.com/api",
            ).also {
                it.secret = "xoxb-own"
                it.userToken = "xoxp-own"
                it.appToken = "xapp-own"
            },
        )
        mcpServers.save(
            io.mszymanski.orknux.connector.connection.McpServer(
                workspaceId = source, name = "Search", address = "https://search.invalid/mcp",
            ).also { it.secretVariableId = token.id },
        )

        val copied = duplicator.duplicate(source, "dup-creds-copy-$stamp", "alice")
        val into = copied.workspaceId

        val desk = requireNotNull(connections.findByWorkspaceIdAndName(into, "Desk"))
        assertThat(desk.secret).isEqualTo("xoxb-own")
        assertThat(desk.userToken).isEqualTo("xoxp-own")
        assertThat(desk.appToken).isEqualTo("xapp-own")
        val search = requireNotNull(mcpServers.findByWorkspaceIdAndName(into, "Search"))
        val read = requireNotNull(variables.findByIdOrNull(requireNotNull(search.secretVariableId)))
        assertThat(read.workspaceId).isEqualTo(into)
        assertThat(read.name).isEqualTo("search-key")
        assertThat(search.secret).isNull()
        assertThat(copied.credentialsToSet).isEmpty()

        // Without the variables, the server's reference has nothing to point at, and is named.
        val bare = duplicator.duplicate(
            source, "dup-creds-bare-$stamp", "alice",
            parts = WorkspaceCopyPart.entries.toSet() - WorkspaceCopyPart.VARIABLES,
        )
        assertThat(mcpServers.findByWorkspaceIdAndName(bare.workspaceId, "Search")?.secretVariableId).isNull()
        assertThat(bare.credentialsToSet).contains("MCP server Search")
    }

    /**
     * Every field of what is copied has been decided on. The copy is written
     * field by field; a field added to one of these entities and not listed
     * here - copied or deliberately left - fails, so it cannot be silently
     * dropped from every duplicate.
     */
    @Test
    fun `every field of a connection, provider, model and MCP server is either copied or left on purpose`() {
        fun fields(type: Class<*>) = type.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }.toSet()
        val left = setOf("id", "workspaceId", "providerId",
            "lastCheckStatus", "lastCheckMessage", "lastCheckedAt", "status", "reachable", "checkDetail", "toolCount")
        val copied = mapOf(
            io.mszymanski.orknux.connector.connection.WorkspaceConnection::class.java to setOf(
                "connectionId", "name", "type", "url", "description", "urlOverride", "grantNewAgents", "agentHttpPaths", "agentHttpMethods", "pluginType", "preset", "authType", "smtpPort",
                "smtpUsername", "smtpFrom", "smtpSecurity", "mailFolder", "clientId", "tenantId", "installationId", "headers", "pluginFields",
                "secret", "secretVariableId", "userToken", "userTokenVariableId", "appToken", "appTokenVariableId",
                "clientCertificate", "clientCertificateVariableId", "clientKey", "clientKeyVariableId", "clientKeyPassword", "clientKeyPasswordVariableId",
            ),
            io.mszymanski.orknux.connector.connection.McpServer::class.java to setOf(
                "name", "address", "description", "authType", "headers", "secret", "secretVariableId",
            ),
            io.mszymanski.orknux.connector.model.ModelProvider::class.java to setOf(
                "name", "type", "endpoint", "authMethod", "apiVersion", "deploymentName", "region", "tenantId",
                "clientId", "scope", "checkEnabled", "throttleTokensPerSecond", "throttleRequestsPerSecond",
                "acceptRetryAfter", "chatApi", "sendsReasoning", "offerAllTools", "joinLoadedTools", "maxTools", "editMask",
                "secret", "secretVariableId",
            ),
            io.mszymanski.orknux.connector.model.LlmModel::class.java to setOf(
                "name", "modelId", "kind", "contextWindow", "maxOutput", "parallelToolCalls", "reasoningEffort", "reasoningLevelsText", "temperature", "topP",
                "topK", "minP", "repeatPenalty", "enabled", "tokenLimit", "resetInterval", "requestsPerMinute",
                "throttleTokensPerSecond", "throttleRequestsPerSecond", "acceptRetryAfter", "answerLimitMinutes", "inputCostPerMillion",
                "outputCostPerMillion", "cachedInputCostPerMillion", "cacheWriteCostPerMillion", "voice", "skipEmptyLines", "imageCostPerImage",
                "takesVideo", "takesAudio", "negativePrompt",
            ),
        )
        copied.forEach { (type, carried) ->
            assertThat(fields(type) - carried - left)
                .describedAs("fields of ${type.simpleName} WorkspaceDuplicator has not decided on")
                .isEmpty()
        }
    }

    /**
     * The workspace's Reddit app is not carried by a copy, as its web search key
     * is not: the app is somebody's on Reddit, and a copy that read Reddit as
     * them would be a second client on their quota that nobody chose. Every
     * field is named here as left on purpose, so one added to the app fails
     * until somebody decides whether a copy carries it.
     */
    @Test
    fun `every field of the workspace's Reddit app is left out of a copy on purpose`() {
        val fields = io.mszymanski.orknux.server.feed.WorkspaceReddit::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }.toSet()
        val left = setOf("workspaceId", "clientId", "clientSecret", "clientSecretVariableId", "lastModifiedAt", "lastModifiedBy")
        assertThat(fields - left).describedAs("fields of WorkspaceReddit a workspace copy has not decided on").isEmpty()
    }

    /**
     * And every setting of the workspace itself. Issue #590: the copy carried a
     * hand-kept list that had fallen behind the entity - the timeouts and the
     * voice settings stayed with the original - and a file has to carry the same
     * list. Both read [WORKSPACE_SETTINGS] now; a field added to [Workspace] and
     * not put there or here fails.
     */
    @Test
    fun `every field of a workspace is either a carried setting, a model choice, or left on purpose`() {
        val fields = Workspace::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }.toSet()
        // Its id and its name are the copy's own; who may see it is a decision about people.
        // A copy is never an admin workspace: what it may read is an administrator's decision, made on it.
        // The Jira connection diagrams read through is a row of the original's: a copy's Jira shapes read through its Jira plugin's own until one is chosen there.
        val left = setOf("id", "name", "roles", "adminRoles", "adminWorkspace", "diagramJiraConnectionId")
        // Carried by name and pointed at the copied models.
        val models = setOf("companionModelId", "transcriptionModelId", "speechModelId", "compactionModelId",
            "imageModelId", "quickChatModelId", "sessionCompactionModelId", "completionModelId")
        assertThat(WORKSPACE_MODEL_CHOICES).hasSize(models.size)
        assertThat(fields - WORKSPACE_SETTINGS.map { it.key }.toSet() - models - left)
            .describedAs("fields of Workspace a copy and a workspace file have not decided on")
            .isEmpty()
    }

    /**
     * What a copy decides about research. Issue #659.
     *
     * The research a workspace did is its history, like its runs, so it stays
     * with the original. The three modes come with the copy as what they are -
     * hidden workflows and the Research action they call, carried like any other - and
     * the copy's modes are found among those by name rather than made again, so
     * the copy has one set and they are its own, not pointers into the original.
     */
    @Test
    fun `a copy carries the research workflows hidden and as its own modes, and leaves the research behind`() {
        val stamp = System.nanoTime()
        val source = requireNotNull(workspaceApi.create("dup-research-$stamp", null).id)
        val shallow = researchModes.findByWorkspaceIdOrderByPositionAscIdAsc(source).first()
        researches.save(
            io.mszymanski.orknux.server.research.Research(
                workspaceId = source, question = "Tides", modeId = shallow.id, modeName = shallow.name,
                workflowId = requireNotNull(shallow.workflowId), workflowName = "Research: Shallow",
                language = io.mszymanski.orknux.server.research.ResearchLanguage.FORMAL,
                outputFormat = io.mszymanski.orknux.server.research.ResearchOutputFormat.DOCUMENT,
                sources = "{}", startedBy = "alice",
            ),
        )

        val copy = duplicator.duplicate(source, "dup-research-copy-$stamp", "alice").workspaceId

        val carried = workspaceWorkflows.findByWorkspaceId(copy).filter { it.workflow.name.startsWith("Research: ") }
        assertThat(carried.map { it.workflow.name }).containsExactlyInAnyOrder("Research: Shallow", "Research: Medium", "Research: Deep")
        assertThat(carried).allMatch { it.workflow.hidden }

        val modeWorkflows = graphQlTester.document("""query { researchModes(workspaceId: $copy) { kind workflowId } }""").execute()
            .path("researchModes[*].kind").entityList(String::class.java).containsExactly("SHALLOW", "MEDIUM", "DEEP")
            .path("researchModes[*].workflowId").entityList(Long::class.java).get()
        assertThat(modeWorkflows).containsExactlyInAnyOrderElementsOf(carried.map { it.workflow.id })
        // One of each step's action, adopted rather than made a second time beside the copied ones.
        assertThat(actions.findByWorkspaceId(copy).map { it.name }.filter { it.startsWith("Research") })
            .containsExactlyInAnyOrder("Research: Gather sources", "Research: Deepen findings", "Research: Save report", "Research: Review report")
        // And no agent made for research in either: the agent steps name none, the research hands them theirs.
        val copiedAgents = agents.findByWorkspaceId(copy, org.springframework.data.domain.Pageable.unpaged()).content
        assertThat(copiedAgents.map { it.name }.filter { it.startsWith("Research") }).isEmpty()
        val agentNodes = carried.flatMap { workflowNodes.findByWorkflowId(requireNotNull(it.workflow.id)) }.mapNotNull { it.agentId }
        assertThat(agentNodes).isEmpty()

        graphQlTester.document("""query { researches(workspaceId: $copy) { totalElements } }""").execute()
            .path("researches.totalElements").entity(Int::class.java).isEqualTo(0)
    }
}
