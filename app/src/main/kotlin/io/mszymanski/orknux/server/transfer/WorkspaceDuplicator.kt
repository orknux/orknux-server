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
    private val skillCatalog: io.mszymanski.orknux.server.agent.WorkspaceSkillCatalog,
    private val headerVariables: HeaderVariableNames,
    private val chatHistory: ChatHistoryTransfer,
    private val feedTransfer: FeedTransfer,
    /** Which secrets nobody may carry away: a sealed one is copied as its name, and its value stays where it is. */
    private val sealing: io.mszymanski.orknux.server.variable.SealedSecrets,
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
        /** Whether a file's sealed credentials were opened and carried. */
        val credentialsOpened: Boolean = false,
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
        /** The workspace's chats, oldest first: read only where Chat history is carried. */
        fun chats(): List<ChatHistoryTransfer.Chat>
        /** The workspace's feeds, with their entries: read only where Feeds are carried. */
        fun feeds(): List<FeedTransfer.Source>
        /** Whether credentials came sealed and were opened; a copy's come with it and are not counted. */
        val credentialsOpened: Boolean get() = false
        /** Said once, before anything is carried, where something the origin holds will not come. */
        fun caveats(): List<String> = emptyList()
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
        parts: Set<WorkspaceCopyPart> = WorkspaceCopyPart.DEFAULTS,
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
        // Everything in it: a file holds only what its export was asked for, chats included.
        parts: Set<WorkspaceCopyPart> = WorkspaceCopyPart.entries.toSet(),
        progress: (WorkspaceCopyProgress.Step) -> Unit = {},
        /** What opens the file's sealed credentials; without it they stay sealed, and the import says so. */
        password: String? = null,
    ): Copied = carry(FileOrigin(readWorkspaceFile(mapper, content, password)), name, by, progress, parts)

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
        // And its own skill catalog, which the skills copied in are put beside or into by name.
        step(wait) { skillCatalog.ensure(into) }

        val counts = linkedMapOf<String, Int>()
        val problems = origin.caveats().toMutableList()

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
                        val leave = if (plan.importable) emptyList() else leavable(plan, piece, pending)
                        if (!plan.importable && leave.isEmpty()) throw ImportNotPossibleException(plan.problems)
                        importer.apply(into, envelope, exclude = leave, publishAs = by.takeIf { origin is DatabaseOrigin })
                        if (leave.isNotEmpty()) {
                            val called = runCatching { piece.name() }.getOrDefault(piece.ref)
                            problems += "${piece.kind.label} \"$called\" came without what this installation does not have: " +
                                leave.joinToString { (it.kind?.label ?: it.external?.label ?: "") + " " + it.name }
                        }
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

        /*
         * The feeds, once the workflows and connections a source reads through
         * are here. One step, as the chats are, and said rather than stopping.
         */
        if (WorkspaceCopyPart.FEEDS in parts) {
            log.info("Copy of {} into {}: copying the feeds", from, into)
            runCatching { step(wait) { feedTransfer.write(into, origin.feeds(), by, problems) } }
                .onSuccess { counts["feed"] = it }
                .onFailure { why -> problems += "the feeds were not copied: ${reasonOf(why, wait)}" }
        }

        /*
         * The chats, last: each points at its agent and model by name, so they
         * come once those are here. One step, so the history arrives whole or
         * not at all, and a failure is said rather than stopping a copy whose
         * workspace is already made.
         */
        if (WorkspaceCopyPart.CHATS in parts) {
            log.info("Copy of {} into {}: copying the chat history", from, into)
            runCatching { step(wait) { chatHistory.write(into, origin.chats(), modelIds, problems, by) } }
                .onSuccess { counts["chat"] = it }
                .onFailure { why -> problems += "the chat history was not copied: ${reasonOf(why, wait)}" }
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
            credentialsOpened = origin.credentialsOpened,
        )
    }

    /**
     * What an agent can arrive without, where nothing else stands in its way:
     * the tools, MCP servers and model it points at that are not here and will
     * not come in this copy - a plugin's tools on an installation without the
     * plugin, a server whose part was left out. Refused whole, as it was, the
     * agent was lost, and with it every chat that talked to it. Empty where
     * anything else is missing, or where what is missing is still to come on a
     * later pass, so the agent waits for it instead of arriving without it.
     */
    private fun leavable(plan: ImportPlan, piece: ComponentPiece, pending: List<ComponentPiece>): List<ComponentExclusion> {
        if (piece.kind != ComponentKind.AGENT) return emptyList()
        val missing = plan.entries.filter { it.disposition == ImportDisposition.MISSING }
        if (missing.isEmpty() || missing.any { !it.droppable }) return emptyList()
        val coming = pending.filter { it !== piece }.map { it.kind to it.ref }.toSet()
        if (missing.any { it.kind != null && (it.kind to it.name) in coming }) return emptyList()
        return missing.map { ComponentExclusion(kind = it.kind, name = it.name, external = it.external) }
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

        override fun chats() = chatHistory.read(sourceId, ::modelNameOf)

        override fun feeds() = feedTransfer.read(sourceId)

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

        override val credentialsOpened get() = file.credentials != null

        override fun caveats() =
            if (file.credentialsLeftSealed) listOf("the file's credentials were not opened, because no password was given; they need setting again") else emptyList()

        /** One external's opened credentials, or a missing node where there are none. */
        private fun credentialsOf(kind: String, name: String) = file.credentials?.path(kind)?.path(name)

        private fun credential(of: tools.jackson.databind.JsonNode?, field: String): String? =
            of?.path(field)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotEmpty() }

        /**
         * Each credential field of [node] that reads a variable, as a reference
         * found by name once the variables are made; and each header that does.
         */
        private fun referTo(node: tools.jackson.databind.JsonNode, what: String, references: MutableList<VariableReference>, point: (String, Long) -> Unit) {
            node.path("variableRefs").properties().forEach { (field, named) ->
                val catalog = named.path("catalog").asString("")
                val name = named.path("name").asString("")
                if (catalog.isNotEmpty() && name.isNotEmpty()) references += VariableReference(what, 0, 0, named = catalog to name) { id -> point(field, id) }
            }
        }

        /** Each header of [node] reading a variable that was not there yet, as a reference found once the variables are made. */
        private fun referHeaders(node: tools.jackson.databind.JsonNode, what: String, unpointed: List<String>, references: MutableList<VariableReference>, point: (Int, Long) -> Unit) {
            node.path("headers").values().forEachIndexed { at, entry ->
                if (!entry.path("fromVariable").asBoolean(false)) return@forEachIndexed
                val header = entry.path("name").asString("")
                if (header !in unpointed) return@forEachIndexed
                val named = entry.path("variable")
                references += VariableReference("$what (its $header header)", 0, 0, anyKind = true, named = named.path("catalog").asString("") to named.path("name").asString("")) { id -> point(at, id) }
            }
        }

        override fun settings(name: String) = Workspace(name = name).also { made ->
            WORKSPACE_SETTINGS.forEach { it.read(file.settings, made) }
        }

        override fun modelChoices() = file.models

        override fun externals() = listOf(
            "connection" to file.connections.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, _, references ->
                    /*
                     * An inherited connection reads the installation's default
                     * of the same name here, if this installation has one; one
                     * that has not is a connection of the workspace's own, and
                     * needs what the default would have given it.
                     */
                    val inherits = node.path("inherits").takeIf { it.isString }?.asString()
                    val default = inherits?.let { defaultConnections.findByName(it) }
                    val arriving = connectionFrom(node, into, default?.id)
                    // The credentials, where the file's were opened. The converter encrypts each with this installation's key.
                    val opened = credentialsOf("connections", arriving.name)
                    credential(opened, "secret")?.let { arriving.secret = it }
                    credential(opened, "userToken")?.let { arriving.userToken = it }
                    credential(opened, "appToken")?.let { arriving.appToken = it }
                    credential(opened, "clientCertificate")?.let { arriving.clientCertificate = it }
                    credential(opened, "clientKey")?.let { arriving.clientKey = it }
                    credential(opened, "clientKeyPassword")?.let { arriving.clientKeyPassword = it }
                    // The variables come after the externals, so a header reading one is pointed once they have.
                    val unpointed = headerVariables.point(into, node, arriving.headers)
                    val made = connections.save(arriving)
                    val what = "connection ${made.name}"
                    val carried = opened != null && !opened.isMissingNode && opened.size() > 0
                    val refers = node.path("variableRefs").size() > 0
                    val needed = node.path("credentialNeeded").asBoolean(false) || (inherits != null && default == null)
                    if (default == null && needed && !carried && !refers) needs += what
                    referTo(node, what, references) { field, id ->
                        connections.findByIdOrNull(made.id!!)?.let {
                            when (field) {
                                "secret" -> it.secretVariableId = id
                                "userToken" -> it.userTokenVariableId = id
                                "appToken" -> it.appTokenVariableId = id
                                "clientCertificate" -> it.clientCertificateVariableId = id
                                "clientKey" -> it.clientKeyVariableId = id
                                "clientKeyPassword" -> it.clientKeyPasswordVariableId = id
                            }
                            connections.save(it)
                        }
                    }
                    referHeaders(node, what, unpointed, references) { at, id ->
                        connections.findByIdOrNull(made.id!!)?.let { it.headers.getOrNull(at)?.variableId = id; connections.save(it) }
                    }
                    made.name
                }
            },
            "mcp server" to file.mcpServers.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, _, references ->
                    val arriving = mcpServerFrom(node, into)
                    val opened = credential(credentialsOf("mcpServers", arriving.name), "secret")
                    opened?.let { arriving.secret = it }
                    val unpointed = headerVariables.point(into, node, arriving.headers)
                    val made = mcpServers.save(arriving)
                    val what = "MCP server ${made.name}"
                    if (node.path("credentialNeeded").asBoolean(false) && opened == null && node.path("variableRefs").size() == 0) needs += what
                    referTo(node, what, references) { _, id -> mcpServers.findByIdOrNull(made.id!!)?.let { it.secretVariableId = id; mcpServers.save(it) } }
                    referHeaders(node, what, unpointed, references) { at, id ->
                        mcpServers.findByIdOrNull(made.id!!)?.let { it.headers.getOrNull(at)?.variableId = id; mcpServers.save(it) }
                    }
                    made.name
                }
            },
            "model provider" to file.providers.map { node ->
                ExternalPiece({ node.path("name").asString("?") }) { into, needs, modelIds, references ->
                    val arriving = providerFrom(node, into)
                    val opened = credential(credentialsOf("providers", arriving.name), "secret")
                    opened?.let { arriving.secret = it }
                    val made = providers.save(arriving)
                    if (node.path("credentialNeeded").asBoolean(false) && opened == null && node.path("variableRefs").size() == 0) needs += "model provider ${made.name}"
                    referTo(node, "model provider ${made.name}", references) { _, id -> providers.findByIdOrNull(made.id!!)?.let { it.secretVariableId = id; providers.save(it) } }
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

        /*
         * Made whole where the file carries them (version 2): every catalog and
         * variable, a value variable with its value, a secret with the value
         * the opened credentials hold for it. A secret that came without one
         * is named, to be set; so is every variable of a file that only lists
         * their names (version 1).
         */
        override fun carryVariables(into: Long, by: String): VariablesCarried {
            if (file.variableCatalogs.isEmpty()) return VariablesCarried(0, file.variables)
            val unset = mutableListOf<String>()
            var count = 0
            file.variableCatalogs.forEach { catalog ->
                val made = variableCatalogs.findByWorkspaceIdAndName(into, catalog.name)
                    ?: variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = into, name = catalog.name, createdBy = by))
                catalog.variables.forEach { variable ->
                    val secret = variable.kind == io.mszymanski.orknux.server.variable.VariableKind.SECRET
                    val value = if (secret) credential(file.credentials?.path("variables")?.path(catalog.name), variable.name) else variable.value
                    if (secret && value == null) unset += variable.name
                    variables.save(
                        io.mszymanski.orknux.server.variable.WorkspaceVariable(
                            workspaceId = into,
                            catalogId = requireNotNull(made.id),
                            name = variable.name,
                            description = variable.description,
                            type = variable.type,
                            kind = variable.kind,
                            elementType = variable.elementType,
                            customType = variable.customType,
                            typeArguments = variable.typeArguments,
                            value = value,
                            createdBy = by,
                        ),
                    )
                    count += 1
                }
            }
            return VariablesCarried(count, unset)
        }

        // The catalogs and what is in them, where the file was exported with Memories.
        override fun carryMemories(into: Long, by: String): Int {
            var count = 0
            file.memoryCatalogs.forEach { catalog ->
                val made = memoryCatalogs.save(
                    io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = into, name = catalog.name, createdBy = by, isDefault = catalog.isDefault),
                )
                catalog.memories.forEach { memory ->
                    memories.save(
                        io.mszymanski.orknux.server.memory.Memory(
                            catalogId = requireNotNull(made.id),
                            title = memory.title,
                            content = memory.content,
                            createdBy = memory.createdBy ?: by,
                            lastModifiedBy = by,
                        ),
                    )
                    count += 1
                }
            }
            return count
        }

        // A file without memories still makes the one catalog every workspace has.
        override fun defaultMemoryCatalog(): String? = file.memoryCatalogs.firstOrNull { it.isDefault }?.name

        override fun chats() = file.chats

        override fun feeds() = file.feeds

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
     * name - each only where its part is in [parts], the settings always.
     * Variables, Memories, Feeds and Chat history are written in full where
     * asked for, and a file holding any of them says format version 2, so an
     * installation that would read past them refuses it rather than import
     * less than it holds. Given a [password], the credentials are written too
     * - each external's, and the secret variables' values - sealed with it;
     * see [SealedCredentials].
     * Read in one transaction, so the file is one moment of the workspace.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    fun export(sourceId: Long, parts: Set<WorkspaceCopyPart> = WorkspaceCopyPart.DEFAULTS, password: String? = null): String {
        val source = workspaces.findByIdOrNull(sourceId)
            ?: throw IllegalArgumentException("There is no workspace $sourceId.")
        val root = mapper.createObjectNode()
        root.put("format", WORKSPACE_FILE_FORMAT)
        val whole = password != null || listOf(WorkspaceCopyPart.VARIABLES, WorkspaceCopyPart.MEMORIES, WorkspaceCopyPart.CHATS, WorkspaceCopyPart.FEEDS).any { it in parts }
        // What is sealed at the end, where a password was given: by external kind, then name, then field.
        val sealedUp = mapper.createObjectNode()
        root.put("formatVersion", if (whole) WORKSPACE_FILE_VERSION else 1)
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
        connections.findByWorkspaceId(sourceId, byName).takeIf { WorkspaceCopyPart.CONNECTIONS in parts }.orEmpty().forEach { held ->
            val inherits = held.connectionId?.let { defaultConnections.findByIdOrNull(it)?.name }
            val row = connectionRows.addObject()
            connectionNode(held, inherits, held.connectionId == null && hadCredential(held), row)
            headerVariables.name(sourceId, held.headers, row)
            namedRefs(
                sourceId, row,
                "secret" to held.secretVariableId, "userToken" to held.userTokenVariableId, "appToken" to held.appTokenVariableId,
                "clientCertificate" to held.clientCertificateVariableId, "clientKey" to held.clientKeyVariableId,
                "clientKeyPassword" to held.clientKeyPasswordVariableId,
            )
            if (password != null && held.connectionId == null) {
                sealed(
                    sealedUp, "connections", held.name,
                    "secret" to held.secret, "userToken" to held.userToken, "appToken" to held.appToken,
                    "clientCertificate" to held.clientCertificate, "clientKey" to held.clientKey, "clientKeyPassword" to held.clientKeyPassword,
                )
            }
        }
        val serverRows = root.putArray("mcpServers")
        mcpServers.findByWorkspaceId(sourceId, byName).takeIf { WorkspaceCopyPart.MCP_SERVERS in parts }.orEmpty().forEach { held ->
            val row = serverRows.addObject()
            mcpServerNode(held, held.secretVariableId != null || !held.secret.isNullOrBlank(), row)
            headerVariables.name(sourceId, held.headers, row)
            namedRefs(sourceId, row, "secret" to held.secretVariableId)
            if (password != null) sealed(sealedUp, "mcpServers", held.name, "secret" to held.secret)
        }
        val providerRows = root.putArray("modelProviders")
        providers.findByWorkspaceId(sourceId, byName).takeIf { WorkspaceCopyPart.MODELS in parts }.orEmpty().forEach { held ->
            val row = providerRows.addObject()
            providerNode(held, held.secretVariableId != null || !held.secret.isNullOrBlank(), row)
            namedRefs(sourceId, row, "secret" to held.secretVariableId)
            if (password != null) sealed(sealedUp, "providers", held.name, "secret" to held.secret)
            val modelRows = row.putArray("models")
            models.findByProviderId(requireNotNull(held.id)).sortedBy { it.name }.forEach { modelNode(it, modelRows.addObject()) }
        }

        val components = root.putArray("components")
        order.filter { WorkspaceCopyPart.of(it) in parts }.forEach { kind ->
            idsOf(sourceId, kind).forEach { id ->
                components.add(mapper.readTree(exporter.export(sourceId, kind, id, ExportDepth.SHALLOW)))
            }
        }
        val names = root.putArray("variables")
        if (WorkspaceCopyPart.VARIABLES in parts) {
            val held = variables.findByWorkspaceId(sourceId)
            held.forEach { names.add(it.name) }
            // Whole, catalog by catalog: a value variable with its value, a secret's only sealed.
            val catalogRows = root.putArray("variableCatalogs")
            variableCatalogs.findByWorkspaceIdOrderByNameAsc(sourceId).forEach { catalog ->
                val row = catalogRows.addObject().put("name", catalog.name)
                val rows = row.putArray("variables")
                held.filter { it.catalogId == catalog.id }.sortedBy { it.name }.forEach { variable ->
                    val one = rows.addObject()
                    one.put("name", variable.name)
                    variable.description?.let { one.put("description", it) }
                    one.put("type", variable.type.name)
                    one.put("kind", variable.kind.name)
                    variable.elementType?.let { one.put("elementType", it.name) }
                    variable.customType?.let { one.put("customType", it) }
                    variable.typeArguments?.let { one.put("typeArguments", it) }
                    if (variable.kind == io.mszymanski.orknux.server.variable.VariableKind.SECRET) {
                        // A sealed secret leaves as its name only, password or not.
                        if (password != null && !sealing.sealed(variable)) sealed(sealedUp.withObjectProperty("variables"), catalog.name, variable.name, "value" to variable.value)
                    } else {
                        variable.value?.let { one.put("value", it) }
                    }
                }
            }
        }
        if (WorkspaceCopyPart.MEMORIES in parts) {
            val catalogRows = root.putArray("memoryCatalogs")
            memoryCatalogs.findByWorkspaceIdOrderByNameAsc(sourceId).forEach { catalog ->
                val row = catalogRows.addObject()
                row.put("name", catalog.name)
                row.put("default", catalog.isDefault)
                val held = row.putArray("memories")
                memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(requireNotNull(catalog.id))).reversed().forEach { memory ->
                    held.addObject().put("title", memory.title).put("content", memory.content).put("createdBy", memory.createdBy)
                }
            }
        }
        if (WorkspaceCopyPart.FEEDS in parts) {
            val feedRows = root.putArray("feeds")
            feedTransfer.read(sourceId).forEach { source -> writeFeed(source, feedRows.addObject()) }
        }
        if (WorkspaceCopyPart.CHATS in parts) {
            val chatRows = root.putArray("chats")
            chatHistory.read(sourceId, ::modelNameOf).forEach { chat -> writeChat(chat, chatRows.addObject()) }
        }
        // A secret variable's value is sealed under its catalog and name, flattened to that pair.
        sealedUp.path("variables").takeIf { it.isObject }?.let { byCatalog ->
            val flat = mapper.createObjectNode()
            byCatalog.properties().forEach { (catalog, held) -> held.properties().forEach { (name, fields) -> flat.withObjectProperty(catalog).set(name, fields.path("value")) } }
            sealedUp.set("variables", flat)
        }
        if (password != null) root.set("credentials", SealedCredentials.seal(mapper, sealedUp, password))
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root)
    }

    /** Each credential field of an external that reads one of [from]'s variables, by the variable's catalog and name. */
    private fun namedRefs(from: Long, row: tools.jackson.databind.node.ObjectNode, vararg fields: Pair<String, Long?>) {
        val named = fields.mapNotNull { (field, id) -> variableNameOf(from, id)?.let { field to it } }
        if (named.isEmpty()) return
        val refs = row.putObject("variableRefs")
        named.forEach { (field, at) -> refs.putObject(field).put("catalog", at.first).put("name", at.second) }
    }

    /** The non-empty ones of [fields], put under [kind] and [name] in what will be sealed. */
    private fun sealed(into: tools.jackson.databind.node.ObjectNode, kind: String, name: String, vararg fields: Pair<String, String?>) {
        val held = fields.filter { !it.second.isNullOrEmpty() }
        if (held.isEmpty()) return
        val row = into.withObjectProperty(kind).withObjectProperty(name)
        held.forEach { (field, value) -> row.put(field, value) }
    }

    private fun writeFeed(source: FeedTransfer.Source, row: tools.jackson.databind.node.ObjectNode) {
        fun put(key: String, value: String?) = if (value == null) row.putNull(key) else row.put(key, value)
        row.put("kind", source.kind.name)
        row.put("name", source.name)
        put("url", source.url)
        put("siteUrl", source.siteUrl)
        put("workflow", source.workflow)
        if (source.fetchMinutes == null) row.putNull("fetchMinutes") else row.put("fetchMinutes", source.fetchMinutes)
        put("searchQuery", source.searchQuery)
        row.put("searchNews", source.searchNews)
        put("fediverseInstance", source.fediverseInstance)
        put("fediverseTarget", source.fediverseTarget)
        put("mastodonTimeline", source.mastodonTimeline?.name)
        put("lemmySort", source.lemmySort?.name)
        put("peertubeListing", source.peertubeListing?.name)
        put("lemmyReads", source.lemmyReads?.name)
        row.put("fediverseSensitive", source.fediverseSensitive)
        row.put("createdBy", source.createdBy)
        row.put("shared", source.shared)
        val lists = row.putArray("lists")
        source.placements.forEach { at ->
            lists.addObject().put("user", at.user).put("list", at.list).put("isDefault", at.isDefault).put("collapsed", at.collapsed).put("shared", at.shared)
        }
        val entries = row.putArray("items")
        source.items.forEach { item ->
            val one = entries.addObject()
            fun at(key: String, value: String?) = if (value == null) one.putNull(key) else one.put(key, value)
            one.put("guid", item.guid)
            one.put("title", item.title)
            at("link", item.link)
            at("summary", item.summary)
            at("content", item.content)
            at("author", item.author)
            at("imageUrl", item.imageUrl)
            one.put("publishedAt", item.publishedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            at("discussionUrl", item.discussionUrl)
            if (item.points == null) one.putNull("points") else one.put("points", item.points)
            if (item.commentCount == null) one.putNull("commentCount") else one.put("commentCount", item.commentCount)
            one.put("sensitive", item.sensitive)
            item.media?.let { media ->
                val audio = one.putObject("media").put("url", media.url)
                if (media.type == null) audio.putNull("type") else audio.put("type", media.type)
                if (media.bytes == null) audio.putNull("bytes") else audio.put("bytes", media.bytes)
                if (media.durationSeconds == null) audio.putNull("durationSeconds") else audio.put("durationSeconds", media.durationSeconds)
                if (media.episode == null) audio.putNull("episode") else audio.put("episode", media.episode)
                if (media.season == null) audio.putNull("season") else audio.put("season", media.season)
                if (media.explicit == null) audio.putNull("explicit") else audio.put("explicit", media.explicit)
            }
            val marks = one.putArray("states")
            item.states.forEach { state ->
                val mark = marks.addObject().put("user", state.user).put("bookmarked", state.bookmarked)
                if (state.readAt == null) mark.putNull("readAt") else mark.put("readAt", state.readAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                if (state.position != null) mark.put("position", state.position)
            }
        }
    }

    private fun writeChat(chat: ChatHistoryTransfer.Chat, row: tools.jackson.databind.node.ObjectNode) {
        row.put("title", chat.title)
        row.put("owner", chat.owner)
        row.put("pinned", chat.pinned)
        if (chat.agent == null) row.putNull("agent") else row.put("agent", chat.agent)
        if (chat.model == null) row.putNull("model") else row.putObject("model").put("provider", chat.model.provider).put("name", chat.model.name)
        row.put("createdAt", chat.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        val lines = row.putArray("messages")
        chat.lines.forEach { line ->
            val one = lines.addObject().put("type", line.type).put("content", line.content)
            if (line.at == null) one.putNull("at") else one.put("at", line.at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        }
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
                    tenantId = held.tenantId,
                    installationId = held.installationId,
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
        /** A file's reference: the variable by its catalog and name, found in the new workspace rather than in [sourceWorkspace]. */
        val named: Pair<String, String>? = null,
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
    /** The variable [name] in [into]'s catalog [catalog], where both are there. */
    private fun namedVariable(into: Long, catalog: String, name: String): Long? =
        variableCatalogs.findByWorkspaceIdAndName(into, catalog)?.id?.let { variables.findByCatalogIdAndName(it, name)?.id }

    /** A variable of [from] by its catalog and name, which is how a file names it; null for one another workspace lends. */
    private fun variableNameOf(from: Long, variableId: Long?): Pair<String, String>? {
        val variable = variableId?.let { variables.findByIdOrNull(it) }?.takeIf { it.workspaceId == from } ?: return null
        val catalog = variableCatalogs.findByIdOrNull(variable.catalogId)?.name ?: return null
        return catalog to variable.name
    }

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
            val id = (reference.named?.let { (catalog, name) -> namedVariable(into, catalog, name) } ?: copiedVariable(reference.sourceWorkspace, into, reference.variableId))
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
            val sealed = sealing.sealed(held)
            if (sealed) secrets += held.name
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
                    value = if (sealed) null else held.value,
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
