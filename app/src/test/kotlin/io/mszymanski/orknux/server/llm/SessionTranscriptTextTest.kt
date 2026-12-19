package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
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
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * The transcript as text to copy, beside the CSV it shares its lines with: the
 * same lines in the same order narrowed by the same search and kinds, a block
 * per line as the page reads it, nothing for somebody else's chat, and cut at
 * the limit on Admin -> Settings with how much was left out said.
 *
 * What is concealed in it - the flag calls - is SessionFlagConcealedTest's,
 * beside the CSV's.
 */
@SpringBootTest
class SessionTranscriptTextTest(
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val transcripts: SessionTranscriptCsvAPI,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val visibility: SessionVisibility,
    @Autowired val access: WorkspaceAccess,
    @Autowired val mapper: tools.jackson.databind.ObjectMapper,
    @Autowired val tuning: Tuning,
) {
    private var workspaceId = 0L
    private lateinit var alice: String
    private lateinit var bob: String

    @BeforeEach
    fun arrange() {
        val n = System.nanoTime()
        val crew = roles.save(Role(name = "text-crew-$n"))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "text-$n", roles = mutableSetOf(crew))).id)
        alice = users.save(AppUser(username = "text-alice-$n", displayName = "Alice", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username
        bob = users.save(AppUser(username = "text-bob-$n", displayName = "Bob", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username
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

    /** A conversation of every kind the page draws: asked, thought, called, answered, said. */
    private fun conversation(owner: String): Long {
        val chat = chatOf(owner)
        recorder.userSaid(chat, owner, "Find the build")
        recorder.thoughtFor(recorder.thinking(chat, "Builder", "Where would it be?"), "Where would it be?", 3_200)
        recorder.toolReturned(recorder.toolCalled(chat, "orkbox_exec", """{"command":"ls build"}"""), "app.jar\nlib")
        recorder.agentSaid(chat, "Builder", "Found it:\nbuild/app.jar")
        return chat
    }

    /** The text's block heads, without their times: who, and in what capacity, in order. */
    private fun heads(text: String): List<String> =
        Regex("""^\[\d{2}:\d{2}:\d{2}] ([^:\n]+):""", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList()

    /** The CSV's actors, in order: the same lines, read from the other file. */
    private fun csvActors(csv: String): List<String> =
        csv.removePrefix("﻿").split("\r\n").drop(1).filter { it.isNotBlank() }
            .map { Regex("^\"[^\"]*\",\"[^\"]*\",\"((?:[^\"]|\"\")*)\"").find(it)!!.groupValues[1] }

    @Test
    fun `the transcript reads as text, a block per line, in the CSV's order`() {
        val chat = conversation(alice)
        signIn(alice)

        val answer = transcripts.text(chat, null, null, "UTC")
        assertThat(answer.statusCode.value()).isEqualTo(200)
        assertThat(answer.headers.contentType.toString()).startsWith("text/plain")
        assertThat(answer.headers.getFirst(SessionTranscriptCsvAPI.LEFT_OUT)).isEqualTo("0")
        val text = requireNotNull(answer.body)

        assertThat(text).startsWith("— ").doesNotContain("\"at\",\"kind\"")
        assertThat(heads(text)).containsExactly(alice, "Builder (thought for 3.2 s)", "orkbox_exec (tool)", "Builder")
        assertThat(text).contains("] $alice: Find the build\n")
        // A call's arguments laid out as the page lays them out, what it gave back under it.
        assertThat(text).contains("orkbox_exec (tool):\n    {\n").containsPattern("\n {4} +\"command\" ?: \"ls build\"\n").contains("  → app.jar\n    lib\n")
        // A message of two lines stays one block, its second line indented under the head.
        assertThat(text).contains("] Builder:\n    Found it:\n    build/app.jar\n")

        // The same lines, in the same order, as the CSV the dialog downloads.
        val csv = String(requireNotNull(transcripts.download(chat, null, null).body), StandardCharsets.UTF_8)
        assertThat(heads(text).map { it.substringBefore(" (") }).isEqualTo(csvActors(csv))
    }

    @Test
    fun `narrowed by the same search and kinds as the CSV`() {
        val chat = conversation(alice)
        signIn(alice)

        val users = requireNotNull(transcripts.text(chat, null, listOf(LlmSessionEventKind.USER), "UTC").body)
        assertThat(heads(users)).containsExactly(alice)
        assertThat(csvActors(transcripts.csv(chat, null, listOf(LlmSessionEventKind.USER)))).containsExactly(alice)

        val searched = requireNotNull(transcripts.text(chat, "app.jar", null, "UTC").body)
        assertThat(heads(searched).map { it.substringBefore(" (") }).isEqualTo(csvActors(transcripts.csv(chat, "app.jar", null)))
        assertThat(heads(searched)).doesNotContain(alice)
    }

    @Test
    fun `somebody else's chat is not there`() {
        val bobs = conversation(bob)
        signIn(alice)
        assertThat(transcripts.text(bobs, null, null, null).statusCode.value()).isEqualTo(404)
        assertThat(transcripts.text(Long.MAX_VALUE, null, null, null).statusCode.value()).isEqualTo(404)

        signIn(bob)
        assertThat(transcripts.text(bobs, null, null, "not/a-zone").statusCode.value()).describedAs("an unknown zone is the server's")
            .isEqualTo(200)
    }

    /**
     * The report: a task's session of about a hundred lines copied eight and
     * left ninety-two out. Not the limit misread - the installation answers
     * its default - but a tool's answer: a listing of thousands of short names
     * is not shortened by the recorder's per-value trim, and one such answer
     * filled the copy. Each long call or answer is shortened now instead, and
     * every line is copied.
     */
    @Test
    fun `a session with huge tool answers copies every line, each long one shortened`() {
        assertThat(tuning[Tunable.SESSION_TRANSCRIPT_COPY_CHARACTERS]).describedAs("the default, on this engine").isEqualTo(20_000_000)
        val field = tuning[Tunable.SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS]
        assertThat(field).isEqualTo(4_000)

        val chat = chatOf(alice)
        // Thousands of short names - what `find /` answers, and what no per-value trim shortens: 1.8 MB in all.
        val listing = mapper.writeValueAsString(mapOf("stdout" to (1..90_000).map { "/usr/lib/file-$it" }))
        val dump = "x".repeat(3_000_000)
        for (at in 0 until 100) {
            when (at % 25) {
                3 -> events.save(LlmSessionEvent(sessionId = chat, kind = LlmSessionEventKind.TOOL, actor = "orkbox_exec", content = """{"command":"find /"}""", result = listing))
                7 -> events.save(LlmSessionEvent(sessionId = chat, kind = LlmSessionEventKind.TOOL, actor = "orkbox_read", content = dump, result = dump))
                else -> recorder.agentSaid(chat, "Builder", "line $at")
            }
        }
        signIn(alice)

        val answer = transcripts.text(chat, null, null, "UTC")
        val text = requireNotNull(answer.body)
        assertThat(answer.headers.getFirst(SessionTranscriptCsvAPI.LEFT_OUT)).isEqualTo("0")
        assertThat(heads(text)).hasSize(100)
        assertThat(text).contains("] Builder: line 0\n", "] Builder: line 99\n").doesNotContain("not copied")
        // Four listings shortened once, four dumps twice - arguments and answer: twelve, each saying by how much.
        assertThat(answer.headers.getFirst(SessionTranscriptCsvAPI.SHORTENED)).isEqualTo("12")
        assertThat(text).contains("… [${dump.length - field} more characters]")
        assertThat(Regex("… \\[\\d+ more characters]").findAll(text).count()).isEqualTo(12)
        assertThat(text.length).isLessThan(100 * 200 + 12 * (field + 200))
        // The download keeps every character.
        assertThat(transcripts.csv(chat, null, null)).contains(dump)

        // What the report saw: nothing shortened and a million characters, the copy stops at the first listing.
        val before = SessionTranscriptCsvAPI(events, visibility, access, mapper) {
            when (it) {
                Tunable.SESSION_TRANSCRIPT_COPY_CHARACTERS -> 1_000_000
                Tunable.SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS -> Int.MAX_VALUE
                else -> it.fallback
            }
        }.text(chat, null, null, "UTC")
        assertThat(heads(requireNotNull(before.body))).hasSize(3)
        assertThat(before.headers.getFirst(SessionTranscriptCsvAPI.LEFT_OUT)).isEqualTo("97")
    }

    @Test
    fun `past the limit the copy stops at a whole line and says how many were left out`() {
        val chat = chatOf(alice)
        repeat(20) { recorder.agentSaid(chat, "Builder", "line $it " + "x".repeat(40)) }
        signIn(alice)
        val capped = SessionTranscriptCsvAPI(events, visibility, access, mapper, Tuning { if (it == Tunable.SESSION_TRANSCRIPT_COPY_CHARACTERS) 300 else it.fallback })

        val answer = capped.text(chat, null, null, "UTC")
        val text = requireNotNull(answer.body)
        val kept = heads(text).size
        assertThat(kept).isBetween(1, 19)
        assertThat(answer.headers.getFirst(SessionTranscriptCsvAPI.LEFT_OUT)).isEqualTo((20 - kept).toString())
        assertThat(text).contains("line ${kept - 1} ").doesNotContain("line $kept ")
        assertThat(text).endsWith("[… ${20 - kept} more lines not copied: download the transcript for all of it]\n")
        // The download is never cut.
        assertThat(csvActors(capped.csv(chat, null, null))).hasSize(20)
    }
}
