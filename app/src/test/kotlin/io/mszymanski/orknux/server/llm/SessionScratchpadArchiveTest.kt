package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * A session's scratchpads downloaded as one .zip: each pad at its own path,
 * folders kept, a picture as its bytes; nothing for a session with no pads,
 * and nothing for somebody else's chat.
 */
@SpringBootTest
class SessionScratchpadArchiveTest(
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val pads: SessionScratchpadService,
    @Autowired val archive: SessionScratchpadArchiveAPI,
) {
    private var workspaceId = 0L
    private lateinit var alice: String
    private lateinit var bob: String

    @BeforeEach
    fun arrange() {
        val n = System.nanoTime()
        val crew = roles.save(Role(name = "archive-crew-$n"))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "archive-$n", roles = mutableSetOf(crew))).id)
        alice = users.save(AppUser(username = "archive-alice-$n", displayName = "Alice", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username
        bob = users.save(AppUser(username = "archive-bob-$n", displayName = "Bob", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username
    }

    @AfterEach
    fun leave() = SecurityContextHolder.clearContext()

    private fun chatOf(owner: String): Long {
        val conversation = UUID.randomUUID().toString()
        val row = chats.save(ChatSession(workspaceId = workspaceId, conversationId = conversation, title = "chat", userId = owner))
        val session = recorder.open(workspaceId, "chat", conversation)
        row.llmSessionId = session
        chats.save(row)
        return session
    }

    private fun signIn(name: String) =
        SecurityContextHolder.setContext(SecurityContextImpl(UsernamePasswordAuthenticationToken(name, "n/a", emptyList())))

    private fun entries(bytes: ByteArray): Map<String, ByteArray> {
        val found = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip -> generateSequence { zip.nextEntry }.forEach { found[it.name] = zip.readBytes() } }
        return found
    }

    @Test
    fun `the pads download as one zip, folders kept and a picture as its bytes`() {
        val chat = chatOf(alice)
        pads.create(chat, "plan.md", null, "# The plan")
        pads.create(chat, "BOS/session-1719.md", null, "BOS notes")
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3)
        pads.create(chat, "chart.png", null, Base64.getEncoder().encodeToString(png), "image/png")
        signIn(alice)

        val answer = archive.download(chat)
        assertThat(answer.statusCode.value()).isEqualTo(200)
        assertThat(answer.headers.contentDisposition.filename).endsWith("-scratchpads.zip")
        val inside = entries(requireNotNull(answer.body))
        assertThat(inside.keys).containsExactlyInAnyOrder("plan.md", "BOS/session-1719.md", "chart.png")
        assertThat(String(inside.getValue("BOS/session-1719.md"))).isEqualTo("BOS notes")
        assertThat(inside.getValue("chart.png")).isEqualTo(png)
    }

    @Test
    fun `a session with no pads, and somebody else's chat, answer 404`() {
        val empty = chatOf(alice)
        val bobs = chatOf(bob)
        pads.create(bobs, "secret.md", null, "bob's")
        signIn(alice)

        val none = archive.download(empty)
        assertThat(none.statusCode.value()).isEqualTo(404)
        assertThat(String(requireNotNull(none.body))).isEqualTo("This session has no scratchpads.")
        assertThat(archive.download(bobs).statusCode.value()).isEqualTo(404)
    }

    @Test
    fun `only the pads asked for, only its own, and folders dropped, as the dialog chooses`() {
        val chat = chatOf(alice)
        pads.create(chat, "plan.md", null, "# The plan")
        pads.create(chat, "BOS/notes.md", null, "BOS notes")
        pads.create(chat, "OKO/notes.md", null, "OKO notes")
        // A session this one asked: its pads are in the family's list, and not this session's own.
        val asked = recorder.openUnder(chat, "helper")
        pads.create(asked, "helper.md", null, "from the helper")
        signIn(alice)

        assertThat(entries(requireNotNull(archive.download(chat).body)).keys)
            .containsExactlyInAnyOrder("plan.md", "BOS/notes.md", "OKO/notes.md", "helper.md")

        val two = archive.download(chat, names = listOf("plan.md", "BOS/notes.md", "nowhere.md"))
        assertThat(entries(requireNotNull(two.body)).keys).describedAs("a name that is not there is passed over")
            .containsExactlyInAnyOrder("plan.md", "BOS/notes.md")

        assertThat(entries(requireNotNull(archive.download(chat, own = true).body)).keys)
            .containsExactlyInAnyOrder("plan.md", "BOS/notes.md", "OKO/notes.md")

        val flat = entries(requireNotNull(archive.download(chat, names = listOf("BOS/notes.md", "OKO/notes.md"), flat = true).body))
        assertThat(flat.keys).describedAs("two notes.md without their folders: the second numbered")
            .containsExactlyInAnyOrder("notes.md", "notes (2).md")

        val none = archive.download(chat, names = listOf("nowhere.md"))
        assertThat(none.statusCode.value()).isEqualTo(404)
        assertThat(String(requireNotNull(none.body))).isEqualTo("None of the scratchpads asked for are in this session.")
    }

    @Test
    fun `the session's one export holds the transcript, filtered as the page is, and the pads beside it`() {
        val chat = chatOf(alice)
        recorder.userSaid(chat, alice, "Find the build")
        recorder.agentSaid(chat, "Builder", "Found it")
        pads.create(chat, "BOS/notes.md", null, "BOS notes")
        signIn(alice)

        val both = archive.download(chat, transcript = true)
        assertThat(both.headers.contentDisposition.filename).endsWith("-export.zip")
        val inside = entries(requireNotNull(both.body))
        assertThat(inside.keys).containsExactly(SessionScratchpadArchiveAPI.TRANSCRIPT, "scratchpads/BOS/notes.md")
        assertThat(String(inside.getValue("transcript.csv"))).contains("Find the build", "Found it")

        // Narrowed by kinds as the page's filter narrows it; without pads, the transcript alone in the zip.
        val users = entries(requireNotNull(archive.download(chat, transcript = true, pads = false, kinds = listOf(LlmSessionEventKind.USER)).body))
        assertThat(users.keys).containsExactly("transcript.csv")
        assertThat(String(users.getValue("transcript.csv"))).contains("Find the build").doesNotContain("Found it")

        // A session with no pads still exports its transcript.
        val bare = chatOf(alice)
        recorder.userSaid(bare, alice, "hello")
        assertThat(entries(requireNotNull(archive.download(bare, transcript = true).body)).keys).containsExactly("transcript.csv")
    }

    @Test
    fun `a pad's name cannot climb out of the archive, and a path met twice is numbered`() {
        assertThat(SessionScratchpadArchiveAPI.pathOf("../../etc/passwd")).isEqualTo("etc/passwd")
        assertThat(SessionScratchpadArchiveAPI.pathOf("/abs/./a:b.md")).isEqualTo("abs/a-b.md")
        assertThat(SessionScratchpadArchiveAPI.pathOf("..")).isEqualTo("scratchpad")
    }
}
