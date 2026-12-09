package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceNotFoundException
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets

/**
 * A whole workspace, downloaded as one file. Issue #590.
 *
 * REST rather than GraphQL because what crosses here is a file the browser
 * saves: an address the Export button can point at, answered with a name to
 * save it under. The import is the other way round - a file the page has
 * already read, and an answer the page draws - so it is a mutation beside
 * `duplicateWorkspace` and answers the same shape.
 *
 * An administrator's, like Duplicate: it reads every component of a workspace,
 * and the file is meant for making another one.
 */
@RestController
class WorkspaceExportAPI(
    private val duplicator: WorkspaceDuplicator,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    /**
     * [parts] names what the file holds, as the copy page's switches do -
     * `?parts=AGENTS,CHATS` - and left out is what an export held before it
     * could be chosen: everything but the memories, the feeds and the chat history, so a
     * file somebody asked for without saying stays readable by an installation
     * of format version 1. A name this
     * installation does not know is refused rather than dropped, so a file is
     * never quietly missing what somebody ticked.
     */
    @GetMapping("/api/workspaces/{id}/export")
    fun export(@PathVariable id: Long, @RequestParam(required = false) parts: String?): ResponseEntity<ByteArray> =
        written(id, parts, password = null)

    /**
     * The same file with its credentials in it, sealed with [ExportAsked.password] -
     * every external's keys and tokens, and the secret variables' values. A
     * POST, because a password in an address is a password in every log the
     * address passes through.
     */
    @PostMapping("/api/workspaces/{id}/export")
    fun exportWithCredentials(@PathVariable id: Long, @RequestBody asked: ExportAsked): ResponseEntity<ByteArray> {
        if (asked.password.isNullOrEmpty()) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST,
                "Give the credentials a password: the file holds them sealed with it.",
            )
        }
        return written(id, asked.parts?.joinToString(","), asked.password)
    }

    private fun written(id: Long, parts: String?, password: String?): ResponseEntity<ByteArray> {
        access.requireAdmin()
        val workspace = workspaces.findByIdOrNull(id) ?: throw WorkspaceNotFoundException(id)
        val chosen = parts?.let(::partsOf) ?: PLAIN
        val bytes = duplicator.export(id, chosen, password).toByteArray(StandardCharsets.UTF_8)
        // Said against what a plain export holds: what was added to it, and what was left out of it.
        val added = (chosen - PLAIN).map(::said)
        val left = (PLAIN - chosen).map(::said)
        audit.record(
            id,
            WorkspaceAuditCategory.WORKSPACE,
            "Workspace ${workspace.name} exported" + (if (password != null) " with its credentials, sealed" else "") +
                (if (added.isEmpty()) "" else ", with ${added.joinToString()}") +
                (if (left.isEmpty()) "" else ", without ${left.joinToString()}"),
        )
        return ResponseEntity.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(duplicator.fileNameFor(id), StandardCharsets.UTF_8).build().toString(),
            )
            .body(bytes)
    }

    private fun said(part: WorkspaceCopyPart) = part.name.lowercase().replace('_', ' ')

    private fun partsOf(given: String): Set<WorkspaceCopyPart> =
        given.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { name ->
            WorkspaceCopyPart.entries.firstOrNull { it.name == name }
                ?: throw org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "There is no part called $name to export; it is one of ${WorkspaceCopyPart.entries.joinToString()}.",
                )
        }.toSet()

    /** What the page asks for: the parts, by name, and the password the credentials are sealed with. */
    data class ExportAsked @com.fasterxml.jackson.annotation.JsonCreator constructor(
        @param:com.fasterxml.jackson.annotation.JsonProperty("parts") val parts: List<String>?,
        @param:com.fasterxml.jackson.annotation.JsonProperty("password") val password: String?,
    )

    companion object {
        /** What an export holds where nobody chose: what it held before it could be chosen. */
        val PLAIN: Set<WorkspaceCopyPart> = WorkspaceCopyPart.DEFAULTS - WorkspaceCopyPart.MEMORIES - WorkspaceCopyPart.FEEDS
    }
}
