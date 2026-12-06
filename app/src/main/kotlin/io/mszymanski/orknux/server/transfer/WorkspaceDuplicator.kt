package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.server.condition.WorkflowConditionRepository
import io.mszymanski.orknux.server.action.WorkflowFunctionRepository
import io.mszymanski.orknux.server.obj.WorkflowObjectRepository
import io.mszymanski.orknux.connector.model.copied
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentSkillRepository
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.action.WorkflowActionRepository
import io.mszymanski.orknux.server.workflow.WorkflowRepository
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import org.springframework.data.domain.Pageable
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * A workspace copied whole. Issue #408.
 *
 * A working setup is a lot of small decisions - the objects, the functions, the
 * tools an agent was given, the graph that ties them together - and the only way
 * to get a second one was to make every decision again by hand. Which nobody
 * does accurately: the copy diverges at the first thing somebody forgets, and
 * the two are then different in a way that takes an afternoon to find.
 *
 * **Built on the transfer machinery rather than beside it.** [ComponentExporter]
 * and [ComponentImporter] already know how to lift a component with everything
 * it depends on and put it down somewhere else, including the parts that are
 * hard: a workflow's nodes and edges, an agent's grants, a function's imports,
 * and the renaming when a name is taken. A second copy of that knowledge would
 * be wrong within a release - #383 is exactly this problem solved once, and
 * this is the second caller rather than the second implementation.
 *
 * **In dependency order**, so a reference always finds what it points at: an
 * object before the function that returns one, a function before the condition
 * that calls it, an action before the workflow whose node runs it. The importer
 * matches by name inside the target, so a shared dependency exported twice
 * lands once.
 *
 * **One copy, from two places.** Issue #590: a workspace can also be written to
 * a file ([export]) and brought in from one ([importFile]) on another
 * installation. Both go through [carry], from an [Origin] that is either a
 * workspace here or a file, so a copy and an import cannot come to carry
 * different things or in a different order - the retry passes, the lock wait,
 * the log and the answer are the same code.
 *
 * ## What is not copied, and why
 *
 * **Runs and sessions.** A copy of a workspace is a copy of how it is set up,
 * not of what it has done. Carrying the history over would make a new workspace
 * claim work it never did.
 *
 * **What was drawn in Design**, pictures - with their layers - and wireframes
 * alike, for the same reason: it is work done in the workspace, not how the
 * workspace is set up. Explore's diagrams and their catalogs likewise, and
 * Design's documents and theirs: a document is written work, and the pictures
 * it shows would not come with it either.
 *
 * **Secrets.** A variable marked secret comes with its value, re-encrypted
 * into the copy. It used to arrive empty and be listed, on the grounds that a
 * credential in two places should be somebody's decision - but copying is an
 * administrator's, who may read every secret already, and a copy that cannot
 * run until each secret is typed in again was not what anybody copied for.
 * A file holds none, so a workspace read from one still lists them.
 * Connections', MCP servers' and providers' own credentials come the same way,
 * and one that reads a variable reads the copy's variable of that name - with
 * one exception, a Slack connection's app-level token: see [copyExternal].
 *
 * **Workflows** arrive published, as a duplicated one does: the copy is meant
 * to run like the original. One read from a file or a template is a draft.
 */
@Service
class WorkspaceDuplicator(
    private val workspaces: WorkspaceRepository,
    private val exporter: ComponentExporter,
    private val importer: ComponentImporter,
    private val objects: WorkflowObjectRepository,
    private val functions: WorkflowFunctionRepository,
    private val conditions: WorkflowConditionRepository,
    private val tools: AgentToolRepository,
    private val skills: AgentSkillRepository,
    private val actions: WorkflowActionRepository,
    private val triggers: WorkflowTriggerRepository,
    private val agents: AgentRepository,
    private val workflows: WorkflowRepository,
    private val assignments: WorkspaceWorkflowRepository,
    private val variables: WorkspaceVariableRepository,
    private val variableCatalogs: io.mszymanski.orknux.server.variable.VariableCatalogRepository,
    private val memoryCatalogs: io.mszymanski.orknux.server.memory.MemoryCatalogRepository,
    private val memories: io.mszymanski.orknux.server.memory.MemoryRepository,
    /** What the components point at by name, copied first so they resolve. Issue #570. */
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository,
    private val mcpServers: io.mszymanski.orknux.connector.connection.McpServerRepository,
    private val providers: io.mszymanski.orknux.connector.model.ModelProviderRepository,
    private val models: io.mszymanski.orknux.connector.model.LlmModelRepository,
    /** The installation's default connections, which an inherited connection is named by in a file. */
    private val defaultConnections: io.mszymanski.orknux.connector.connection.ConnectionRepository,
    /** What the workspace answered each plugin's parameters with; the plugins themselves are the installation's. */
    private val pluginParameters: io.mszymanski.orknux.server.plugin.PluginParameterSettingRepository,
    private val plugins: io.mszymanski.orknux.server.plugin.PluginRepository,
    private val pluginDeclarations: io.mszymanski.orknux.server.plugin.PluginDeclarations,
    /** Whether a variable lent by another workspace is lent to the copy too. */
    @param:org.springframework.context.annotation.Lazy
    private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    /**
     * The rules a credential is bound to a variable by, which a copy is held to
     * as a save is. Lazy for the reason [sharing] is: it reads through it.
     */
    @param:org.springframework.context.annotation.Lazy
    private val secrets: io.mszymanski.orknux.connector.security.SecretReferences,
    private val designCatalogs: io.mszymanski.orknux.server.design.DesignCatalogs,
    private val headerVariables: HeaderVariableNames,
    /**
     * One transaction per piece rather than one for the whole copy. Issue #570:
     * a component that failed in the database left the one shared session
     * unusable - Hibernate cannot go on after a failed flush - so every piece
     * after it failed too, and the copy was lost.
     */
    transactions: org.springframework.transaction.PlatformTransactionManager,
    /** Where the copy's lock wait is read and set. Issue #581. */
    private val installation: io.mszymanski.orknux.server.attachment.InstallationSettings,
    dataSource: javax.sql.DataSource,
    private val mapper: ObjectMapper,
    @Value("\${orknux.version:unknown}") private val version: String,
) {

    private val inOwnTransaction = org.springframework.transaction.support.TransactionTemplate(transactions)

    /**
     * Whether a transaction of the copy can be told how long to wait for a lock.
     * Postgres waits for ever by default; SQLite's one writer is already bounded
     * by its busy timeout and the queue in front of it.
     */
    private val boundedWaits = !io.mszymanski.orknux.server.database.isSqlite(
        io.mszymanski.orknux.server.database.jdbcUrlOf(dataSource),
    )

    /** Joins the transaction's own connection: the JPA transaction exposes it to JDBC. */
    private val jdbc = org.springframework.jdbc.core.JdbcTemplate(dataSource)

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * One step of the copy in a transaction of its own, waiting at most
     * [lockWaitSeconds] for any lock it needs. Issue #581: a copy on Postgres sat
     * for ever with nothing in the log, and a lock wait is the one way a
     * statement there waits without limit. Bounded, a wait becomes an error that
     * is logged and answered instead of a page that never moves.
     */
    private fun <T : Any> step(lockWaitSeconds: Int, work: () -> T): T = requireNotNull(
        inOwnTransaction.execute {
            if (boundedWaits) jdbc.execute("SET LOCAL lock_timeout = '${lockWaitSeconds}s'")
            work()
        },
    )

    /**
     * What a failed step comes to in a sentence. A lock wait that ran out is
     * said as one, rather than as the database's "canceling statement", which
     * reads as somebody having cancelled the copy.
     */
    private fun reasonOf(why: Throwable, lockWaitSeconds: Int): String {
        val lockTimedOut = generateSequence(why) { it.cause }.any { cause ->
            (cause as? java.sql.SQLException)?.sqlState == LOCK_NOT_AVAILABLE
        }
        if (lockTimedOut) return "it waited $lockWaitSeconds seconds for a row another transaction was holding"
        // The database's own words stop at the first line: the rest is SQL and binds.
        return why.message?.lineSequence()?.firstOrNull()?.substringBefore(" [insert") ?: why.javaClass.simpleName
    }

    /** What a duplicate came to, said so a screen can report it honestly. */
    data class Copied(
        val workspaceId: Long,
        val name: String,
        /** How many of each kind were carried, in the order they were carried. */
        val counts: Map<String, Int>,
        /**
         * Variables that arrived without their value: the secrets of a workspace
         * file. Named rather than counted: somebody has to go and set each.
         */
        val secretsToSet: List<String>,
        /**
         * Connections, model providers and MCP servers that arrived without
         * their credentials, by name. Issue #570.
         */
        val credentialsToSet: List<String> = emptyList(),
        /** Anything a component could not bring, said as the importer said it. */
        val problems: List<String>,
    )

    /**
     * The order things are copied in, which is the order they depend on each
     * other. Getting this wrong does not fail loudly - the importer would
     * create a placeholder or rename - so it is written down rather than
     * implied by the enum's declaration order.
     */
    private val order = listOf(
        ComponentKind.OBJECT,
        ComponentKind.FUNCTION,
        ComponentKind.CONDITION,
        ComponentKind.TOOL,
        ComponentKind.SKILL,
        ComponentKind.ACTION,
        ComponentKind.AGENT,
        ComponentKind.TRIGGER,
        ComponentKind.WORKFLOW,
    )

    /**
     * Where a copy's pieces come from: a workspace on this installation, or a
     * file written by one. Issue #590. Everything is handed over as work to do
     * inside the step that does it, so a piece read from the database is read
     * in that piece's own transaction, as it always was.
     */
    private interface Origin {
        /** For the log: `workspace 4 "Desk"`, or `file "Desk"`. */
        val label: String
        /** The new workspace's settings under [name], with no model chosen yet. */
        fun settings(name: String): Workspace
        /** Which models the workspace used for what, by name. */
        fun modelChoices(): Map<String, ModelName>
        /** Connections, MCP servers and model providers, by the kind the page names them under. */
        fun externals(): List<Pair<String, List<ExternalPiece>>>
        /** Every component, in [order]. */
        fun components(): List<ComponentPiece>
        /**
         * The variables, written into [into] with their catalogs; answers how
         * many, and the names of those that arrived without a value - the secrets
         * of a file, which holds none; a copy brings them with their values.
         */
        fun carryVariables(into: Long, by: String): VariablesCarried
        /** The memory catalogs and what is in them, written into [into]; answers how many memories. */
        fun carryMemories(into: Long, by: String): Int
        /** The workspace's own memory catalog's name, for a copy that leaves memories out. */
        fun defaultMemoryCatalog(): String?
        /**
         * The workspace's answers to its plugins' parameters, written into
         * [into]; answers how many, and adds to [needs] each one that could not
         * come whole.
         */
        fun carryPluginParameters(into: Long, by: String, needs: MutableList<String>): Int
        /** Which agents each agent may ask, by name: agent name to the names it asks. */
        fun agentAsks(): Map<String, List<String>>
    }

    /** What the variable step did: how many came, and which came without their value. */
    data class VariablesCarried(val count: Int, val secrets: List<String>)

    /** One connection, MCP server or provider with its models; [carry] writes it into a workspace. */
    private class ExternalPiece(
        val name: () -> String,
        val carry: (into: Long, needs: MutableList<String>, models: MutableMap<ModelName, Long>, references: MutableList<VariableReference>) -> String,
    )

    /** One component. Compared by identity: two pieces are never the same piece. */
    private class ComponentPiece(val kind: ComponentKind, val ref: String, val name: () -> String, val envelope: () -> String)

    /**
     * Not one transaction, deliberately. The new workspace is committed first,
     * then each component in a transaction of its own, so one that cannot be
     * copied - refused by the plan, or failing in the database - is named in
     * the answer and costs nothing else. What is copied is what the answer says
     * was copied. Issue #570.
     */
    fun duplicate(
        sourceId: Long,
        name: String,
        by: String,
        /** What the copy carries; everything when it is not said. */
        parts: Set<WorkspaceCopyPart> = WorkspaceCopyPart.entries.toSet(),
        /** Told after each step, for a page showing how far the copy has got. Issue #572. */
        progress: (WorkspaceCopyProgress.Step) -> Unit = {},
    ): Copied {
        val source = workspaces.findByIdOrNull(sourceId)
            ?: throw IllegalArgumentException("There is no workspace $sourceId.")
        return carry(DatabaseOrigin(source), name, by, progress, parts)
    }

    /**
     * A workspace file brought in as a new workspace. Issue #590.
     *
     * The whole file is read and checked first - its format, its version, and
     * every row in it - so a file this installation cannot hold is refused
     * before there is a workspace to clean up. After that it is a copy like any
     * other, and answers the same way.
     */
    fun importFile(
        content: String,
        name: String,
        by: String,
        parts: Set<WorkspaceCopyPart> = WorkspaceCopyPart.entries.toSet(),
        progress: (WorkspaceCopyProgress.Step) -> Unit = {},
    ): Copied = carry(FileOrigin(readWorkspaceFile(mapper, content)), name, by, progress, parts)

    /** The name a file says its workspace had, for an import that is given none. */
    fun nameIn(content: String): String = readWorkspaceFile(mapper, content).name

    private fun carry(
        origin: Origin,
        name: String,
        by: String,
        progress: (WorkspaceCopyProgress.Step) -> Unit,
        parts: Set<WorkspaceCopyPart>,
    ): Copied {
        val wanted = name.trim()
        require(wanted.isNotEmpty()) { "Give the new workspace a name." }
        require(workspaces.findByName(wanted) == null) { "There is already a workspace called \"$wanted\"." }

        /*
         * Logged at every step, at INFO, so a copy that stops can be found from
         * the log alone. Issue #581: one sat on a Postgres installation with no
         * error and nothing written, and nothing said which step it was on. Each
         * line is written *before* the step, so the last one is where it is.
         */
        val started = System.nanoTime()
        // Read once: a copy is held to the number it started under.
        val wait = installation.workspaceCopyLockWaitSeconds()
        val from = origin.label
        log.info("Copy of {} as \"{}\" by {}: creating the workspace", from, wanted, by)
        val copy = step(wait) { workspaces.save(origin.settings(wanted)) }
        val into = requireNotNull(copy.id)
        log.info("Copy of {} into {}: workspace created", from, into)
        // Design's General catalogs come with any workspace; nothing drawn is copied into them.
        step(wait) { designCatalogs.ensureDefaults(into) }

        val counts = linkedMapOf<String, Int>()
        val problems = mutableListOf<String>()

        /*
         * Everything there is to carry, counted before anything is carried, so
         * the page has numbers from the first step rather than a sentence until
         * the components start. Issue #581: the externals step said nothing, so
         * a copy spending its time there - or stopped there - looked the same as
         * one that had not begun. A retry later does not move the goalposts.
         */
        // Only what was asked for: each part is a switch on the copy page.
        val externals = origin.externals().filter { (kind, _) -> WorkspaceCopyPart.ofExternal(kind) in parts }
        val pending = origin.components().filter { WorkspaceCopyPart.of(it.kind) in parts }.toMutableList()
        val totals = linkedMapOf<String, Int>()
        externals.forEach { (kind, pieces) -> if (pieces.isNotEmpty()) totals[kind] = pieces.size }
        pending.groupingBy { it.kind.label }.eachCount().forEach { (kind, count) -> totals[kind] = count }
        val overall = totals.values.sum()
        var carried = 0
        log.info("Copy of {} into {}: {} things to copy {}", from, into, overall, totals)
        totals.keys.firstOrNull()?.let { kind -> progress(WorkspaceCopyProgress.Step(kind, 0, totals.getValue(kind), 0, overall)) }

        fun carriedOne(kind: String) {
            counts[kind] = (counts[kind] ?: 0) + 1
            carried += 1
            progress(WorkspaceCopyProgress.Step(kind, counts.getValue(kind), totals.getValue(kind), carried, overall))
        }

        /*
         * What components point at by name, before any component. Issue #570:
         * these were never copied, so every action that sends through a
         * connection, every agent on a model and every workflow running those
         * actions arrived as "no connection called Slack outbound here" - the
         * copy of a Slack desk kept almost nothing. Copied under the same names
         * with their credentials, so every reference resolves; a credential that
         * reads a variable is pointed at the copy's once the variables have come.
         *
         * One transaction each, like the components, so a poll asking how far
         * the copy has got is answered between two of them on SQLite as well.
         * One that fails stops the copy: a component after it would point at a
         * name that is not there, and the copy would say less than it lost.
         */
        val needs = mutableListOf<String>()
        val modelIds = mutableMapOf<ModelName, Long>()
        val references = mutableListOf<VariableReference>()
        externals.forEach { (kind, pieces) ->
            pieces.forEach { piece ->
                val what = runCatching {
                    step(wait) { piece.carry(into, needs, modelIds, references) }
                }.getOrElse { why ->
                    val called = runCatching { piece.name() }.getOrDefault("?")
                    throw stopped(from, into, "$kind \"$called\"", why, wait)
                }
                log.info("Copy of {} into {}: {} \"{}\" copied", from, into, kind, what)
                carriedOne(kind)
            }
        }
        log.info("Copy of {} into {}: pointing the workspace's model settings at the copies", from, into)
        runCatching { step(wait) { remapModels(into, origin.modelChoices(), modelIds) } }
            .onFailure { why -> throw stopped(from, into, "the workspace's model settings", why, wait) }

        /*
         * Variables and memories before any component, because components name
         * them: a function's externals are variables, an agent's grants are
         * catalogs. They used to be only named, after the components, and every
         * function taking a variable failed - and every condition and workflow
         * built on it after. Secrets come with their values; see the class notes.
         */
        var secrets = emptyList<String>()
        if (WorkspaceCopyPart.VARIABLES in parts) {
            log.info("Copy of {} into {}: copying the variables", from, into)
            val carriedVariables = runCatching { step(wait) { origin.carryVariables(into, by) } }
                .getOrElse { why -> throw stopped(from, into, "the variables", why, wait) }
            counts["variable"] = carriedVariables.count
            secrets = carriedVariables.secrets
        }
        // Credentials that read a variable, now that the copy has its own.
        if (references.isNotEmpty()) {
            log.info("Copy of {} into {}: pointing credentials at the copy's variables", from, into)
            runCatching { step(wait) { pointAtVariables(into, references, needs) } }
                .onFailure { why -> throw stopped(from, into, "the credentials' variables", why, wait) }
        }
        if (WorkspaceCopyPart.MEMORIES in parts) {
            log.info("Copy of {} into {}: copying the memories", from, into)
            counts["memory"] = runCatching { step(wait) { origin.carryMemories(into, by) } }
                .getOrElse { why -> throw stopped(from, into, "the memories", why, wait) }
        } else {
            // Without them, still the one catalog every workspace has, or an agent has nowhere to remember.
            origin.defaultMemoryCatalog()?.let { catalog ->
                step(wait) {
                    memoryCatalogs.save(
                        io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = into, name = catalog, createdBy = by, isDefault = true),
                    )
                }
            }
        }

        /*
         * What the workspace answered its plugins with, after the variables and
         * connections an answer can point at. Always, like the settings: a
         * plugin is the installation's and every workspace sees it, so a copy
         * without the answers is a copy whose plugins ask again for what the
         * original was told - and whose functions fail until somebody does.
         */
        log.info("Copy of {} into {}: copying the plugins' parameters", from, into)
        val answered = runCatching { step(wait) { origin.carryPluginParameters(into, by, needs) } }
            .getOrElse { why -> throw stopped(from, into, "the plugins' parameters", why, wait) }
        if (answered > 0) counts["plugin parameter"] = answered

        /*
         * Copied kind by kind, and then again for what did not come. Issue #570:
         * inside a kind nothing is ordered - a function calling another comes
         * before or after it by id - so one that needed a later one failed, and
         * everything built on it after. Each pass retries what failed until a
         * pass carries nothing new; what is left then is genuinely missing, and
         * is reported with the reason from its last attempt.
         */
        order.forEach { kind -> if (pending.any { it.kind == kind }) counts[kind.label] = 0 }
        val lastWhy = mutableMapOf<ComponentPiece, String?>()
        var pass = 0
        while (pending.isNotEmpty()) {
            val before = pending.size
            pass += 1
            log.info("Copy of {} into {}: pass {}, {} components left", from, into, pass, before)
            pending.toList().forEach { piece ->
                log.info("Copy of {} into {}: copying {} {}", from, into, piece.kind.label, piece.ref)
                runCatching {
                    step(wait) {
                        val envelope = piece.envelope()
                        /*
                         * Planned before it is applied: the plan writes nothing
                         * and joins no transaction, so a component that cannot
                         * come is skipped with its reason.
                         */
                        val plan = importer.plan(into, envelope)
                        if (!plan.importable) throw ImportNotPossibleException(plan.problems)
                        importer.apply(into, envelope, publishAs = by.takeIf { origin is DatabaseOrigin })
                    }
                }
                    .onSuccess {
                        pending.remove(piece)
                        carriedOne(piece.kind.label)
                    }
                    .onFailure { why ->
                        lastWhy[piece] = reasonOf(why, wait)
                        log.info("Copy of {} into {}: {} {} not copied on pass {}: {}", from, into, piece.kind.label, piece.ref, pass, lastWhy[piece])
                    }
            }
            if (pending.size == before) break
        }
        /*
         * The agents each agent may ask, once every agent is here. Each is
         * imported as an envelope of its own, so one whose colleague came
         * after it found nobody of that name and lost the grant.
         */
        if (WorkspaceCopyPart.of(ComponentKind.AGENT) in parts) {
            log.info("Copy of {} into {}: pointing the agents at the agents they may ask", from, into)
            runCatching { step(wait) { wireAgentAsks(into, origin.agentAsks()) } }
                .onFailure { why -> problems += "the agents' grants to ask each other were not copied: ${reasonOf(why, wait)}" }
        }

        pending.forEach { piece ->
            val called = runCatching { piece.name() }.getOrNull() ?: piece.ref
            val why = lastWhy[piece]
            log.warn("Copying {} {} into workspace {} failed: {}", piece.kind.label, called, into, why)
            problems += "${piece.kind.label} \"$called\" was not copied: $why"
        }

        log.info(
            "Copy of {} into {}: done in {} ms, {} copied, {} not",
            from, into, (System.nanoTime() - started) / 1_000_000, carried, problems.size,
        )

        return Copied(
            workspaceId = into,
            name = wanted,
            counts = counts,
            secretsToSet = secrets,
            credentialsToSet = needs,
            problems = problems,
        )
    }

    /**
     * A step the copy cannot go on without, failed: logged with where it
     * stopped, and answered as a sentence. Issue #581.
     */
    private fun stopped(from: String, into: Long, at: String, why: Throwable, wait: Int): WorkspaceCopyStoppedException {
        val reason = reasonOf(why, wait)
        log.warn("Copy of {} into {} stopped at {}: {}", from, into, at, reason, why)
        val made = workspaces.findByIdOrNull(into)?.name ?: into.toString()
        return WorkspaceCopyStoppedException(made, at, reason)
    }

    /** A workspace on this installation, read piece by piece as the copy goes. */
    private inner class DatabaseOrigin(private val source: Workspace) : Origin {
        private val sourceId = requireNotNull(source.id)

        override val label = "workspace $sourceId \"${source.name}\""

        override fun settings(name: String) = settingsOf(source, name)

        override fun modelChoices(): Map<String, ModelName> = WORKSPACE_MODEL_CHOICES.mapNotNull { choice ->
            choice.get(source)?.let(::modelNameOf)?.let { choice.key to it }
        }.toMap()

        override fun externals() = externalsOf(sourceId).map { (kind, ids) ->
            kind to ids.map { id ->
                ExternalPiece(
                    name = { externalName(kind, id) },
                    carry = { into, needs, modelIds, references -> copyExternal(sourceId, into, kind, id, needs, modelIds, references) },
                )
            }
        }

        override fun components() = order.flatMap { kind ->
            idsOf(sourceId, kind).map { id ->
                /*
                 * Shallow, because the order above has already put everything
                 * this points at in place. Deep would export each dependency
                 * again with every component that touches it, which the
                 * importer would match by name and discard - correct, and a
                 * great deal of work to arrive at the same place.
                 */
                ComponentPiece(kind, id.toString(), { nameOf(sourceId, kind, id) }) {
                    exporter.export(sourceId, kind, id, ExportDepth.SHALLOW)
                }
            }
        }

        override fun carryVariables(into: Long, by: String) = copyVariables(sourceId, into, by)

        override fun carryMemories(into: Long, by: String) = copyMemories(sourceId, into, by)

        override fun defaultMemoryCatalog() =
            memoryCatalogs.findByWorkspaceIdOrderByNameAsc(sourceId).firstOrNull { it.isDefault }?.name

        override fun carryPluginParameters(into: Long, by: String, needs: MutableList<String>) =
            copyPluginParameters(sourceId, into, by, needs)

        override fun agentAsks(): Map<String, List<String>> {
            val held = agents.findByWorkspaceId(sourceId, Pageable.unpaged()).content.filter { !it.temporary }
            val names = held.associate { it.id to it.name }
            return held.associate { agent -> agent.name to agent.agents.mapNotNull { names[it] } }
        }
    }

    /** A workspace file, already read and checked whole. Issue #590. */
    private inner class FileOrigin(private val file: WorkspaceFileContent) : Origin {

        override val label = "file \"${file.name}\""

        override fun settings(name: String) = Workspace(name = name).also { made ->
            WORKSPACE_SETTINGS.forEach { it.read(file.settings, made) }
        }

        override fun modelChoices() = file.models

        override fun externals() = listOf(
            "connection" to file.connections.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, _, _ ->
                    /*
                     * An inherited connection reads the installation's default
                     * of the same name here, if this installation has one; one
                     * that has not is a connection of the workspace's own, and
                     * needs what the default would have given it.
                     */
                    val inherits = node.path("inherits").takeIf { it.isString }?.asString()
                    val default = inherits?.let { defaultConnections.findByName(it) }
                    val arriving = connectionFrom(node, into, default?.id)
                    // A new workspace has no variables yet - a file lists their names only - so a header reading one waits for it.
                    val unpointed = headerVariables.point(into, node, arriving.headers)
                    val made = connections.save(arriving)
                    val needed = node.path("credentialNeeded").asBoolean(false) || (inherits != null && default == null)
                    if (default == null && needed) needs += "connection ${made.name}"
                    unpointed.forEach { needs += "connection ${made.name} (its $it header)" }
                    made.name
                }
            },
            "mcp server" to file.mcpServers.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, _, _ ->
                    val arriving = mcpServerFrom(node, into)
                    val unpointed = headerVariables.point(into, node, arriving.headers)
                    val made = mcpServers.save(arriving)
                    if (node.path("credentialNeeded").asBoolean(false)) needs += "MCP server ${made.name}"
                    unpointed.forEach { needs += "MCP server ${made.name} (its $it header)" }
                    made.name
                }
            },
            "model provider" to file.providers.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, modelIds, _ ->
                    val made = providers.save(providerFrom(node, into))
                    if (node.path("credentialNeeded").asBoolean(false)) needs += "model provider ${made.name}"
                    node.path("models").values().forEach { model ->
                        val saved = models.save(modelFrom(model, requireNotNull(made.id), made.name))
                        modelIds.putIfAbsent(ModelName(made.name, saved.name), requireNotNull(saved.id))
                    }
                    made.name
                }
            },
        )

        override fun components() = order.flatMap { kind ->
            file.components.filter { it.kind == kind }.map { held ->
                ComponentPiece(kind, held.name, { held.name }) { mapper.writeValueAsString(held.envelope) }
            }
        }

        // A file holds a variable's name and nothing else, so it is listed rather than made.
        override fun carryVariables(into: Long, by: String) = VariablesCarried(0, file.variables)

        override fun carryMemories(into: Long, by: String) = 0

        override fun defaultMemoryCatalog(): String? = null

        // A file holds no plugin's answers: its plugins may not be on this installation.
        override fun carryPluginParameters(into: Long, by: String, needs: MutableList<String>) = 0

        override fun agentAsks(): Map<String, List<String>> =
            file.components.filter { it.kind == ComponentKind.AGENT }.associate { held ->
                val refs = held.envelope.findValue("agentRefs")
                held.name to (refs?.values()?.mapNotNull { it.asString(null) } ?: emptyList())
            }
    }

    /**
     * The whole workspace as one file. Issue #590.
     *
     * What [duplicate] would carry, written down: the settings, each external
     * without its credential (saying which had one), every component as a
     * shallow envelope in the order a copy brings them, and the variables by
     * name. Read in one transaction, so the file is one moment of the workspace.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    fun export(sourceId: Long): String {
        val source = workspaces.findByIdOrNull(sourceId)
            ?: throw IllegalArgumentException("There is no workspace $sourceId.")
        val root = mapper.createObjectNode()
        root.put("format", WORKSPACE_FILE_FORMAT)
        root.put("formatVersion", WORKSPACE_FILE_VERSION)
        // Only ever quoted back in a message; nothing branches on it.
        root.put("producedBy", "Orknux $version")
        root.put("exportedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))

        val workspace = root.putObject("workspace")
        workspace.put("name", source.name)
        val settings = workspace.putObject("settings")
        WORKSPACE_SETTINGS.forEach { it.write(source, settings) }
        val chosen = workspace.putObject("models")
        WORKSPACE_MODEL_CHOICES.forEach { choice ->
            val named = choice.get(source)?.let(::modelNameOf)
            if (named == null) chosen.putNull(choice.key) else chosen.putObject(choice.key).put("provider", named.provider).put("name", named.name)
        }

        val byName = org.springframework.data.domain.Sort.by("name")
        val connectionRows = root.putArray("connections")
        connections.findByWorkspaceId(sourceId, byName).forEach { held ->
            val inherits = held.connectionId?.let { defaultConnections.findByIdOrNull(it)?.name }
            val row = connectionRows.addObject()
            connectionNode(held, inherits, held.connectionId == null && hadCredential(held), row)
            headerVariables.name(sourceId, held.headers, row)
        }
        val serverRows = root.putArray("mcpServers")
        mcpServers.findByWorkspaceId(sourceId, byName).forEach { held ->
            val row = serverRows.addObject()
            mcpServerNode(held, held.secretVariableId != null || !held.secret.isNullOrBlank(), row)
            headerVariables.name(sourceId, held.headers, row)
        }
        val providerRows = root.putArray("modelProviders")
        providers.findByWorkspaceId(sourceId, byName).forEach { held ->
            val row = providerRows.addObject()
            providerNode(held, held.secretVariableId != null || !held.secret.isNullOrBlank(), row)
            val modelRows = row.putArray("models")
            models.findByProviderId(requireNotNull(held.id)).sortedBy { it.name }.forEach { modelNode(it, modelRows.addObject()) }
        }

        val components = root.putArray("components")
        order.forEach { kind ->
            idsOf(sourceId, kind).forEach { id ->
                components.add(mapper.readTree(exporter.export(sourceId, kind, id, ExportDepth.SHALLOW)))
            }
        }
        val names = root.putArray("variables")
        variables.findByWorkspaceId(sourceId).forEach { names.add(it.name) }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root)
    }

    /** `Support desk.orkx-workspace.json` - the workspace's own name, made safe to save. */
    fun fileNameFor(sourceId: Long): String {
        val name = workspaces.findByIdOrNull(sourceId)?.name ?: "workspace"
        val safe = name.map { if (it.isLetterOrDigit() || it in "-_ .") it else '-' }.joinToString("").trim(' ', '-', '.')
            .ifEmpty { "workspace" }
        return "$safe.orkx-workspace.json"
    }

    /** A model by its provider's name and its own, which is how anything outside this database names one. */
    private fun modelNameOf(modelId: Long): ModelName? {
        val model = models.findByIdOrNull(modelId) ?: return null
        val provider = providers.findByIdOrNull(model.providerId) ?: return null
        return ModelName(provider.name, model.name)
    }

    private fun hadCredential(held: io.mszymanski.orknux.connector.connection.WorkspaceConnection) =
        connectionHadCredential(held)

    /**
     * The connections, MCP servers and model providers a workspace holds, by
     * the kind the page names them under, in the order they are copied. Ids
     * only: each is read again inside the transaction that copies it.
     */
    private fun externalsOf(from: Long): List<Pair<String, List<Long>>> {
        val byName = org.springframework.data.domain.Sort.by("name")
        return listOf(
            "connection" to connections.findByWorkspaceId(from, byName).mapNotNull { it.id },
            "mcp server" to mcpServers.findByWorkspaceId(from, byName).mapNotNull { it.id },
            "model provider" to providers.findByWorkspaceId(from, byName).mapNotNull { it.id },
        )
    }

    /** What one of those is called, for a sentence about it; its id where it cannot be read. */
    private fun externalName(kind: String, id: Long): String = runCatching {
        when (kind) {
            "connection" -> connections.findByIdOrNull(id)?.name
            "mcp server" -> mcpServers.findByIdOrNull(id)?.name
            else -> providers.findByIdOrNull(id)?.name
        }
    }.getOrNull() ?: id.toString()

    /**
     * One connection, model provider with its models, or MCP server, copied
     * with its credentials. Issue #570.
     *
     * Field by field rather than by reflection, for the reason the snapshot is:
     * what is carried is a decision. A credential held as its own comes as its
     * own, re-encrypted by the converter; one read from a variable is added to
     * [references] and pointed at the copy's variable after the variables step.
     * A Slack app-level token stays behind and is named. The last check's
     * result stays behind too, being about the original. An
     * inherited connection keeps pointing at the installation's, whose
     * credential it reads, so it works as it did and needs nothing set.
     * WorkspaceDuplicateTest holds a list of every field, so a field added to
     * one of these and not decided on here fails a test.
     *
     * @return its name, for the log.
     */
    private fun copyExternal(
        from: Long,
        into: Long,
        kind: String,
        id: Long,
        needs: MutableList<String>,
        modelIds: MutableMap<ModelName, Long>,
        references: MutableList<VariableReference>,
    ): String = when (kind) {
        "connection" -> {
            val held = requireNotNull(connections.findByIdOrNull(id)?.takeIf { it.workspaceId == from })
            log.info("Copy of workspace {} into {}: connection \"{}\"", from, into, held.name)
            connections.save(
                io.mszymanski.orknux.connector.connection.WorkspaceConnection(
                    workspaceId = into,
                    connectionId = held.connectionId,
                    name = held.name,
                    type = held.type,
                    url = held.url,
                    description = held.description,
                    urlOverride = held.urlOverride,
                    grantNewAgents = held.grantNewAgents,
                    agentHttpPaths = held.agentHttpPaths,
                    agentHttpMethods = held.agentHttpMethods,
                    pluginType = held.pluginType,
                    preset = held.preset,
                    authType = held.authType,
                    smtpPort = held.smtpPort,
                    smtpUsername = held.smtpUsername,
                    smtpFrom = held.smtpFrom,
                    smtpSecurity = held.smtpSecurity,
                    mailFolder = held.mailFolder,
                    clientId = held.clientId,
                    // A header reading a variable is copied unpointed, and pointed at the copy's variable below.
                    headers = held.headers.map {
                        io.mszymanski.orknux.connector.connection.HttpHeader(it.name, it.value, variableId = null)
                    }.toMutableList(),
                ).also {
                    // The converter re-encrypts each on the way in.
                    it.secret = held.secret
                    it.userToken = held.userToken
                    it.appToken = held.appToken
                    it.clientCertificate = held.clientCertificate
                    it.clientKey = held.clientKey
                    it.clientKeyPassword = held.clientKeyPassword
                },
            ).also { copy ->
                val what = "connection ${held.name}"
                refer(references, what, from, held.secretVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.secretVariableId = id; connections.save(it) } }
                refer(references, what, from, held.userTokenVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.userTokenVariableId = id; connections.save(it) } }
                refer(references, what, from, held.clientKeyVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.clientKeyVariableId = id; connections.save(it) } }
                refer(references, what, from, held.clientKeyPasswordVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.clientKeyPasswordVariableId = id; connections.save(it) } }
                refer(references, what, from, held.clientCertificateVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.clientCertificateVariableId = id; connections.save(it) } }
                /*
                 * The app-level token too, which is what the copy listens to
                 * Slack with. One app listened to twice in one installation
                 * shares its events between the two sockets - Slack hands each
                 * event to one of them - so a copy kept listening alongside
                 * its original hears some of the mentions each; that is the
                 * operator's to settle on either connection's page, and a copy
                 * that cannot listen at all was the worse surprise.
                 */
                refer(references, what, from, held.appTokenVariableId) { id -> connections.findByIdOrNull(copy.id!!)?.let { it.appTokenVariableId = id; connections.save(it) } }
                // Each header reading a variable, by its place in the list; any kind of variable, as a header may read.
                held.headers.forEachIndexed { at, header ->
                    val variableId = header.variableId ?: return@forEachIndexed
                    references += VariableReference("$what (its ${header.name} header)", from, variableId, anyKind = true) { id ->
                        connections.findByIdOrNull(copy.id!!)?.let { it.headers.getOrNull(at)?.variableId = id; connections.save(it) }
                    }
                }
            }
            held.name
        }

        "mcp server" -> {
            val held = requireNotNull(mcpServers.findByIdOrNull(id)?.takeIf { it.workspaceId == from })
            log.info("Copy of workspace {} into {}: MCP server \"{}\"", from, into, held.name)
            mcpServers.save(
                io.mszymanski.orknux.connector.connection.McpServer(
                    workspaceId = into,
                    name = held.name,
                    address = held.address,
                    description = held.description,
                    authType = held.authType,
                    // A header reading a variable is copied unpointed, and pointed at the copy's variable below.
                    headers = held.headers.map {
                        io.mszymanski.orknux.connector.connection.HttpHeader(it.name, it.value, variableId = null)
                    }.toMutableList(),
                ).also { it.secret = held.secret },
            ).also { copy ->
                refer(references, "MCP server ${held.name}", from, held.secretVariableId) { id ->
                    mcpServers.findByIdOrNull(copy.id!!)?.let { it.secretVariableId = id; mcpServers.save(it) }
                }
                held.headers.forEachIndexed { at, header ->
                    val variableId = header.variableId ?: return@forEachIndexed
                    references += VariableReference("MCP server ${held.name} (its ${header.name} header)", from, variableId, anyKind = true) { id ->
                        mcpServers.findByIdOrNull(copy.id!!)?.let { it.headers.getOrNull(at)?.variableId = id; mcpServers.save(it) }
                    }
                }
            }
            held.name
        }

        else -> {
            val held = requireNotNull(providers.findByIdOrNull(id)?.takeIf { it.workspaceId == from })
            log.info("Copy of workspace {} into {}: model provider \"{}\"", from, into, held.name)
            val copy = providers.save(held.copied(workspaceId = into, name = held.name).also { it.secret = held.secret })
            refer(references, "model provider ${held.name}", from, held.secretVariableId) { id ->
                providers.findByIdOrNull(copy.id!!)?.let { it.secretVariableId = id; providers.save(it) }
            }
            models.findByProviderId(id).forEach { model ->
                log.info("Copy of workspace {} into {}: model \"{}\" of \"{}\"", from, into, model.name, held.name)
                val made = models.save(model.copied(providerId = requireNotNull(copy.id), name = model.name))
                modelIds.putIfAbsent(ModelName(held.name, model.name), requireNotNull(made.id))
            }
            held.name
        }
    }

    /**
     * A credential field of a copied external that reads a workspace variable,
     * to be pointed at the copy's own variable once the variables have come.
     */
    /** @param anyKind a header's, which may read a plain value as well as a secret; a credential's may not. */
    class VariableReference(
        val what: String,
        val sourceWorkspace: Long,
        val variableId: Long,
        val anyKind: Boolean = false,
        val point: (Long) -> Unit,
    )

    private fun refer(into: MutableList<VariableReference>, what: String, from: Long, variableId: Long?, point: (Long) -> Unit) {
        if (variableId != null) into += VariableReference(what, from, variableId, point = point)
    }

    /**
     * The variable a copy in [into] reads where the original read [variableId]:
     * the copy's own of the same catalog and name, or the same one where it is
     * lent by another workspace and lent to the copy too. Null where neither -
     * its part was switched off, or the lending does not reach the copy - so the
     * copy never reads another workspace's credential by accident.
     */
    private fun copiedVariable(from: Long, into: Long, variableId: Long): Long? {
        val variable = variables.findByIdOrNull(variableId) ?: return null
        if (variable.workspaceId != from) return variable.id.takeIf { sharing.usable(into, variable) }
        val catalog = variableCatalogs.findByIdOrNull(variable.catalogId)?.name ?: return null
        val copyCatalog = variableCatalogs.findByWorkspaceIdAndName(into, catalog)?.id ?: return null
        return variables.findByWorkspaceId(into).firstOrNull { it.catalogId == copyCatalog && it.name == variable.name }?.id
    }

    /**
     * Each credential that read a variable, pointed at the copy's; one that
     * cannot be is named.
     *
     * Through [SecretReferences.bind], as every save of a credential goes: the
     * copy's variable of that catalog and name is found by name, and a name is
     * not a promise that it is a secret or that the copy may read it. Written
     * straight to the column, a reference to a variable that is not one was a
     * card that looked configured and failed at the first call.
     */
    private fun pointAtVariables(into: Long, references: List<VariableReference>, needs: MutableList<String>) {
        references.forEach { reference ->
            val id = copiedVariable(reference.sourceWorkspace, into, reference.variableId)
                ?.let { found -> runCatching { if (reference.anyKind) secrets.bindAny(into, found, null) else secrets.bind(into, found, null) }.getOrNull() }
            if (id != null) reference.point(id) else if (reference.what !in needs) needs += reference.what
        }
    }

    /** Each copied agent pointed at the copies of the agents it may ask, by name. */
    private fun wireAgentAsks(into: Long, asks: Map<String, List<String>>) {
        val copies = agents.findByWorkspaceId(into, Pageable.unpaged()).content.filter { !it.temporary }.associateBy { it.name }
        asks.forEach { (name, asked) ->
            if (asked.isEmpty()) return@forEach
            val agent = copies[name] ?: return@forEach
            agent.agents = asked.mapNotNull { copies[it]?.id }.distinct().toMutableList()
            agents.save(agent)
        }
    }

    /**
     * The workspace's own model choices, pointed at the copies. Issue #570: the
     * settings were carried as ids, which named the source workspace's models -
     * a copy whose chat would think with another workspace's provider. By name
     * since #590, which is the only way a file can say it; a choice naming a
     * model that was not carried is left unset rather than guessed.
     */
    private fun remapModels(into: Long, chosen: Map<String, ModelName>, copied: Map<ModelName, Long>) {
        val copy = workspaces.findByIdOrNull(into) ?: return
        WORKSPACE_MODEL_CHOICES.forEach { choice -> choice.set(copy, chosen[choice.key]?.let { copied[it] }) }
        workspaces.save(copy)
    }

    /**
     * The workspace's own settings, carried onto the copy.
     *
     * Everything a workspace decides about itself: its compaction, its
     * ceilings, its voice - [WORKSPACE_SETTINGS] is the list, and a file writes
     * the same one. Not its roles - who may see a workspace is a decision about
     * people rather than about the setup, and copying it would silently widen
     * access to a workspace nobody has reviewed yet. Not its model choices,
     * which are pointed at the copies once those exist.
     */
    private fun settingsOf(source: Workspace, name: String) = Workspace(name = name).also { copy ->
        WORKSPACE_SETTINGS.forEach { it.copy(source, copy) }
    }

    /**
     * The variables, with the secret ones emptied.
     *
     * @return the names that arrived without a value, for somebody to set.
     */
    /**
     * The variables, in catalogs of the same names. A value comes with its
     * variable; a secret comes empty and is named in the answer, so somebody
     * decides where a credential goes rather than finding it in two places.
     */
    private fun copyVariables(from: Long, into: Long, by: String): VariablesCarried {
        val secrets = mutableListOf<String>()
        val catalogIds = variableCatalogs.findByWorkspaceIdOrderByNameAsc(from).associate { catalog ->
            val copy = variableCatalogs.findByWorkspaceIdAndName(into, catalog.name)
                ?: variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = into, name = catalog.name, createdBy = by))
            catalog.id to requireNotNull(copy.id)
        }
        var count = 0
        variables.findByWorkspaceId(from).forEach { held ->
            val catalog = catalogIds[held.catalogId] ?: return@forEach
            val secret = held.kind == io.mszymanski.orknux.server.variable.VariableKind.SECRET
            variables.save(
                io.mszymanski.orknux.server.variable.WorkspaceVariable(
                    workspaceId = into,
                    catalogId = catalog,
                    name = held.name,
                    description = held.description,
                    type = held.type,
                    kind = held.kind,
                    elementType = held.elementType,
                    customType = held.customType,
                    typeArguments = held.typeArguments,
                    /*
                     * A secret comes with its value. Copying a workspace is an
                     * administrator's, who may read every secret anyway, and a
                     * copy whose secrets arrive empty does not run until each
                     * is typed in again. A file never holds one; see FileOrigin.
                     */
                    value = held.value,
                    createdBy = by,
                ),
            )
            count += 1
        }
        return VariablesCarried(count, secrets)
    }

    /** The memory catalogs, which one is the workspace's own, and every memory in them. */
    private fun copyMemories(from: Long, into: Long, by: String): Int {
        var count = 0
        memoryCatalogs.findByWorkspaceIdOrderByNameAsc(from).forEach { catalog ->
            val copy = memoryCatalogs.save(
                io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = into, name = catalog.name, createdBy = by, isDefault = catalog.isDefault),
            )
            memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(requireNotNull(catalog.id))).forEach { memory ->
                memories.save(
                    io.mszymanski.orknux.server.memory.Memory(
                        catalogId = requireNotNull(copy.id),
                        title = memory.title,
                        content = memory.content,
                        createdBy = memory.createdBy,
                        lastModifiedBy = by,
                    ),
                )
                count += 1
            }
        }
        return count
    }

    /**
     * The workspace's answers to its plugins' parameters.
     *
     * A typed value comes as typed, and a typed secret with its value, for the
     * reason a secret variable does: copying is an administrator's, and a copy
     * whose plugins cannot run until each token is typed again is not what
     * anybody copied for. The converter re-encrypts it on the way in.
     *
     * Two kinds of answer point at a row, and are pointed at the copy's row of
     * the same name: a variable, by its catalog and name, and a connection
     * parameter, whose literal is the connection's id. A variable another
     * workspace lends stays the same variable where the copy is lent it too.
     * One whose row did not come - its part was switched off, or the lending
     * does not reach the copy - is left unanswered and named, rather than
     * pointed at the original's, which would have the copy read another
     * workspace's credential.
     *
     * @return how many answers were written.
     */
    private fun copyPluginParameters(from: Long, into: Long, by: String, needs: MutableList<String>): Int {
        val held = pluginParameters.findByWorkspaceId(from)
        if (held.isEmpty()) return 0
        val declared = mutableMapOf<Long, List<io.mszymanski.orknux.server.plugin.PluginParameterView>>()
        var count = 0
        held.forEach { answer ->
            val plugin = plugins.findByIdOrNull(answer.pluginId) ?: return@forEach
            val parameter = declared.getOrPut(answer.pluginId) { pluginDeclarations.readParameters(plugin.declaredParameters) }
                .firstOrNull { it.name == answer.name }
            val what = "plugin ${plugin.name} parameter ${answer.name}"

            var literal = answer.literalValue
            var variableId: Long? = null
            answer.variableId?.let { id -> variableId = copiedVariable(from, into, id) }
            val isConnection = parameter?.type.equals(io.mszymanski.orknux.server.plugin.PluginDeclarations.CONNECTION, ignoreCase = true)
            if (isConnection && literal != null) {
                val name = literal.trim().toLongOrNull()?.let { connections.findByIdOrNull(it) }
                    ?.takeIf { it.workspaceId == from }?.name
                literal = name?.let { connections.findByWorkspaceIdAndName(into, it) }?.id?.toString()
            }

            if (literal == null && answer.secretValue == null && variableId == null) {
                needs += what
                return@forEach
            }
            pluginParameters.save(
                io.mszymanski.orknux.server.plugin.PluginParameterSetting(
                    pluginId = answer.pluginId,
                    workspaceId = into,
                    name = answer.name,
                    literalValue = literal,
                    secretValue = answer.secretValue,
                    variableId = variableId,
                    lastModifiedBy = by,
                ),
            )
            count += 1
        }
        return count
    }

    /**
     * Everything of one kind a workspace holds.
     *
     * Unpaged, because a duplicate is all of it by definition and a page size
     * chosen here would quietly stop copying a large workspace at whatever
     * number somebody picked.
     */
    private fun idsOf(workspaceId: Long, kind: ComponentKind): List<Long> {
        val all = Pageable.unpaged()
        return when (kind) {
            ComponentKind.OBJECT -> objects.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            ComponentKind.FUNCTION -> functions.findByWorkspaceId(workspaceId).mapNotNull { it.id }
            ComponentKind.CONDITION -> conditions.findByWorkspaceId(workspaceId).mapNotNull { it.id }
            ComponentKind.TOOL -> tools.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            ComponentKind.SKILL -> skills.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            ComponentKind.ACTION -> actions.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            ComponentKind.TRIGGER -> triggers.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            ComponentKind.AGENT -> agents.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.id }
            /*
             * A workflow belongs to a workspace through an assignment rather
             * than a column, which is how one can be shared - so the ids come
             * from there, the way the exporter checks them.
             */
            ComponentKind.WORKFLOW -> assignments.findByWorkspaceId(workspaceId, all).content.mapNotNull { it.workflow.id }
        }
    }

    private fun nameOf(workspaceId: Long, kind: ComponentKind, id: Long): String =
        exporter.fileNameFor(workspaceId, kind, id)
}

/** Postgres's `lock_not_available`, which is what a `lock_timeout` running out raises. */
private const val LOCK_NOT_AVAILABLE = "55P03"

/**
 * A copy that could not go on, said where it stopped and why. Issue #581.
 *
 * The workspace it was making is left as far as it got, and named, so whoever
 * reads this knows there is something to delete or to finish by hand.
 */
class WorkspaceCopyStoppedException(val workspace: String, val at: String, val reason: String) : RuntimeException(
    "The copy stopped at $at because $reason. The workspace \"$workspace\" holds what was copied before it.",
), io.mszymanski.orknux.server.graphql.Refusal {

    override val arguments get() = mapOf("workspace" to workspace, "at" to at, "reason" to reason)
}
