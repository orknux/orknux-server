package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.attachment.view
import io.mszymanski.orknux.server.modules.ModuleSwitches
import io.mszymanski.orknux.server.modules.OrknuxModule
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile

/**
 * Putting a picture or a file on a message being written in a channel.
 *
 * REST, as a chat's upload is, because what crosses is bytes. Members only: a channel the caller is not in is
 * answered as one that is not there, and so is a file in it - see `AttachmentAPI.readable`, which serves them
 * back. The upload says nothing to the channel; the files are the channel's once the message that carries
 * their ids is sent (`sendGroupChatMessage`).
 */
@RestController
class GroupChatAttachmentAPI(
    private val chats: GroupChats,
    private val files: GroupChatAttachments,
    private val pages: ModuleSwitches,
) {

    /** Several at once, because a file picker hands over several at once. */
    @PostMapping("/api/group-chats/{id}/attachments")
    @Transactional
    fun upload(@PathVariable id: Long, @RequestParam("files") uploads: List<MultipartFile>): ResponseEntity<Any> {
        pages.require(OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(id)
        val picked = uploads.filterNot { it.isEmpty }
        // All of them before any is kept, so a refusal leaves nothing half-uploaded behind it.
        picked.forEach { files.refuse(it.originalFilename ?: "file", it.size) }
        val kept = picked.map { upload ->
            files.file(group, upload.originalFilename ?: "file", upload.contentType, upload.size, upload.inputStream)
        }
        files.audited(group, kept)
        return ResponseEntity.ok(mapOf("attachments" to kept.map { it.view() }))
    }

    /** Takes back a file uploaded and not sent, which is what the × on the composer's preview does. */
    @DeleteMapping("/api/group-chats/{id}/attachments/{attachmentId}")
    @Transactional
    fun discard(@PathVariable id: Long, @PathVariable attachmentId: Long): ResponseEntity<Any> {
        val group = chats.requireMember(id)
        files.discard(group, attachmentId)
        return ResponseEntity.ok(mapOf("removed" to attachmentId))
    }
}
