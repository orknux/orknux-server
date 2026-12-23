package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.box.Box
import io.mszymanski.orknux.server.box.BoxRepository
import io.mszymanski.orknux.server.box.StubOrkbox
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The boxes, read and moved through the `orknux_*` tools (#135): a box at a
 * port nothing listens on says why it cannot be reached, an administrator's
 * conversation moves it to the port its orkbox does listen on, and nothing
 * here sends its token to another host or answers it back.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxAdminToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val rows: BoxRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private val stub = StubOrkbox(token = TOKEN)
    private val made = mutableListOf<Long>()
    private val boxesMade = mutableListOf<Long>()

    @AfterEach
    fun clear() {
        stub.close()
        rows.deleteAllById(boxesMade)
        audit.deleteAll(audit.findAll().filter { it.message.contains(BOX) })
        workspaces.deleteAllById(made)
    }

    private fun workspace() = requireNotNull(workspaces.save(Workspace(name = "boxes-${System.nanoTime()}")).id).also { made += it }

    private fun raw(workspaceId: Long, name: String, arguments: Map<String, Any?> = emptyMap(), write: Boolean = true): String =
        tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = write), name, mapper.writeValueAsString(arguments))

    private fun call(workspaceId: Long, name: String, arguments: Map<String, Any?> = emptyMap(), write: Boolean = true): JsonNode =
        mapper.readTree(raw(workspaceId, name, arguments, write))

    /** A port on this machine that nothing listens on: taken, and given back. */
    private fun deadAddress(): String = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { "http://127.0.0.1:${it.localPort}" }

    private fun box(address: String): Long =
        requireNotNull(rows.save(Box(name = BOX, label = "build", address = address, token = TOKEN, lastModifiedBy = "alice")).id).also { boxesMade += it }

    private fun listed(workspaceId: Long): JsonNode = call(workspaceId, BoxAdminTools.BOXES).path("boxes").single { it.path("name").asString() == BOX }

    @Test
    fun `a box at a port nothing listens on says why, and is moved to the port its orkbox answers on`() {
        val workspaceId = workspace()
        val dead = deadAddress()
        val id = box(dead)

        val before = listed(workspaceId)
        assertThat(before.path("address").asString()).isEqualTo(dead)
        assertThat(before.path("reachable").asBoolean()).isFalse()
        assertThat(before.path("unreachable").asString()).describedAs(before.toString()).isNotBlank()
        assertThat(before.path("tokenKept").asBoolean()).isTrue()
        assertThat(raw(workspaceId, BoxAdminTools.BOXES)).doesNotContain(TOKEN)

        // Asked first, with its own token, at the address it is to move to.
        val tested = call(workspaceId, BoxAdminTools.TEST_BOX, mapOf("address" to stub.address, "box" to BOX))
        assertThat(tested.path("answered").asBoolean()).describedAs(tested.toString()).isTrue()
        assertThat(stub.asked.map { it.third }).contains("Bearer $TOKEN")

        // Moving it somewhere nothing answers is refused, and it stays where it was.
        val refused = call(workspaceId, BoxAdminTools.UPDATE_BOX, mapOf("box" to BOX, "address" to deadAddress()))
        assertThat(refused.path("error").asString()).contains("was not moved")
        assertThat(rows.findByIdOrNull(id)!!.address).isEqualTo(dead)

        val moved = call(workspaceId, BoxAdminTools.UPDATE_BOX, mapOf("box" to BOX, "address" to stub.address))
        assertThat(moved.path("box").path("address").asString()).describedAs(moved.toString()).isEqualTo(stub.address)
        assertThat(moved.path("box").path("reachable").asBoolean()).isTrue()
        assertThat(rows.findByIdOrNull(id)!!.address).isEqualTo(stub.address)
        assertThat(rows.findByIdOrNull(id)!!.token).isEqualTo(TOKEN)
        assertThat(audit.findAll().map { it.message }).contains("Box $BOX moved to ${stub.address}")
    }

    @Test
    fun `a box is never pointed at another host, nor its token tested there`() {
        val workspaceId = workspace()
        val id = box(stub.address)
        val elsewhere = "http://box.invalid:8091"

        assertThat(call(workspaceId, BoxAdminTools.UPDATE_BOX, mapOf("box" to BOX, "address" to elsewhere)).path("error").asString())
            .contains("not on the same host")
        assertThat(rows.findByIdOrNull(id)!!.address).isEqualTo(stub.address)
        assertThat(call(workspaceId, BoxAdminTools.TEST_BOX, mapOf("address" to elsewhere, "box" to BOX)).path("error").asString())
            .contains("not on the same host")
    }

    @Test
    fun `an https box is never moved down to http, nor its token tested there`() {
        val workspaceId = workspace()
        val secure = "https://127.0.0.1:${stub.address.substringAfterLast(':')}"
        val id = box(secure)

        for (name in listOf(BoxAdminTools.TEST_BOX, BoxAdminTools.UPDATE_BOX)) {
            assertThat(call(workspaceId, name, mapOf("box" to BOX, "address" to stub.address)).path("error").asString())
                .describedAs(name).contains("https down to http")
        }
        // Refused before anything was sent: the plain-http stub was never asked, with the token or without.
        assertThat(stub.asked).isEmpty()
        assertThat(rows.findByIdOrNull(id)!!.address).isEqualTo(secure)
    }

    @Test
    fun `a token the box refuses is said, though the box is up`() {
        val workspaceId = workspace()
        val wrong = StubOrkbox(token = "another")
        try {
            box(wrong.address)
            val seen = listed(workspaceId)
            assertThat(seen.path("reachable").asBoolean()).describedAs(seen.toString()).isFalse()
            assertThat(seen.path("unreachable").asString()).contains("refused the token")
        } finally {
            wrong.close()
        }
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `somebody who is not an administrator is refused every one of them in words`() {
        val workspaceId = workspace()
        val id = box(stub.address)
        for ((name, arguments) in listOf(
            BoxAdminTools.BOXES to emptyMap(),
            BoxAdminTools.TEST_BOX to mapOf("address" to stub.address),
            BoxAdminTools.UPDATE_BOX to mapOf("box" to BOX, "name" to "taken"),
        )) {
            assertThat(call(workspaceId, name, arguments).path("error").asString()).describedAs(name).contains("requires the administrator role")
        }
        assertThat(rows.findByIdOrNull(id)!!.name).isEqualTo(BOX)
    }

    @Test
    fun `moving a box is not offered to a conversation that may only read, starts hidden, and is refused`() {
        val workspaceId = workspace()
        box(stub.address)
        val offered = tools.specs(OrknuxScope(workspaceId = workspaceId, mayWrite = false)).map { it.name }
        assertThat(offered).contains(BoxAdminTools.BOXES, BoxAdminTools.TEST_BOX).doesNotContain(BoxAdminTools.UPDATE_BOX)
        assertThat(OrknuxTools.STARTS_HIDDEN).contains(BoxAdminTools.UPDATE_BOX)
        assertThat(call(workspaceId, BoxAdminTools.UPDATE_BOX, mapOf("box" to BOX, "name" to "x"), write = false).path("error").asString())
            .contains("may read what is here, but not change it")
    }

    private companion object {
        const val BOX = "box-tools-135"
        const val TOKEN = "box-tools-token"
    }
}
