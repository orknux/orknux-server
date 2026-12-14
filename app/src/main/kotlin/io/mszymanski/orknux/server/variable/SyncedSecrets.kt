package io.mszymanski.orknux.server.variable

import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.time.OffsetDateTime

/** Where a synced variable comes from, and so the one thing that may change it. */
enum class SecretSource(
    /** How the log, the variables' authors and the page name it. */
    val label: String,
) {
    /** A catalog's HashiCorp Vault KV secret; see [VariableVaultSync]. */
    VAULT("Vault"),

    /** A file in the directory an operator mounted, mapped by [FileSecretRule]s; see [FileSecretSync]. */
    FILES("Files"),
}

/**
 * Brings one catalog in line with what a source holds for it: the one rule
 * both syncs keep, written once.
 *
 * A name the source has and the catalog does not is added as a secret; a
 * value it changed is changed; a variable that source made whose name it no
 * longer holds is removed - unless something still reads it, as a person's
 * delete would be refused, in which case it is kept and said. A variable
 * somebody made, or another source keeps, is never touched, and the sync says
 * it kept it.
 */
@Service
class SyncedSecrets(
    private val variables: WorkspaceVariableRepository,
    /** What would hold a variable in place, asked as a person's delete asks it. Lazy: it reaches the agents. */
    @param:Lazy private val variableApi: VariableAPI,
) {

    /** What one sync did to a catalog, or to all it reached. */
    data class Outcome(
        val added: List<String> = emptyList(),
        val changed: List<String> = emptyList(),
        val removed: List<String> = emptyList(),
        /** What it could not do, each said in a sentence; empty when it did everything. */
        val notes: List<String> = emptyList(),
        /** Why the source could not be read at all; null when it was. */
        val failure: String? = null,
    ) {
        operator fun plus(other: Outcome) = Outcome(
            added + other.added,
            changed + other.changed,
            removed + other.removed,
            notes + other.notes,
            listOfNotNull(failure, other.failure).joinToString(" ").ifEmpty { null },
        )

        /** Whether anything in a catalog is different for it. */
        val changedAnything: Boolean get() = added.isNotEmpty() || changed.isNotEmpty() || removed.isNotEmpty()
    }

    /**
     * [catalogId] made to hold [wanted], by variable name, for [source].
     * [described] is the description a variable it adds starts with, saying
     * where it came from; [labelled] is how a variable is named in what it
     * says - its bare name for one catalog, or where it is for many.
     */
    fun apply(
        source: SecretSource,
        workspaceId: Long,
        catalogId: Long,
        wanted: Map<String, String>,
        described: (String) -> String,
        labelled: (String) -> String = { it },
    ): Outcome {
        val held = variables.findByCatalogId(catalogId).associateBy { it.name }
        val added = mutableListOf<String>()
        val changed = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val now = OffsetDateTime.now()

        wanted.forEach { (name, value) ->
            val there = held[name]
            when {
                there == null -> {
                    variables.save(
                        WorkspaceVariable(
                            workspaceId = workspaceId,
                            catalogId = catalogId,
                            name = name,
                            description = described(name).take(DESCRIPTION_LENGTH),
                            type = VariableType.STRING,
                            kind = VariableKind.SECRET,
                            value = value,
                            createdBy = source.label,
                            lastModifiedBy = source.label,
                            syncedFrom = source,
                        ),
                    )
                    added += labelled(name)
                }
                there.syncedFrom == null ->
                    notes += "${labelled(name)} was made by hand, so it was kept and ${source.label}'s left out."
                there.syncedFrom != source ->
                    notes += "${labelled(name)} is kept by ${there.syncedFrom!!.label}, so ${source.label}'s was left out."
                there.value != value -> {
                    there.value = value
                    there.lastModifiedAt = now
                    there.lastModifiedBy = source.label
                    variables.save(there)
                    changed += labelled(name)
                }
            }
        }

        val gone = held.values.filter { it.syncedFrom == source && it.name !in wanted }
        return removing(gone, labelled) + Outcome(added = added, changed = changed, notes = notes)
    }

    /** [gone] removed, each that nothing still reads; the rest kept and said. */
    fun removing(gone: List<WorkspaceVariable>, labelled: (String) -> String = { it }): Outcome {
        val removed = mutableListOf<String>()
        val notes = mutableListOf<String>()
        gone.forEach { one ->
            val holders = variableApi.holdersOf(one)
            if (holders.isEmpty()) {
                variables.delete(one)
                removed += labelled(one.name)
            } else {
                notes += "${labelled(one.name)} is gone from ${one.syncedFrom?.label}, and was kept because ${holders.joinToString(", ")} still reads it."
            }
        }
        return Outcome(removed = removed, notes = notes)
    }

    companion object {
        /**
         * The longest value kept. The column holds the encrypted envelope,
         * which is a third longer than the text it carries and has a header,
         * so the text is held well under the column's length.
         */
        const val LONGEST_VALUE = 2_800

        private const val DESCRIPTION_LENGTH = 500

        /**
         * A variable name for a key or a file: the name a function receives
         * the value as, so an identifier. `db-password` becomes `db_password`,
         * a leading digit gets an underscore, and the name is held to 64.
         * Null where nothing of it is left.
         */
        fun nameFor(key: String): String? {
            val spelled = key.trim().replace(Regex("[^A-Za-z0-9_]"), "_")
            if (spelled.none { it.isLetterOrDigit() }) return null
            return (if (Regex("^[A-Za-z_]").containsMatchIn(spelled)) spelled else "_$spelled").take(64)
        }
    }
}
