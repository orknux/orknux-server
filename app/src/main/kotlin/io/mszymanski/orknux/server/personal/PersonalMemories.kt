package io.mszymanski.orknux.server.personal

import io.mszymanski.orknux.server.memory.MemoryCatalog
import io.mszymanski.orknux.server.memory.MemoryCatalogRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * A person's own memory catalog in a workspace (Orknux Personal).
 *
 * One per person per workspace, made the first time it is wanted - an agent
 * answering them in their own conversation, or their Memory page - and named
 * `Private (<username>)`, which is what an agent calls it too. Seen by them
 * alone: the workspace lists of [MemoryCatalogRepository] never return it, so
 * it is granted to no agent, exported nowhere, copied with no workspace, and
 * an agent meets it only in that person's own conversations.
 */
@Service
class PersonalMemories(private val catalogs: MemoryCatalogRepository) {

    /**
     * The person's catalog in [workspaceId], made where there is none yet - in
     * the caller's own transaction: a second one would be a second writer,
     * which SQLite makes wait for the first until it gives up.
     */
    @Transactional
    fun catalogOf(workspaceId: Long, person: String): MemoryCatalog {
        catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, person)?.let { return it }
        // The name is unique in the workspace; a shared catalog someone named so first gets a number after it.
        val name = generateSequence(1) { it + 1 }
            .map { n -> nameFor(person) + if (n == 1) "" else " $n" }
            .first { !catalogs.existsByWorkspaceIdAndName(workspaceId, it) }
        return catalogs.save(MemoryCatalog(workspaceId = workspaceId, name = name, createdBy = person, ownerUserId = person))
    }

    /** The person's catalog in [workspaceId], or null where they have none yet. */
    fun existing(workspaceId: Long, person: String): MemoryCatalog? = catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, person)

    companion object {
        fun nameFor(person: String): String = "Private ($person)".take(120)
    }
}
