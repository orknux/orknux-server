package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * The workspace's memory, as an agent reads and writes it.
 *
 * A built-in rather than one of the workspace's tools, because a workspace tool
 * is JavaScript in a sandbox with no IO — it cannot read a table, and widening
 * the sandbox so it could would be a hole opened for one feature. So the lookup
 * is implemented here and offered to agents as something they may call.
 *
 * What an agent may touch is what it was granted: [Agent.memoryCatalogs] names
 * the catalogs, and an agent granted none reaches nothing. That is the point of
 * the grant — everything the workspace knows is rarely what one agent should be
 * given, and an agent that can read every catalog by default makes the grant a
 * decoration. The same grant covers saving, because "remember this" is the
 * other half of "what do we know".
 */
@Service
class MemoryTool(
    private val catalogs: MemoryCatalogRepository,
    private val memories: MemoryRepository,
    private val auditRecorder: WorkspaceAuditRecorder,
    /** The same bin the browser's delete fills: an agent's delete is not a way round it. */
    private val recycleBin: io.mszymanski.orknux.server.recyclebin.RecycleBin? = null,
    /** A person's own catalog, for their own conversations (Orknux Personal). */
    private val personal: io.mszymanski.orknux.server.personal.PersonalMemories? = null,
) {

    /** What this looks like to an agent choosing whether to call it. */
    fun descriptor(): ToolDescriptor = DESCRIPTOR

    /** The writing half, offered beside the reading one. */
    fun saveDescriptor(): ToolDescriptor = SAVE_DESCRIPTOR

    /** Correcting and removing what was written down. Issue #571. */
    fun updateDescriptor(): ToolDescriptor = UPDATE_DESCRIPTOR

    fun deleteDescriptor(): ToolDescriptor = DELETE_DESCRIPTOR

    /**
     * The four memory tools as this agent is handed them, its catalogs named.
     *
     * The descriptions said "Optional while the agent holds exactly one", which
     * a model cannot act on: it is never told how many it holds, or what they
     * are called. Models - frontier ones included - left the catalog out, were
     * refused with the list, and tried again. Named in the parameter, as an
     * enum and in words, the first call is the right one.
     *
     * Read once per offering like every other grant, so the tool list a round
     * sends does not move while a turn runs.
     */
    fun descriptorsFor(agent: Agent, person: String? = null): List<ToolDescriptor> {
        val held = catalogsFor(agent, person)
        val names = held.map { it.name }
        val own = person?.let { held.lastOrNull()?.name }
        if (names.isEmpty()) return listOf(DESCRIPTOR, SAVE_DESCRIPTOR, UPDATE_DESCRIPTOR, DELETE_DESCRIPTOR)
        val listed = names.joinToString(", ")
        val search = ToolParameter(
            "catalog",
            "Restrict to one catalog. Optional: leave it out to search all of: $listed.",
            required = false,
            allowed = names,
        )
        fun writing(verb: String) = if (own != null) {
            ToolParameter(
                "catalog",
                "The catalog $verb. Optional: left out it is $own, the private catalog of the person you are talking to, " +
                    "which only they see; name one of the workspace's ($listed) for something the workspace should know.",
                required = false,
                allowed = names,
            )
        } else if (names.size == 1) {
            ToolParameter("catalog", "The catalog $verb. Optional: this agent holds one, ${names.single()}.", required = false, allowed = names)
        } else {
            ToolParameter("catalog", "The catalog $verb. Required: one of $listed.", required = true, allowed = names)
        }
        fun ToolDescriptor.withCatalog(parameter: ToolParameter) =
            copy(parameters = parameters.map { if (it.name == "catalog") parameter else it })
        return listOf(
            DESCRIPTOR.withCatalog(search),
            SAVE_DESCRIPTOR.withCatalog(writing("to save into")),
            UPDATE_DESCRIPTOR.withCatalog(writing("the memory is in")),
            DELETE_DESCRIPTOR.withCatalog(writing("the memory is in")),
        )
    }

    /**
     * The catalogs this agent may read, as the screen would name them.
     *
     * A granted name that no longer matches a catalog is dropped rather than
     * failing: catalogs are granted by name, and a rename should cost an agent
     * one grant, not every call it makes.
     */
    fun catalogsFor(agent: Agent, person: String? = null): List<MemoryCatalogView> {
        val granted = agent.memoryCatalogs.toSet()
        // The workspace's catalogs it was granted, and - in a person's own conversation - theirs, last (Orknux Personal).
        val shared = if (granted.isEmpty()) emptyList() else catalogs.findByWorkspaceIdOrderByNameAsc(agent.workspaceId).filter { it.name in granted }
        // Read, never made, here: a briefing and a search run inside reads, and a catalog is made when something is saved.
        val own = person?.let { personal?.existing(agent.workspaceId, it) }
        val views = (shared + listOfNotNull(own))
            .map { MemoryCatalogView(
                id = requireNotNull(it.id),
                workspaceId = it.workspaceId,
                name = it.name,
                memoryCount = memories.countByCatalogId(requireNotNull(it.id)).toInt(),
                createdAt = it.createdAt.toString(),
                createdBy = it.createdBy,
                isDefault = it.isDefault,
            ) }
        // Theirs, before anything is in it: named, so the agent can write to it, and made on the first save.
        return if (person != null && personal != null && own == null) {
            views + MemoryCatalogView(
                id = UNMADE,
                workspaceId = agent.workspaceId,
                name = io.mszymanski.orknux.server.personal.PersonalMemories.nameFor(person),
                memoryCount = 0,
                createdAt = java.time.OffsetDateTime.now().toString(),
                createdBy = person,
                isDefault = false,
                personal = true,
            )
        } else {
            views
        }
    }

    /**
     * Searches the catalogs this agent holds, best match first.
     *
     * ### Why it is words rather than the string
     *
     * It was one `contains` over the whole query, which is a search that only
     * answers a question somebody already knows the answer to. A memory reading
     * "order-processing-service is abbreviated as OPS" was not found by "what
     * does OPS stand for", by "OPS abbreviation", or by anything except a
     * fragment of its own text - so an agent that had written something down
     * could not find it again, said it knew nothing, and the row sat there. The
     * strictness was invisible: an empty list looks the same whether nothing
     * matched or nothing is there.
     *
     * So every word of the query is looked for on its own, a memory is scored by
     * how many of them it carries and where, and what comes back is in that
     * order.
     *
     * Any word rather than all of them, which is the opposite of the connection
     * search and deliberately: a query there names one thing and is narrowing,
     * while a question put to memory is a handful of words about a subject and
     * most of them will not appear anywhere. Ranking is what keeps that useful -
     * the memory carrying three of the words comes above the one carrying one.
     *
     * ### What it is not
     *
     * Not an index. What is searched is the granted catalogs read into memory,
     * which is what this already did: a workspace's memory is tens or hundreds
     * of short rows, and a tsvector would be a Postgres answer in a product that
     * also runs on SQLite. If a catalog grows past what is comfortable to read
     * whole, that is the point to put an index behind this, and the shape of the
     * answer would not change.
     *
     * A blank query returns what is there, newest first, rather than nothing: an
     * agent asking "what do you know" is a reasonable first move. The limit is
     * capped, because what comes back is going into a prompt.
     */
    fun search(agent: Agent, query: String?, catalog: String?, limit: Int = DEFAULT_LIMIT, person: String? = null): List<MemoryResult> {
        val allowed = catalogsFor(agent, person)
            .filter { catalog == null || it.name.equals(catalog, ignoreCase = true) }
        if (allowed.isEmpty()) return emptyList()

        val byName = allowed.associateBy { it.id }
        val held = memories.findByCatalogIdInOrderByLastModifiedAtDesc(byName.keys)
        val wanted = wordsOf(query)

        /*
         * Asked nothing, as against asked something that came to nothing.
         *
         * A blank query is "show me what is there" and answers with the lot. A
         * query whose every word was dropped - "what is the" - is a question
         * that matched nothing, and handing back the whole catalogue there would
         * be answering something nobody asked. The two look identical after the
         * words are taken out, which is why this is asked of the query itself.
         */
        val found = when {
            query.isNullOrBlank() ->
                // What is there, newest change first, which is the order this
                // list has always come back in.
                held

            wanted.isEmpty() -> emptyList()

            else ->
                held.map { it to score(it, wanted) }
                    .filter { (_, score) -> score > 0 }
                    // Best first, and the newest of an equal pair first: `held`
                    // is already in that order and this sort is stable.
                    .sortedByDescending { (_, score) -> score }
                    .map { (memory, _) -> memory }
        }

        return found
            .take(limit.coerceIn(1, MAX_LIMIT))
            .map { memory ->
                MemoryResult(
                    catalog = byName.getValue(memory.catalogId).name,
                    title = memory.title,
                    content = memory.content,
                    addedBy = memory.createdBy,
                )
            }
    }

    /**
     * The words worth looking for, out of what was asked.
     *
     * One-letter words are dropped because they match everything, and so are the
     * few that carry no subject of their own: a question is mostly "what", "the"
     * and "is", and a memory scoring a point for each of those would be ranked
     * by how wordy it is rather than by what it is about.
     */
    private fun wordsOf(query: String?): List<String> =
        query?.lowercase()?.split(NOT_A_WORD).orEmpty()
            .filter { it.length > 1 && it !in EMPTY_WORDS }
            .distinct()

    /**
     * How well one memory answers those words.
     *
     * A word in the title is worth more than the same word in the body: a title
     * is what somebody filed it under, so a memory called "OPS abbreviation" is
     * more about OPS than one that mentions it in passing.
     */
    private fun score(memory: Memory, words: List<String>): Int {
        val title = memory.title.lowercase()
        val content = memory.content.lowercase()
        return words.sumOf { word ->
            when {
                carries(title, word) -> TITLE_WORTH
                carries(content, word) -> CONTENT_WORTH
                else -> 0
            }
        }
    }

    /**
     * Whether a text carries a word, by the word rather than by the letters.
     *
     * `contains` alone makes "ops" match "operations" and "cops", which is how a
     * three-letter query comes back with everything in the catalogue. So the
     * match is against the text's own words.
     *
     * One of the two may be a prefix of the other, which is as much stemming as
     * is worth having without a language to do it in - "abbreviations" finds
     * "abbreviation" and the other way round. Both directions, because which of
     * the two happens to be the plural is not something either side controls:
     * the question is typed by a person and the memory was written by whoever
     * wrote it.
     *
     * The shorter of the two has to be [STEM] long before a prefix counts. A
     * question asking about "ops" must not match a memory about "operations",
     * and without a floor the prefix rule brings back exactly what taking
     * `contains` out was for.
     */
    private fun carries(text: String, word: String): Boolean =
        text.split(NOT_A_WORD).any { held ->
            held == word ||
                (minOf(held.length, word.length) >= STEM && (held.startsWith(word) || word.startsWith(held)))
        }

    /**
     * Writes one memory into a catalog this agent holds.
     *
     * The same grant the search reads: an agent given a catalog can add to what
     * it holds, because "remember this" is the other half of "what do we know" —
     * and an agent that can only read is an agent whose lessons die with the
     * conversation. The catalog may be left unsaid only while the agent holds
     * exactly one, so nothing is ever filed somewhere by tie-break.
     *
     * A title already present in the catalog is updated rather than doubled:
     * the title is how a memory is addressed, and two under one name are one an
     * agent finds and one it never sees again. The author is the agent's name,
     * so the card and the audit both say who wrote it.
     *
     * Refusals are thrown in words the model can act on; the caller turns them
     * into an error result rather than a failed conversation.
     *
     * The audit line is [WorkspaceAuditRecorder.recordAutomated] and names the
     * agent, which is not a detail. `record` reads the signed-in user and
     * *fails* where there is none - and an agent answering a Slack message, a
     * workflow node or a task has none. So every save from those three came back
     * "No authenticated user to attribute this change to", and because the
     * audit throws inside this transaction the memory was rolled back with it:
     * the agent was told it could not remember, or told the person it had, and
     * nothing was ever written. It only worked from a chat, which is the one
     * place a person is signed in.
     *
     * The actor is the agent's name, which is what [Memory.createdBy] already
     * records - so the row and the log agree on who wrote it.
     */
    @Transactional
    fun save(agent: Agent, catalog: String?, title: String?, content: String?, person: String? = null): MemorySaved {
        val into = writableCatalog(agent, catalog, person)

        val said = title?.trim().orEmpty()
        val kept = content?.trim().orEmpty()
        if (said.isEmpty()) throw MemorySaveRefusedException("A memory needs a title")
        if (said.length > MAX_TITLE) throw MemorySaveRefusedException("A title fits in $MAX_TITLE characters")
        if (kept.isEmpty()) throw MemorySaveRefusedException("A memory needs content")

        val now = java.time.OffsetDateTime.now()
        val existing = memories.findByCatalogIdAndTitle(into.id, said)
        if (existing != null) {
            existing.content = kept
            existing.lastModifiedAt = now
            existing.lastModifiedBy = agent.name
            auditRecorder.recordAutomated(
                into.workspaceId,
                WorkspaceAuditCategory.MEMORY,
                "Memory $said updated in ${into.name} by the agent ${agent.name}",
                actor = agent.name,
            )
            return MemorySaved(catalog = into.name, title = said, updated = true)
        }

        memories.save(
            Memory(
                catalogId = into.id,
                title = said,
                content = kept,
                createdAt = now,
                createdBy = agent.name,
                lastModifiedAt = now,
                lastModifiedBy = agent.name,
            ),
        )
        auditRecorder.recordAutomated(
            into.workspaceId,
            WorkspaceAuditCategory.MEMORY,
            "Memory $said added to ${into.name} by the agent ${agent.name}",
            actor = agent.name,
        )
        return MemorySaved(catalog = into.name, title = said, updated = false)
    }

    /**
     * Rewrites one memory: its content, its title, or both. Issue #571.
     *
     * memory_save updates a memory by writing its title again, but cannot
     * rename one - so a memory filed under the wrong name could only be
     * shadowed by a second, and the first stayed, found by search and wrong.
     * Here the memory must exist, and a new title must not be taken: a rename
     * onto another memory would silently lose it.
     */
    @Transactional
    fun update(agent: Agent, catalog: String?, title: String?, content: String?, newTitle: String?, person: String? = null): MemorySaved {
        val into = writableCatalog(agent, catalog, person)
        val said = title?.trim().orEmpty()
        if (said.isEmpty()) throw MemorySaveRefusedException("Say which memory to update, by its title")
        val held = memories.findByCatalogIdAndTitle(into.id, said)
            ?: throw MemorySaveRefusedException(
                "There is no memory called \"$said\" in ${into.name}. memory_search with that catalog lists them.",
            )
        val renamed = newTitle?.trim()?.takeIf { it.isNotEmpty() && it != said }
        val kept = content?.trim()?.takeIf { it.isNotEmpty() }
        if (renamed == null && kept == null) {
            throw MemorySaveRefusedException("Give the new content, a new title, or both")
        }
        if (renamed != null) {
            if (renamed.length > MAX_TITLE) throw MemorySaveRefusedException("A title fits in $MAX_TITLE characters")
            if (memories.findByCatalogIdAndTitle(into.id, renamed) != null) {
                throw MemorySaveRefusedException(
                    "${into.name} already has a memory called \"$renamed\". Delete or rename that one first.",
                )
            }
            held.title = renamed
        }
        if (kept != null) held.content = kept
        held.lastModifiedAt = java.time.OffsetDateTime.now()
        held.lastModifiedBy = agent.name
        memories.save(held)
        auditRecorder.recordAutomated(
            into.workspaceId,
            WorkspaceAuditCategory.MEMORY,
            "Memory $said " + (renamed?.let { "renamed to $it" } ?: "updated") + " in ${into.name} by the agent ${agent.name}",
            actor = agent.name,
        )
        return MemorySaved(catalog = into.name, title = renamed ?: said, updated = true)
    }

    /** Removes one memory by its title. Issue #571. */
    @Transactional
    fun delete(agent: Agent, catalog: String?, title: String?, person: String? = null): MemoryDeleted {
        val into = writableCatalog(agent, catalog, person)
        val said = title?.trim().orEmpty()
        if (said.isEmpty()) throw MemorySaveRefusedException("Say which memory to delete, by its title")
        val held = memories.findByCatalogIdAndTitle(into.id, said)
            ?: throw MemorySaveRefusedException(
                "There is no memory called \"$said\" in ${into.name}. memory_search with that catalog lists them.",
            )
        // A private memory is not put in the workspace's recycle bin, where everybody in it would see its title.
        if (person == null || into.name != personal?.existing(into.workspaceId, person)?.name) recycleBin?.bin(held, into.workspaceId)
        memories.delete(held)
        auditRecorder.recordAutomated(
            into.workspaceId,
            WorkspaceAuditCategory.MEMORY,
            "Memory $said deleted from ${into.name} by the agent ${agent.name}",
            actor = agent.name,
        )
        return MemoryDeleted(catalog = into.name, title = said)
    }

    /**
     * The catalog a write goes to: the one named, which the agent must hold, or
     * the only one it holds. Never a tie-break, so nothing is filed or removed
     * somewhere the agent did not mean.
     */
    private fun writableCatalog(agent: Agent, catalog: String?, person: String? = null): MemoryCatalogView {
        val chosen = chosenCatalog(agent, catalog, person)
        if (chosen.id != UNMADE || person == null || personal == null) return chosen
        // The person's own, written to for the first time: made now, inside the write.
        val made = personal.catalogOf(agent.workspaceId, person)
        return chosen.copy(id = requireNotNull(made.id), name = made.name)
    }

    private fun chosenCatalog(agent: Agent, catalog: String?, person: String? = null): MemoryCatalogView {
        val allowed = catalogsFor(agent, person)
        if (allowed.isEmpty()) throw MemorySaveRefusedException("This agent has no memory catalog to write to")
        return when {
            catalog != null -> allowed.firstOrNull { it.name.equals(catalog, ignoreCase = true) }
                ?: throw MemorySaveRefusedException(
                    "This agent has no catalog called $catalog. It holds: " + allowed.joinToString { it.name },
                )
            allowed.size == 1 -> allowed.single()
            // In a person's own conversation, left out is their private catalog: the last one listed.
            person != null -> allowed.last()
            else -> throw MemorySaveRefusedException(
                "Say which catalog: catalog must be one of " + allowed.joinToString { it.name } + ".",
            )
        }
    }

    private companion object {
        /** The id a person's own catalog is listed under before it is made. */
        const val UNMADE = -1L
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 50

        /** A word in the title is worth three in the body; see `score`. */
        const val TITLE_WORTH = 3
        const val CONTENT_WORTH = 1

        /**
         * How much of a word has to be shared before a prefix counts as one.
         *
         * Four, which keeps "abbreviation" and "abbreviations" together and
         * keeps "ops" away from "operations" - the match the whole change was
         * about getting rid of.
         */
        const val STEM = 4

        /** Letters and digits are a word; everything else separates two. */
        val NOT_A_WORD = Regex("[^\\p{L}\\p{N}]+")

        /**
         * Words that say nothing about a subject.
         *
         * Not a stop-word list in the linguistic sense - it is the handful that
         * turn up in every question anybody puts to an agent. Left in, they rank
         * a memory by how long it is rather than by what it is about.
         */
        val EMPTY_WORDS = setOf(
            "the", "a", "an", "and", "or", "of", "in", "on", "at", "to", "for", "from", "by", "with",
            "is", "are", "was", "were", "be", "do", "does", "did", "what", "which", "who", "how",
            "when", "where", "why", "it", "this", "that", "there", "about", "we", "you",
        )

        /** What the column takes; over it is refused in words rather than by the database. */
        const val MAX_TITLE = 200

        val DESCRIPTOR = ToolDescriptor(
            name = "memory_search",
            readOnly = true,
            description = "Search what this workspace has written down. " +
                "Only the memory catalogs this agent has been given are searched. " +
                "Call with no query to see what a catalog holds.",
            parameters = listOf(
                ToolParameter("query", "What to look for, in the title or the body. Optional.", required = false),
                ToolParameter("catalog", "Restrict to one catalog by name. Optional.", required = false),
            ),
        )

        val SAVE_DESCRIPTOR = ToolDescriptor(
            name = "memory_save",
            description = "Write something down for this workspace to keep. " +
                "Saves into one of the memory catalogs this agent has been given; " +
                "a memory with the same title in that catalog is updated rather than doubled.",
            parameters = listOf(
                ToolParameter("title", "What to file it under, in a short line.", required = true),
                ToolParameter("content", "What to remember.", required = true),
                ToolParameter(
                    "catalog",
                    "Which catalog to save into, by name. Optional while the agent holds exactly one.",
                    required = false,
                ),
            ),
        )

        val UPDATE_DESCRIPTOR = ToolDescriptor(
            name = "memory_update",
            description = "Corrects something this workspace has written down: gives a memory new content, " +
                "a new title, or both. The memory must exist - find it with memory_search. To add a new " +
                "one, use memory_save.",
            parameters = listOf(
                ToolParameter("title", "The memory's title as it is now.", required = true),
                ToolParameter("content", "What it should say instead. Left out, the content is kept.", required = false),
                ToolParameter("newTitle", "What to file it under instead. Left out, the title is kept.", required = false),
                ToolParameter(
                    "catalog",
                    "Which catalog it is in, by name. Optional while the agent holds exactly one.",
                    required = false,
                ),
            ),
        )

        val DELETE_DESCRIPTOR = ToolDescriptor(
            name = "memory_delete",
            description = "Removes one memory this workspace has written down, by its title - for something " +
                "wrong, out of date, or recorded twice. It cannot be undone.",
            parameters = listOf(
                ToolParameter("title", "The memory's title.", required = true),
                ToolParameter(
                    "catalog",
                    "Which catalog it is in, by name. Optional while the agent holds exactly one.",
                    required = false,
                ),
            ),
        )
    }
}

/** What one deletion came to. Issue #571. */
data class MemoryDeleted(val catalog: String, val title: String, val deleted: Boolean = true)

/** What one save came to, in the shape an agent is handed back. */
data class MemorySaved(
    val catalog: String,
    val title: String,
    /** True when a memory with that title already existed and was rewritten. */
    val updated: Boolean,
)

/** Said in words the model can act on; the tool loop turns it into an error result. */
class MemorySaveRefusedException(message: String) : RuntimeException(message)

/** One memory, in the shape an agent is handed it. */
data class MemoryResult(
    val catalog: String,
    val title: String,
    val content: String,
    val addedBy: String,
)

/**
 * What a built-in tool is, from the outside.
 *
 * Deliberately small: a name, what it is for, and what it takes. Enough for an
 * agent to be told it exists, and enough for a screen to list it beside the
 * workspace's own tools.
 */
data class ToolDescriptor(
    val name: String,
    val description: String,
    val parameters: List<ToolParameter>,
    /** Whether it changes nothing outside the conversation; see [io.mszymanski.orknux.connector.model.ToolSpec.readOnly]. */
    val readOnly: Boolean = false,
)

data class ToolParameter(
    val name: String,
    val description: String,
    val required: Boolean,
    /** The only values it takes, where there is a fixed set - sent to the model as a JSON Schema enum. */
    val allowed: List<String>? = null,
)
