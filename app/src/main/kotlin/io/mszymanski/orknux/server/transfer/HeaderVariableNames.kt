package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.connector.connection.HttpHeader
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * A header reading a variable, carried through a file by the variable's
 * catalog and name.
 *
 * The id it is stored by means nothing in another workspace, so a file used to
 * carry such a header empty, for somebody to point again by hand. The catalog
 * and name are what the person sees and what a copy matches on
 * ([WorkspaceDuplicator] points a copied header at the copy's variable of the
 * same catalog and name), so a file says those, beside the `fromVariable` an
 * older reader already understands, and reading one points the header at this
 * workspace's variable of that catalog and name. Never the value: the file
 * names the variable, and the importing workspace holds its own.
 */
@Component
class HeaderVariableNames(
    private val variables: WorkspaceVariableRepository,
    private val catalogs: VariableCatalogRepository,
) {

    /** Writes `variable: { catalog, name }` on each row of [row]'s `headers` that [held] reads a variable for. */
    fun name(workspaceId: Long, held: List<HttpHeader>, row: ObjectNode) {
        val written = row.path("headers")
        held.forEachIndexed { at, header ->
            val variableId = header.variableId ?: return@forEachIndexed
            val entry = written.get(at) as? ObjectNode ?: return@forEachIndexed
            val variable = variables.findByIdOrNull(variableId)?.takeIf { it.workspaceId == workspaceId } ?: return@forEachIndexed
            val catalog = catalogs.findByIdOrNull(variable.catalogId)?.name ?: return@forEachIndexed
            entry.putObject("variable").put("catalog", catalog).put("name", variable.name)
        }
    }

    /**
     * Points each arriving header [row] names a variable for at this
     * workspace's variable of the same catalog and name. Answers the names of
     * the headers that read a variable this workspace does not have - an older
     * file's, which named none, among them - left empty for somebody to point.
     */
    fun point(workspaceId: Long, row: JsonNode, arriving: List<HttpHeader>): List<String> {
        val unpointed = mutableListOf<String>()
        row.path("headers").values().forEachIndexed { at, entry ->
            if (!entry.path("fromVariable").asBoolean(false)) return@forEachIndexed
            val header = arriving.getOrNull(at) ?: return@forEachIndexed
            val named = entry.path("variable")
            val catalog = named.path("catalog").asString("")
            val name = named.path("name").asString("")
            val found = catalogs.findByWorkspaceIdAndName(workspaceId, catalog)
                ?.let { variables.findByCatalogIdAndName(requireNotNull(it.id), name) }
            if (found == null) unpointed += header.name else header.variableId = found.id
        }
        return unpointed
    }
}
