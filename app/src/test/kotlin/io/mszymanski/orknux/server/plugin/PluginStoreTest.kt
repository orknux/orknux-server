package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.device.SlackRequesters
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.PluginCapability
import io.mszymanski.orknux.workflow.script.PluginRunner
import io.mszymanski.orknux.workflow.script.ScriptResult
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.ObjectMapper

/**
 * `orknux.store`, a plugin's own data between calls: one space per plugin per
 * workspace, under PLUGIN_STORE - and `orknux.session.origin()`, the Slack
 * thread the conversation a call is made in answers in. Through the real
 * runner, as a plugin's tool is run.
 */
@SpringBootTest
class PluginStoreTest(
    @Autowired val runner: PluginRunner,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val requesters: SlackRequesters,
    @Autowired val entries: PluginStoreRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private var mine = 0L
    private var theirs = 0L

    private val plugin = """
        export default class Notes extends OrknuxPlugin {
          id() { return 'notes'; }
          apiVersion() { return 1; }
          capabilities() { return ['PLUGIN_STORE']; }
          functions() {
            return [
              new OrknuxFunction({ name: 'put', params: [{ name: 'key', type: 'string' }, { name: 'value', type: 'string' }], returnType: 'map',
                run: (key, value) => orknux.store.put(key, { said: value }) }),
              new OrknuxFunction({ name: 'get', params: [{ name: 'key', type: 'string' }], returnType: 'map',
                run: (key) => ({ held: orknux.store.get(key) }) }),
              new OrknuxFunction({ name: 'list', params: [{ name: 'prefix', type: 'string' }], returnType: 'map',
                run: (prefix) => orknux.store.list(prefix) }),
              new OrknuxFunction({ name: 'origin', params: [], returnType: 'map',
                run: () => ({ from: orknux.session.origin() }) }),
            ];
          }
        }
    """.trimIndent()

    @BeforeEach
    fun arrange() {
        entries.deleteAll()
        mine = requireNotNull(workspaces.save(Workspace(name = "store-mine-" + System.nanoTime())).id)
        theirs = requireNotNull(workspaces.save(Workspace(name = "store-theirs-" + System.nanoTime())).id)
    }

    private fun call(name: String, vararg arguments: String, on: Long? = mine, owner: String? = "notes", granted: Boolean = true, session: Long? = null) =
        runner.call(
            plugin, name, arguments.map { mapper.writeValueAsString(it) },
            capabilities = if (granted) setOf(PluginCapability.PLUGIN_STORE) else emptySet(),
            on = on, owner = owner, sessionId = session,
        ).let { mapper.readTree((it as ScriptResult.Returned).json) }

    @Test
    fun `a value kept in one call is there in the next, in its own plugin's and workspace's space only`() {
        assertThat(call("put", "thread:C1:1.2", "first").path("ok").asBoolean()).isTrue()
        assertThat(call("get", "thread:C1:1.2").path("held").path("said").asString("")).isEqualTo("first")
        call("put", "thread:C1:3.4", "second")
        call("put", "other:x", "third")
        assertThat(call("list", "thread:").path("entries").toList().map { it.path("key").asString("") }).containsExactly("thread:C1:1.2", "thread:C1:3.4")

        // Another workspace, another plugin: not there.
        assertThat(call("get", "thread:C1:1.2", on = theirs).path("held").isNull).isTrue()
        assertThat(call("get", "thread:C1:1.2", owner = "somebody-else").path("held").isNull).isTrue()
    }

    @Test
    fun `without the grant, or outside a workspace, there is no store, and it says so`() {
        assertThat(call("put", "k", "v", granted = false).path("error").asString("")).contains("not granted PLUGIN_STORE")
        assertThat(call("put", "k", "v", on = null).path("error").asString("")).contains("not granted PLUGIN_STORE, or this call belongs to no workspace")
        assertThat(entries.count()).isZero()
    }

    @Test
    fun `a call in a Slack-started conversation knows which thread it answers in`() {
        val session = recorder.open(mine, "slack_", "1792.33")
        requesters.heard(session, mapper.createObjectNode().put("connection", "42").put("channel", "C0GENERAL").put("channelType", "channel").put("user", "U0ALICE").put("threadTs", "1792.33"))
        val from = call("origin", session = session).path("from")
        assertThat(from.path("source").asString("")).isEqualTo("slack")
        assertThat(from.path("channel").asString("")).isEqualTo("C0GENERAL")
        assertThat(from.path("threadTs").asString("")).isEqualTo("1792.33")
        assertThat(from.path("connection").asLong()).isEqualTo(42)
        // A conversation asked from it answers in the same thread.
        val asked = recorder.openUnder(session, "helper")
        assertThat(call("origin", session = asked).path("from").path("threadTs").asString("")).isEqualTo("1792.33")
        // And one started anywhere else came from nowhere a plugin can answer back to.
        assertThat(call("origin", session = recorder.open(mine, "ticket", "t-1")).path("from").isNull).isTrue()
    }
}
