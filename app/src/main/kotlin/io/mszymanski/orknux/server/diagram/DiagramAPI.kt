package io.mszymanski.orknux.server.diagram

import io.mszymanski.orknux.server.attachment.EditorChatFiles
import io.mszymanski.orknux.server.attachment.EditorChatTurn
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import io.mszymanski.orknux.server.security.ActingIn
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * A workspace's diagrams and their catalogs, and the one door every change to
 * them comes through.
 *
 * Anybody who can see the workspace may draw in it, as anybody may draw a
 * wireframe. The orknux_* diagram tools save through this same class
 * ([io.mszymanski.orknux.server.mcp.DiagramTools]), so what a model draws is
 * checked by the same [DiagramDocument], held to the same Tunables - the note
 * cap among them - and written in the audit log in the same words, under the
 * name of whoever asked. What the tools add is [DiagramAgentAccess]: a diagram
 * set to Read only is refused to them here, by [requireAgentMayChange].
 *
 * **Versioned through ComponentRevisionRecorder**, as a document is: every
 * write of a drawing - the editor, the diagram chat, the orknux_* tools, a
 * restore - goes through [write], which hands the recorder the state it
 * displaces and the door that state was saved through. The editor saves as it
 * is drawn in, so one visit keeps one version (the state it opened on), and
 * the saves one turn of the chat makes keep one: the state before the turn.
 * Kept by count, `Tunable.DIAGRAM_VERSIONS_KEPT`.
 */
@io.mszymanski.orknux.server.modules.ModuleDoor(io.mszymanski.orknux.server.modules.OrknuxModule.DIAGRAMS)
@Controller
class DiagramAPI(
    private val catalogs: DiagramCatalogRepository,
    private val diagrams: DiagramRepository,
    private val nodes: DiagramNodeRepository,
    private val edges: DiagramEdgeRepository,
    private val audit: WorkspaceAuditRecorder,
    private val access: WorkspaceAccess,
    private val mapper: ObjectMapper,
    /** Lazy: the chat reaches the orknux_* tools, which save through here. */
    @param:Lazy private val chat: DiagramChat,
    /** What a turn's files say, for the model. */
    private val files: EditorChatFiles,
    private val search: DiagramSearch,
    private val tuning: Tuning = Tuning.DEFAULTS,
    /** Who has it open, told when it is saved from any door; and the audit's once-per-visit. Issue #683. */
    private val published: org.springframework.context.ApplicationEventPublisher? = null,
    private val rooms: io.mszymanski.orknux.server.live.LiveRooms? = null,
    /** Keeps what each save displaces; see the class's note. */
    private val revisions: io.mszymanski.orknux.server.revision.ComponentRevisionRecorder? = null,
    /** Where a deleted diagram is kept so it can be put back; see the recycle bin. */
    private val recycleBin: io.mszymanski.orknux.server.recyclebin.RecycleBin,
) {

    val document = DiagramDocument(mapper)

    /** When each diagram an editor is saving last kept a version, so a long visit keeps one every so often. */
    private val versionedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    // ---- Catalogs ----

    @QueryMapping
    @Transactional(readOnly = true)
    fun diagramCatalogs(@Argument workspaceId: Long): List<DiagramCatalogView> {
        access.requireVisible(workspaceId)
        return catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).map(::view)
    }

    @MutationMapping
    @Transactional
    fun createDiagramCatalog(@Argument workspaceId: Long, @Argument name: String): DiagramCatalogView {
        access.requireVisible(workspaceId)
        val called = catalogName(name)
        if (catalogs.findByWorkspaceIdAndName(workspaceId, called) != null) throw DiagramCatalogNameTakenException(called)
        val made = catalogs.save(DiagramCatalog(workspaceId = workspaceId, name = called, createdBy = who()))
        audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram catalog $called added")
        return view(made)
    }

    @MutationMapping
    @Transactional
    fun renameDiagramCatalog(@Argument id: Long, @Argument name: String): DiagramCatalogView {
        val held = catalog(id)
        val was = held.name
        val called = catalogName(name)
        if (called == was) return view(held)
        catalogs.findByWorkspaceIdAndName(held.workspaceId, called)?.let { throw DiagramCatalogNameTakenException(called) }
        held.name = called
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram catalog $was renamed to $called")
        return view(catalogs.save(held))
    }

    /** Only an empty one: the diagrams in a catalog are moved or deleted first, each on purpose. */
    @MutationMapping
    @Transactional
    fun deleteDiagramCatalog(@Argument id: Long): Boolean {
        val held = catalog(id)
        val count = diagrams.countByCatalogId(id)
        if (count > 0) throw DiagramCatalogNotEmptyException(held.name, count)
        catalogs.delete(held)
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram catalog ${held.name} removed")
        return true
    }

    // ---- Diagrams ----

    /** A workspace's diagrams, the one worked on last first; with [catalogId], that catalog's. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun diagrams(@Argument workspaceId: Long, @Argument catalogId: Long?): List<DiagramView> {
        access.requireVisible(workspaceId)
        val names = catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).associate { it.id to it.name }
        return diagrams.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(workspaceId)
            .filter { catalogId == null || it.catalogId == catalogId }
            .map { view(it, names[it.catalogId], withDocument = false) }
    }

    /** One diagram with its drawing, or null where there is none this person may see. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun diagram(@Argument id: Long): DiagramView? {
        val held = diagrams.findByIdOrNull(id) ?: return null
        access.requireVisible(held.workspaceId)
        return view(held)
    }

    /** Every node of every diagram by its label, for the Quick actions box to find them by. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun diagramNodeIndex(@Argument workspaceId: Long): List<DiagramIndexEntry> {
        access.requireVisible(workspaceId)
        return diagrams.findByWorkspaceIdOrderByUpdatedAtDescIdDesc(workspaceId).flatMap { held ->
            val id = requireNotNull(held.id)
            nodes.findByDiagramIdOrderByPositionAsc(id).filter { it.label.isNotBlank() }.map {
                DiagramIndexEntry(diagramId = id, diagramName = held.name, nodeId = it.key, label = it.label)
            }
        }
    }

    /** Node labels, notes and edge labels across the workspace, or in one diagram, best match first. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun searchDiagrams(@Argument workspaceId: Long, @Argument query: String, @Argument diagramId: Long?): List<DiagramHit> {
        access.requireVisible(workspaceId)
        if (diagramId != null && find(diagramId).workspaceId != workspaceId) throw DiagramNotFoundException(diagramId)
        return search.search(workspaceId, query, diagramId, tuning[Tunable.DIAGRAM_SEARCH_HITS])
    }

    @MutationMapping
    @Transactional
    fun createDiagram(
        @Argument workspaceId: Long,
        @Argument name: String,
        @Argument catalogId: Long?,
        @Argument document: String?,
        @Argument description: String?,
    ): DiagramView = create(workspaceId, name, catalogId, this.document.read(document), description, DiagramDoor.EDITOR)

    /** The same create, from the tools, which hold a drawing rather than text. */
    @Transactional
    fun create(
        workspaceId: Long,
        name: String,
        catalogId: Long?,
        drawing: DiagramDrawing,
        description: String? = null,
        door: DiagramDoor = DiagramDoor.TOOL,
    ): DiagramView {
        access.requireVisible(workspaceId)
        val catalog = catalogFor(workspaceId, catalogId)
        @Suppress("NAME_SHADOWING") val drawing = held(drawing)
        val who = who()
        val made = diagrams.save(
            Diagram(
                workspaceId = workspaceId,
                catalogId = requireNotNull(catalog.id),
                name = cleanName(name),
                description = cleanDescription(description),
                createdBy = who,
                updatedBy = who,
                layers = document.writeLayers(drawing.layers),
                updatedVia = door.name,
            ),
        )
        writeRows(requireNotNull(made.id), drawing)
        // A restore re-creates the diagram through here and says "restored" itself; an add is not a restore.
        if (door != DiagramDoor.RESTORE) {
            audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram ${made.name} added")
        }
        return view(made)
    }

    /**
     * Re-creates a diagram from a recycle bin snapshot: a fresh row, named and
     * filed as it was, with its whole drawing - nodes, lines and layers - put
     * back from the captured text. Its id is a new one, and the catalog falls
     * back to the workspace's default when the one it was in is gone. The recycle
     * bin writes the one audit line; the create stays quiet on a RESTORE door.
     */
    @Transactional
    fun recreate(workspaceId: Long, catalogId: Long?, snapshot: String): DiagramView {
        val was = io.mszymanski.orknux.server.revision.ComponentSnapshot.diagramIn(snapshot, mapper)
        val name = io.mszymanski.orknux.server.revision.ComponentSnapshot.nameIn(snapshot, mapper)
        val filed = catalogId?.let { catalogs.findByIdOrNull(it) }?.takeIf { it.workspaceId == workspaceId }?.id
        return create(workspaceId, name, filed, document.read(was.document), was.description, DiagramDoor.RESTORE)
    }

    @MutationMapping
    @Transactional
    fun renameDiagram(@Argument id: Long, @Argument name: String): DiagramView {
        val held = find(id)
        val was = held.name
        val called = cleanName(name)
        if (called == was) return view(held)
        held.name = called
        touch(held)
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram $was renamed to $called")
        return view(diagrams.save(held))
    }

    /** What the diagram is for; blank takes it away. From the editor and from the tools alike. */
    @MutationMapping
    @Transactional
    fun describeDiagram(@Argument id: Long, @Argument description: String?): DiagramView {
        val held = find(id)
        val said = cleanDescription(description)
        if (said == held.description) return view(held)
        held.description = said
        touch(held)
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram ${held.name} description changed")
        return view(diagrams.save(held))
    }

    @MutationMapping
    @Transactional
    fun moveDiagram(@Argument id: Long, @Argument catalogId: Long): DiagramView {
        val held = find(id)
        val to = catalog(catalogId)
        if (to.workspaceId != held.workspaceId) throw DiagramCatalogNotFoundException(catalogId)
        if (held.catalogId == catalogId) return view(held)
        held.catalogId = catalogId
        touch(held)
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram ${held.name} moved to ${to.name}")
        return view(diagrams.save(held))
    }

    /** Whether agents may change it, or only read it. A person's decision, so a person's door only. */
    @MutationMapping
    @Transactional
    fun setDiagramAgentAccess(@Argument id: Long, @Argument access: DiagramAgentAccess): DiagramView {
        val held = find(id)
        if (held.agentAccess == access) return view(held)
        held.agentAccess = access
        touch(held)
        audit.record(
            held.workspaceId,
            WorkspaceAuditCategory.WORKSPACE,
            if (access == DiagramAgentAccess.READ) "Diagram ${held.name} made read only for agents" else "Diagram ${held.name} opened to changes by agents",
        )
        return view(diagrams.save(held))
    }

    /**
     * Writes a whole drawing over the one held.
     *
     * @param revision the revision the drawing was made from; where it is given
     *   and is not the one held, somebody - or a model - saved in between, and
     *   writing this over it would lose what they did, so it is refused.
     */
    @MutationMapping
    @Transactional
    fun saveDiagram(@Argument id: Long, @Argument document: String, @Argument revision: Int?, @Argument viewer: String?): DiagramView {
        /*
         * Claimed in one statement before it is read, so two editors saving
         * over the same revision at once cannot both pass: the second waits on
         * the row the first has locked and then finds the revision moved.
         */
        if (revision != null && diagrams.holdRevision(id, revision) == 0) {
            throw DiagramChangedException(find(id).name)
        }
        val held = find(id)
        if (revision != null && revision != held.revision) throw DiagramChangedException(held.name)
        return write(held, this.document.read(document), DiagramDoor.EDITOR, viewer = viewer?.takeIf { it.isNotBlank() })
    }

    /**
     * The same save, from the tools.
     *
     * @param turn the diagram chat's turn, where it is the chat saving: the
     *   saves one turn makes one after another keep one version between them.
     */
    @Transactional
    fun saveDrawing(id: Long, drawing: DiagramDrawing, turn: String? = null): DiagramView =
        write(find(id), document.checked(drawing), if (turn == null) DiagramDoor.TOOL else DiagramDoor.CHAT, turn)

    /**
     * Puts one of a diagram's versions back, as a save of its own: what it
     * replaces is kept, so a restore is undone by restoring again. The drawing
     * and what it is for come back; the name and the catalog stay as they are,
     * as a document's do.
     *
     * A person may always; an agent - working with nobody signed in - only on
     * a diagram open to changes by agents, as with any other change it makes.
     * Called by `ComponentRevisionAPI`, which has checked the version is one
     * the caller may see and writes the audit line.
     */
    @Transactional
    fun restore(id: Long, snapshot: String): DiagramView {
        val held = find(id)
        if (signedIn() == null && ActingIn.workspace() != null) requireAgentMayChange(held)
        val was = io.mszymanski.orknux.server.revision.ComponentSnapshot.diagramIn(snapshot, mapper)
        // As it was when it was saved, which is what a restore means; it was held to the number then.
        // Set once the state it replaces is kept, so that state keeps the description it had.
        return write(held, document.read(was.document), DiagramDoor.RESTORE, said = false) {
            if (was.descriptionKept) it.description = was.description
        }
    }

    /** The diagram as its history keeps it: the whole drawing, with its name and what it is for. */
    fun snapshot(held: Diagram): String {
        val drawn = drawing(requireNotNull(held.id))
        return io.mszymanski.orknux.server.revision.ComponentSnapshot.ofDiagram(
            name = held.name,
            description = held.description,
            document = document.write(drawn),
            nodeCount = drawn.nodes.size,
            edgeCount = drawn.edges.size,
            mapper = mapper,
        )
    }

    @MutationMapping
    @Transactional
    fun deleteDiagram(@Argument id: Long): Boolean {
        val held = find(id)
        // Kept whole - its whole drawing, read while its rows are still here -
        // so it can be put back, then removed as before.
        recycleBin.bin(held, snapshot(held))
        diagrams.delete(held)
        revisions?.forget(io.mszymanski.orknux.server.revision.ComponentRevisionKind.DIAGRAM, requireNotNull(held.id))
        audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Diagram ${held.name} removed")
        return true
    }

    /**
     * Asks a chat model to work on the diagram: the conversation so far, oldest
     * first, ending with what is asked now. What it changes is saved as it goes.
     * Not transactional, as the wireframe chat is not: a round can take a minute.
     */
    @MutationMapping
    fun askDiagram(@Argument id: Long, @Argument modelId: Long, @Argument messages: List<DiagramChatTurnInput>): DiagramAnswerView {
        val held = find(id)
        // What was attached goes with the turn it was sent on: pictures as pictures, the rest as text.
        val turns = files.turns(held.workspaceId, who(), messages.map { EditorChatTurn(it.role, it.content, it.attachmentIds.orEmpty()) })
        if (turns.none { it.role == "user" }) throw DiagramAnswerFailedException("there is nothing to answer")
        val answered = chat.answer(view(held), modelId, turns, who())
        val now = find(id)
        return DiagramAnswerView(answer = answered, changed = now.revision != held.revision, diagram = view(now))
    }

    // ---- For the tools ----

    /** The diagram by id, checked to be one this caller may see. */
    fun find(id: Long): Diagram {
        val held = diagrams.findByIdOrNull(id) ?: throw DiagramNotFoundException(id)
        access.requireVisible(held.workspaceId)
        return held
    }

    /** Refused where the diagram is set to Read only for agents. */
    fun requireAgentMayChange(held: Diagram) {
        if (held.agentAccess != DiagramAgentAccess.CHANGE) throw DiagramReadOnlyException(held.name)
    }

    /** The drawing as rows are held, in the order they were drawn. */
    fun drawing(diagramId: Long): DiagramDrawing = DiagramDrawing(
        nodes = nodes.findByDiagramIdOrderByPositionAsc(diagramId).map {
            DiagramShape(
                id = it.key,
                kind = DiagramNodeKind.byKey(it.kind) ?: DiagramNodeKind.BOX,
                label = it.label,
                x = it.x, y = it.y, w = it.w, h = it.h,
                color = it.color, notes = it.notes, parent = it.parentKey, layer = it.layerKey, link = it.link,
                border = it.borderColor, borderWidth = it.borderWidth, image = it.image, rotation = it.rotation,
                align = DiagramTextAlign.byKey(it.textAlign), valign = DiagramTextValign.byKey(it.textValign), textSize = it.textSize,
                textFit = it.textFit, source = it.source,
            )
        },
        edges = edges.findByDiagramIdOrderByPositionAsc(diagramId).map {
            // A row from before V629 has only its kind, which says all three exactly as it was drawn.
            val kind = DiagramEdgeKind.byKey(it.kind) ?: DiagramEdgeKind.ARROW
            DiagramLink(
                id = it.key, from = it.sourceKey, to = it.targetKey, label = it.label,
                line = DiagramLineStyle.byKey(it.lineStyle) ?: kind.line,
                start = DiagramEndStyle.byKey(it.startEnd) ?: kind.start,
                end = DiagramEndStyle.byKey(it.endEnd) ?: kind.end,
                routing = DiagramRouting.byKey(it.routing) ?: DiagramRouting.STRAIGHT,
                layer = it.layerKey,
                points = DiagramLink.readPoints(it.points),
                color = it.color, width = it.width, labelAt = it.labelAt,
                fromSide = DiagramSide.byKey(it.fromSide), toSide = DiagramSide.byKey(it.toSide),
                fromAt = it.fromAt, toAt = it.toAt,
            )
        },
        layers = document.readLayers(diagrams.findByIdOrNull(diagramId)?.layers),
    )

    fun catalogNameOf(id: Long): String? = catalogs.findByIdOrNull(id)?.name

    fun view(diagram: Diagram, catalogName: String? = null, withDocument: Boolean = true): DiagramView {
        val id = requireNotNull(diagram.id)
        val drawn = if (withDocument) drawing(id) else null
        return DiagramView(
            id = id,
            workspaceId = diagram.workspaceId,
            catalogId = diagram.catalogId,
            catalogName = catalogName ?: catalogNameOf(diagram.catalogId).orEmpty(),
            name = diagram.name,
            description = diagram.description,
            descriptionCharactersMost = tuning[Tunable.DIAGRAM_DESCRIPTION_CHARACTERS],
            agentAccess = diagram.agentAccess,
            document = drawn?.let(document::write) ?: "",
            nodeCount = drawn?.nodes?.size ?: nodes.countByDiagramId(id).toInt(),
            edgeCount = drawn?.edges?.size ?: edges.countByDiagramId(id).toInt(),
            revision = diagram.revision,
            noteCharactersMost = tuning[Tunable.DIAGRAM_NOTE_CHARACTERS],
            labelCharactersMost = tuning[Tunable.DIAGRAM_LABEL_CHARACTERS],
            createdBy = diagram.createdBy,
            createdAt = diagram.createdAt.toString(),
            updatedBy = diagram.updatedBy,
            updatedAt = diagram.updatedAt.toString(),
        )
    }

    /**
     * The catalog a new diagram goes in: the one named, or the workspace's
     * first, made where there is none - a diagram is always in a catalog, and
     * having to make one before the first diagram is setup nobody is told about.
     */
    fun catalogFor(workspaceId: Long, catalogId: Long?): DiagramCatalog {
        if (catalogId != null) {
            val held = catalog(catalogId)
            if (held.workspaceId != workspaceId) throw DiagramCatalogNotFoundException(catalogId)
            return held
        }
        val all = catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId)
        return all.firstOrNull { it.name == Diagrams.FIRST_CATALOG } ?: all.firstOrNull()
            ?: catalogs.save(DiagramCatalog(workspaceId = workspaceId, name = Diagrams.FIRST_CATALOG, createdBy = who()))
    }

    /** A catalog by its name or id, in a workspace, for the tools. */
    fun catalogNamed(workspaceId: Long, named: String): DiagramCatalog? =
        catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).firstOrNull { it.name.equals(named, ignoreCase = true) || it.id?.toString() == named }

    /**
     * Every write of a drawing, whichever door it came through.
     *
     * The state it displaces is handed to the recorder first - read off the
     * rows before they are replaced - unless that state was written by this
     * same visit of an editor or this same turn of the diagram chat, which
     * makes it the middle of what somebody is doing rather than a version
     * anybody chose.
     *
     * @param said whether the save is said in the audit log here; a restore is said by its own line.
     * @param also what else the save changes on the diagram, done after the state it replaces is kept.
     */
    private fun write(
        held: Diagram,
        drawing: DiagramDrawing,
        door: DiagramDoor,
        turn: String? = null,
        viewer: String? = null,
        said: Boolean = true,
        also: (Diagram) -> Unit = {},
    ): DiagramView {
        @Suppress("NAME_SHADOWING") val drawing = held(drawing)
        val id = requireNotNull(held.id)
        // From an editor, which saves as it is edited: at the start of a visit and then every so often, so a
        // long visit can be rolled back to any point in it. Every time from anything else.
        val key = io.mszymanski.orknux.server.live.LiveRooms.Key(io.mszymanski.orknux.server.live.LiveKind.DIAGRAM, id)
        val firstOfVisit = viewer == null || rooms?.firstSave(key, viewer) != false
        val now = System.currentTimeMillis()
        val due = viewer != null && now - (versionedAt[id] ?: 0L) >= tuning[Tunable.DIAGRAM_VERSION_MINUTES] * 60_000L
        if ((firstOfVisit || due) && (turn == null || held.updatedTurn != turn)) {
            revisions?.saved(held) { snapshot(held) }
            versionedAt[id] = now
        }
        also(held)
        writeRows(id, drawing)
        held.layers = document.writeLayers(drawing.layers)
        held.revision += 1
        held.updatedVia = door.name
        held.updatedTurn = turn
        touch(held)
        val saved = diagrams.save(held)
        if (said && firstOfVisit) {
            audit.record(
                held.workspaceId,
                WorkspaceAuditCategory.WORKSPACE,
                "Diagram ${held.name} saved with ${drawing.nodes.size} nodes and ${drawing.edges.size} connections",
            )
        }
        // From every door - the editor, the orknux_* tools, a chat - so whoever has it open sees it.
        published?.publishEvent(
            io.mszymanski.orknux.server.live.ItemSaved(
                io.mszymanski.orknux.server.live.LiveKind.DIAGRAM, id, saved.revision.toLong(), viewer, who(),
            ),
        )
        return view(saved)
    }

    /** The rows replaced whole; the bulk deletes run first, so a kept key is not inserted beside itself. */
    private fun writeRows(diagramId: Long, drawing: DiagramDrawing) {
        nodes.deleteByDiagram(diagramId)
        edges.deleteByDiagram(diagramId)
        nodes.saveAll(
            drawing.nodes.mapIndexed { at, node ->
                DiagramNode(
                    diagramId = diagramId, key = node.id, position = at, kind = node.kind.key, label = node.label,
                    x = node.x, y = node.y, w = node.w, h = node.h, color = node.color, notes = node.notes, parentKey = node.parent,
                    layerKey = node.layer, link = node.link, borderColor = node.border, borderWidth = node.borderWidth, image = node.image,
                    rotation = node.rotation, textAlign = node.align?.key, textValign = node.valign?.key, textSize = node.textSize,
                    textFit = node.textFit, source = node.source,
                )
            },
        )
        edges.saveAll(
            drawing.edges.mapIndexed { at, edge ->
                DiagramEdge(
                    diagramId = diagramId, key = edge.id, position = at, sourceKey = edge.from, targetKey = edge.to,
                    label = edge.label, kind = edge.kind.key,
                    lineStyle = edge.line.key, startEnd = edge.start.key, endEnd = edge.end.key, routing = edge.routing.key,
                    layerKey = edge.layer,
                    points = DiagramLink.writePoints(edge.points), labelAt = edge.labelAt, color = edge.color, width = edge.width,
                    fromSide = edge.fromSide?.key, toSide = edge.toSide?.key, fromAt = edge.fromAt, toAt = edge.toAt,
                )
            },
        )
    }

    /**
     * The installation's numbers, on every save from every door: how much it holds and how long notes are, which
     * refuse, and how long a label is, which trims - a note shape keeps its text in its label, and a long paste
     * there losing its tail is better than a save refused while somebody is typing.
     */
    private fun held(drawing: DiagramDrawing): DiagramDrawing {
        val most = tuning[Tunable.DIAGRAM_ITEMS_MOST]
        if (drawing.size > most) throw DiagramTooLargeException(drawing.size, most)
        val notes = tuning[Tunable.DIAGRAM_NOTE_CHARACTERS]
        drawing.nodes.forEach { node ->
            val length = node.notes?.length ?: 0
            if (length > notes) throw DiagramNotesTooLongException(node.label.ifBlank { node.id }, length, notes)
        }
        val label = tuning[Tunable.DIAGRAM_LABEL_CHARACTERS]
        if (drawing.nodes.none { it.label.length > label } && drawing.edges.none { (it.label?.length ?: 0) > label }) return drawing
        return drawing.copy(
            nodes = drawing.nodes.map { if (it.label.length > label) it.copy(label = it.label.take(label)) else it },
            edges = drawing.edges.map { edge -> edge.label?.takeIf { it.length > label }?.let { edge.copy(label = it.take(label)) } ?: edge },
        )
    }

    private fun catalog(id: Long): DiagramCatalog {
        val held = catalogs.findByIdOrNull(id) ?: throw DiagramCatalogNotFoundException(id)
        access.requireVisible(held.workspaceId)
        return held
    }

    private fun view(catalog: DiagramCatalog) = DiagramCatalogView(
        id = requireNotNull(catalog.id),
        workspaceId = catalog.workspaceId,
        name = catalog.name,
        diagramCount = diagrams.countByCatalogId(requireNotNull(catalog.id)).toInt(),
    )

    private fun touch(held: Diagram) {
        held.updatedBy = who()
        held.updatedAt = OffsetDateTime.now()
    }

    private fun cleanName(name: String): String =
        name.trim().takeIf { it.isNotEmpty() && it.length <= Diagrams.NAME_LENGTH } ?: throw DiagramNameInvalidException()

    /** Trimmed, blank as none, and held to the Tunable. */
    private fun cleanDescription(description: String?): String? {
        val said = description?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val most = tuning[Tunable.DIAGRAM_DESCRIPTION_CHARACTERS]
        if (said.length > most) throw DiagramDescriptionTooLongException(said.length, most)
        return said
    }

    private fun catalogName(name: String): String =
        name.trim().takeIf { it.isNotEmpty() && it.length <= Diagrams.CATALOG_NAME_LENGTH } ?: throw DiagramCatalogNameInvalidException()

    /** Whoever is signed in; an agent drawing through the orknux_* tools with nobody signed in, by its name. */
    private fun who(): String = signedIn()?.name ?: ActingIn.actor() ?: "orknux"

    /** The person signed in, or null - an agent working through the orknux_* tools has nobody behind it. */
    private fun signedIn() = SecurityContextHolder.getContext().authentication
        ?.takeIf { it.isAuthenticated && it !is AnonymousAuthenticationToken }
}

data class DiagramCatalogView(val id: Long, val workspaceId: Long, val name: String, val diagramCount: Int)

/** A diagram as the list and the editor read it; [document] is empty on the list. Times are ISO-8601. */
data class DiagramView(
    val id: Long,
    val workspaceId: Long,
    val catalogId: Long,
    val catalogName: String,
    val name: String,
    /** What it is for; null where nobody has said. */
    val description: String?,
    /** How long a description may be on this installation. */
    val descriptionCharactersMost: Int,
    val agentAccess: DiagramAgentAccess,
    val document: String,
    val nodeCount: Int,
    val edgeCount: Int,
    val revision: Int,
    /** How long a node's notes may be on this installation, for the editor's counter. */
    val noteCharactersMost: Int,
    /** How long a node's or a line's label is kept on this installation; a save trims what is past it. */
    val labelCharactersMost: Int,
    val createdBy: String,
    val createdAt: String,
    val updatedBy: String,
    val updatedAt: String,
)

data class DiagramIndexEntry(val diagramId: Long, val diagramName: String, val nodeId: String, val label: String)

data class DiagramAnswerView(val answer: String, val changed: Boolean, val diagram: DiagramView)

data class DiagramChatTurnInput @JsonCreator constructor(
    @JsonProperty("role") val role: String,
    @JsonProperty("content") val content: String,
    /** Files uploaded through the attachments endpoint, sent with this turn. */
    @JsonProperty("attachmentIds") val attachmentIds: List<Long>? = null,
)
