package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.attachment.AttachmentStore
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Service
import java.io.InputStream
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** One file of a message, as the Claude Code plugin is handed it: what it is, and where to fetch it from. */
data class ClaudeCodeFile(val name: String, val contentType: String, val size: Long, val url: String)

/** A file handed over by [ClaudeCodeFiles.take]: what it is called and what it is, and how to read it. */
class ClaudeCodeDownload(val name: String, val contentType: String, val size: Long, val open: () -> InputStream)

/** What [ClaudeCodeFiles.take] came to: the file, or why not. */
sealed interface ClaudeCodeFileTaken {
    data class Taken(val file: ClaudeCodeDownload) : ClaudeCodeFileTaken

    /** No such link for this person: never issued, or issued to somebody else. Said the same either way. */
    data object Unknown : ClaudeCodeFileTaken

    /** This person's link, already used or run out. */
    data object Gone : ClaudeCodeFileTaken
}

/**
 * The files a message to My Claude Code carries, handed to the person's own
 * Claude Code plugin to download.
 *
 * The channel carries text, so a file goes as a link beside it rather than
 * inside it: one link per file of that one message, made when the message is
 * left for the plugin, good once and for [Tunable.CLAUDE_CODE_FILE_MINUTES],
 * and opening only for the person whose message it is - the plugin fetches it
 * with its own credential, which is that person's, through the same door it
 * asks for messages by. A link is a random token rather than the attachment's
 * id: an id is guessable, and the file may be one of the chat's that the
 * person never meant to send again.
 *
 * Held in this process, like the message it goes with ([io.mszymanski.orknux.server.device.DeviceLinks]):
 * the plugin is asking this node for its messages, and so asks this node for
 * their files.
 */
@Service
class ClaudeCodeFiles(
    private val tuning: Tuning,
    private val store: AttachmentStore,
) {

    /** The clock links run out by; a test moves it. */
    internal var clock: Clock = Clock.systemUTC()

    private class Grant(val user: String, val file: ChatAttachment, val until: Instant) {
        @Volatile var used = false
    }

    private val grants = ConcurrentHashMap<String, Grant>()

    /** Links for [files], each good once and only for [user]; in the order given. */
    fun offer(user: String, files: List<ChatAttachment>, path: String = PATH): List<ClaudeCodeFile> {
        forget()
        val until = clock.instant().plusSeconds(tuning[Tunable.CLAUDE_CODE_FILE_MINUTES].toLong() * 60)
        return files.map { file ->
            val token = token()
            grants[token] = Grant(user, file, until)
            ClaudeCodeFile(file.filename, file.contentType, file.sizeBytes, "$path/$token")
        }
    }

    /**
     * The file behind [token], for [user]: used up by this, so a second fetch
     * is refused. Another person's link is [ClaudeCodeFileTaken.Unknown] and
     * stays good for its own person - a credential that guesses at links must
     * not be able to spend them.
     */
    fun take(user: String, token: String): ClaudeCodeFileTaken {
        val grant = grants[token] ?: return ClaudeCodeFileTaken.Unknown
        if (grant.user != user) return ClaudeCodeFileTaken.Unknown
        synchronized(grant) {
            if (grant.used || !clock.instant().isBefore(grant.until)) return ClaudeCodeFileTaken.Gone
            grant.used = true
        }
        val file = grant.file
        return ClaudeCodeFileTaken.Taken(ClaudeCodeDownload(file.filename, file.contentType, file.sizeBytes) { store.open(file.location) })
    }

    /**
     * Links run out a while ago, dropped. Kept for a while past running out,
     * used or not, so the plugin is told it came too late rather than that
     * there never was such a file.
     */
    private fun forget() {
        val before = clock.instant().minusSeconds(KEPT_PAST_SECONDS)
        grants.entries.removeIf { it.value.until.isBefore(before) }
    }

    private fun token(): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        /** Where a link points, under the plugin's own door: `/api/claude/files/{token}`. */
        const val PATH = "/api/claude/files"

        /** What the plugin says it can do when it can download a message's files. */
        const val CAPABILITY = "files"

        private const val TOKEN_BYTES = 32
        private const val KEPT_PAST_SECONDS = 24 * 3600L
        private val random = SecureRandom()
    }
}
