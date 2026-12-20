package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.attachment.AttachmentNotFoundException
import io.mszymanski.orknux.server.attachment.AttachmentStore
import io.mszymanski.orknux.server.attachment.AttachmentTypes
import io.mszymanski.orknux.server.attachment.AttachmentsDisabledException
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.attachment.ChatAttachmentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.io.InputStream

/**
 * Filing a picture or a file that is going to a channel.
 *
 * One door for every way in - the page's upload and `orknux_channel_send` - and the store is the one chats and
 * issues use: the bytes go to [AttachmentStore], the row is a [ChatAttachment] filed under the channel's
 * workspace and carrying the channel's id, behind the same installation switch and the same size limit
 * ([InstallationSettings.requireUploadable]). What decides who may fetch it afterwards is the channel: see
 * `AttachmentAPI.readable`.
 *
 * Filed before the message exists, as a chat's files are - the upload is what takes the time - and tied to the
 * message when it is sent ([GroupChats.sayAsPerson]).
 */
@Service
class GroupChatAttachments(
    private val chats: GroupChats,
    private val attachments: ChatAttachmentRepository,
    private val store: AttachmentStore,
    private val settings: InstallationSettings,
    private val audit: WorkspaceAuditRecorder,
) {

    /** Whether a file of [size] may be kept at all, said before any is: attachments off, or over the limit. */
    fun refuse(filename: String, size: Long) {
        if (!settings.attachmentsEnabled()) throw AttachmentsDisabledException()
        settings.requireUploadable(filename.trim().ifEmpty { "file" }, size)
    }

    /**
     * One file for [group], on behalf of the caller, who has been shown to be in it.
     * Refused before anything is written where attachments are off or the file is over the limit.
     */
    fun file(group: GroupChat, filename: String, declaredType: String?, size: Long, input: InputStream): ChatAttachment {
        if (!settings.attachmentsEnabled()) throw AttachmentsDisabledException()
        val name = filename.trim().substringAfterLast('/').substringAfterLast('\\').ifEmpty { "file" }.takeLast(MAX_NAME)
        settings.requireUploadable(name, size)
        val location = input.use { store.putFrom(group.workspaceId, name, it) }
        return attachments.save(
            ChatAttachment(
                workspaceId = group.workspaceId,
                groupChatId = requireNotNull(group.id),
                filename = name,
                contentType = AttachmentTypes.of(name, declaredType),
                sizeBytes = size,
                location = location,
                uploadedBy = chats.currentUser(),
            ),
        )
    }

    /** Says in the audit what was attached; once per upload, as a chat's is. */
    fun audited(group: GroupChat, kept: List<ChatAttachment>) {
        if (kept.isEmpty()) return
        val what = if (kept.size == 1) kept.first().filename else "${kept.size} files"
        audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "Attached $what to the channel ${group.title}")
    }

    /**
     * Takes back a file that was uploaded and never sent: the caller's own, in a channel they are in. A file
     * under a message is part of what was said and stays until the message or the channel goes.
     */
    fun discard(group: GroupChat, id: Long) {
        val held = attachments.findByIdOrNull(id)
            ?.takeIf { it.groupChatId == group.id && it.messageIndex == null && it.uploadedBy == chats.currentUser() }
            ?: throw AttachmentNotFoundException(id)
        store.remove(held.location)
        attachments.delete(held)
    }

    private companion object {
        /** Long enough for a real name, short enough for the column. */
        const val MAX_NAME = 255
    }
}
